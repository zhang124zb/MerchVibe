import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

/** Test-only fixture. Never packaged in or exposed by the application. */
public final class FixtureDatabase {
    private static final List<String> ROLES = List.of("studio_user_api", "studio_admin_api", "studio_worker",
        "studio_provision_admin", "studio_provision_user");
    private static final String DATABASE = required("STUDIO_TEST_DATABASE");
    private static final String SUFFIX = required("STUDIO_TEST_RUN_SUFFIX");
    private static final String MARKER = "guangxu-integration:" + SUFFIX;

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + name);
        return value;
    }

    private static Connection connect(boolean administrative) throws SQLException {
        return DriverManager.getConnection(required(administrative ? "STUDIO_TEST_JDBC_URL" : "STUDIO_TEST_DATABASE_JDBC_URL"),
            required("STUDIO_TEST_DB_USER"), required("STUDIO_TEST_DB_PASSWORD"));
    }

    private static String literal(String value) { return "'" + value.replace("'", "''") + "'"; }
    private static String role(String base) { return base + "_" + SUFFIX; }

    private static void prepare() throws Exception {
        try (Connection connection = connect(true); Statement sql = connection.createStatement()) {
            // Do not reuse a database or global role, even on an improbable random collision.
            try (ResultSet rows = sql.executeQuery("SELECT 1 FROM pg_database WHERE datname = " + literal(DATABASE))) {
                if (rows.next()) throw new IllegalStateException("Fixture database already exists");
            }
            for (String base : ROLES) {
                try (ResultSet rows = sql.executeQuery("SELECT 1 FROM pg_roles WHERE rolname = " + literal(role(base)))) {
                    if (rows.next()) throw new IllegalStateException("Fixture role already exists");
                }
            }
            sql.execute("CREATE DATABASE " + DATABASE);
            sql.execute("COMMENT ON DATABASE " + DATABASE + " IS " + literal(MARKER));
            String password = required("STUDIO_TEST_ROLE_PASSWORD");
            if (!password.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid generated role password");
            for (String base : ROLES) {
                String name = role(base);
                sql.execute("CREATE ROLE " + name + " LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD " + literal(password));
                sql.execute("COMMENT ON ROLE " + name + " IS " + literal(MARKER));
            }
        }
    }

    private static void grants() throws Exception {
        String text = Files.readString(Path.of(required("STUDIO_TEST_GRANTS_FILE")));
        for (String base : ROLES) text = text.replaceAll("\\b" + base + "\\b", role(base));
        try (Connection connection = connect(false); Statement sql = connection.createStatement()) { sql.execute(text); }
    }

    private static void denied(Connection connection, String text) throws Exception {
        try (Statement sql = connection.createStatement()) {
            sql.execute(text);
            throw new AssertionError("Restricted database role unexpectedly permitted: " + text);
        } catch (SQLException expected) {
            if (!"42501".equals(expected.getSQLState())) throw expected;
        }
    }

    private static void allowed(Connection connection, String text) throws Exception {
        try (Statement sql = connection.createStatement()) {
            sql.execute(text);
        } catch (SQLException unexpected) {
            throw new AssertionError("Restricted database role unexpectedly denied: " + text, unexpected);
        }
    }

    private static void permissions() throws Exception {
        String url = required("STUDIO_TEST_DATABASE_JDBC_URL");
        String password = required("STUDIO_TEST_ROLE_PASSWORD");
        for (String base : ROLES) {
            try (Connection connection = DriverManager.getConnection(url, role(base), password)) {
                denied(connection, "CREATE TABLE public.fixture_forbidden (id integer)");
                denied(connection, "DELETE FROM studio_account WHERE false");
                if (base.equals("studio_user_api")) {
                    allowed(connection, "UPDATE studio_account SET password_hash = password_hash WHERE false");
                    denied(connection, "UPDATE studio_account SET enabled = false WHERE false");
                    allowed(connection, "INSERT INTO studio_account (id, email, name, password_hash, registration_source, email_verified_at) SELECT gen_random_uuid(), 'fixture@example.test', 'Fixture', 'hash', 'EMAIL', now() WHERE false");
                    denied(connection, "INSERT INTO studio_account (id, email, name, password_hash, enabled) SELECT gen_random_uuid(), 'fixture@example.test', 'Fixture', 'hash', true WHERE false");
                    denied(connection, "INSERT INTO studio_wallet (account_id, plan) SELECT gen_random_uuid(), 'FLAGSHIP' WHERE false");
                    allowed(connection, "SELECT code_hash FROM studio_email_challenge WHERE false");
                    allowed(connection, "SELECT auto_save FROM studio_user_settings WHERE false");
                } else {
                    denied(connection, "SELECT code_hash FROM studio_email_challenge WHERE false");
                    if (base.equals("studio_admin_api")) {
                        allowed(connection, "UPDATE studio_account SET password_hash = 'unused' WHERE false");
                        allowed(connection, "DELETE FROM studio_user_session WHERE account_id IS NULL");
                        denied(connection, "SELECT token_hash FROM studio_user_session");
                        denied(connection, "INSERT INTO studio_user_session (token_hash, account_id, expires_at) SELECT NULL, NULL, now() WHERE false");
                        denied(connection, "UPDATE studio_account SET email = 'forbidden@example.test' WHERE false");
                    } else {
                        denied(connection, "UPDATE studio_account SET password_hash = 'forbidden' WHERE false");
                    }
                    denied(connection, "SELECT completion_sound FROM studio_user_settings WHERE false");
                }
                denied(connection, "UPDATE studio_admin_account SET password_hash = 'forbidden' WHERE false");
                denied(connection, "UPDATE studio_admin_account SET role = 'PUBLISHER' WHERE false");
                String createSupport = "SELECT * FROM studio_create_support_account(NULL, NULL, NULL, NULL, NULL)";
                String changeSupport = "SELECT studio_change_support_password(NULL, NULL, NULL)";
                if (base.equals("studio_admin_api")) {
                    allowed(connection, createSupport);
                    allowed(connection, changeSupport);
                    denied(connection, "INSERT INTO studio_admin_account (id, email, name, password_hash, role) SELECT NULL, NULL, NULL, NULL, 'ADMIN' WHERE false");
                } else {
                    denied(connection, createSupport);
                    denied(connection, changeSupport);
                }
                denied(connection, "DELETE FROM studio_wallet_ledger WHERE false");
                denied(connection, "UPDATE studio_admin_audit SET reason = 'forbidden' WHERE false");
                if (!base.equals("studio_user_api")) denied(connection, "SELECT bytes FROM studio_commerce_logo WHERE false");
                if (base.equals("studio_worker")) {
                    allowed(connection, "SELECT bytes FROM studio_task_reference_image WHERE false");
                    allowed(connection, "SELECT bytes FROM studio_task_commerce_logo WHERE false");
                    allowed(connection, "UPDATE studio_canvas_project SET items = items, version = version WHERE false");
                    denied(connection, "UPDATE studio_canvas_project SET title = 'forbidden' WHERE false");
                } else {
                    denied(connection, "SELECT bytes FROM studio_task_reference_image WHERE false");
                    denied(connection, "SELECT bytes FROM studio_task_commerce_logo WHERE false");
                }
                denied(connection, "DELETE FROM studio_canvas_project WHERE false");
                if (!base.equals("studio_worker") && !base.equals("studio_user_api")) {
                    denied(connection, "SELECT items FROM studio_canvas_project WHERE false");
                }
                if (base.equals("studio_user_api")) {
                    // Prompt billing grants column-level UPDATE on held/credits only; plan stays admin-only.
                    allowed(connection, "UPDATE studio_wallet SET credits = credits WHERE false");
                    allowed(connection, "UPDATE studio_wallet SET held = held WHERE false");
                    denied(connection, "UPDATE studio_wallet SET plan = 'FLAGSHIP' WHERE false");
                } else if (!base.equals("studio_admin_api") && !base.equals("studio_worker")) {
                    denied(connection, "UPDATE studio_wallet SET credits = credits + 1 WHERE false");
                }
                if (base.equals("studio_user_api")) {
                    denied(connection, "SELECT password_hash FROM studio_admin_account");
                    denied(connection, "SELECT * FROM studio_admin_session");
                } else if (base.equals("studio_admin_api") || base.equals("studio_worker")) {
                    denied(connection, "SELECT password_hash FROM studio_account");
                }
            }
        }
        System.out.println("Database role isolation verified");
    }

    private static void ledger() throws Exception {
        try (Connection connection = connect(false); Statement sql = connection.createStatement()) {
            try (ResultSet rows = sql.executeQuery("SELECT operation, count(*), sum(amount) FROM studio_wallet_ledger GROUP BY operation ORDER BY operation")) {
                while (rows.next()) {
                    String amount = rows.getBigDecimal(3).stripTrailingZeros().toPlainString();
                    System.out.println(rows.getString(1) + " " + rows.getLong(2) + " " + amount);
                }
            }
            try {
                sql.executeUpdate("UPDATE studio_admin_audit SET reason = 'tampered'");
                throw new AssertionError("Append-only audit was changed");
            } catch (SQLException expected) {
                if (!expected.getMessage().contains("append-only")) throw expected;
            }
        }
    }

    private static void quoteReferenceIntegrity() throws Exception {
        try (Connection connection = connect(false); Statement sql = connection.createStatement()) {
            String definition;
            try (ResultSet rows = sql.executeQuery("""
                    SELECT pg_get_constraintdef(oid) FROM pg_constraint
                    WHERE conrelid = 'studio_generation_quote'::regclass
                      AND conname = 'studio_quote_reference_consistent' AND convalidated
                    """)) {
                if (!rows.next()) throw new AssertionError("Validated quote reference constraint missing");
                definition = rows.getString(1);
            }
            // Exercise the installed migration's exact CHECK without requiring real accounts,
            // provider rows or quote foreign keys. Only this connection's temp table is changed.
            sql.execute("""
                CREATE TEMP TABLE fixture_quote_reference (
                    reference_image_id uuid, reference_asset_id uuid,
                    optimizer_model_id uuid, optimizer_model_version integer,
                    image_edit jsonb, video_edit jsonb,
                    CONSTRAINT fixture_quote_reference_check
                """ + definition + ")");
            String id = "'00000000-0000-0000-0000-000000000001'";
            List<String> allowed = List.of(
                "NULL, NULL, NULL, NULL, NULL, NULL",
                "NULL, NULL, " + id + ", 1, NULL, NULL",
                id + ", NULL, " + id + ", 1, NULL, NULL",
                "NULL, " + id + ", " + id + ", 1, NULL, NULL",
                "NULL, NULL, " + id + ", 1, '{}'::jsonb, NULL",
                "NULL, NULL, " + id + ", 1, NULL, '{}'::jsonb",
                id + ", NULL, NULL, NULL, NULL, NULL",
                "NULL, " + id + ", NULL, NULL, NULL, NULL");
            for (String values : allowed) sql.executeUpdate("INSERT INTO fixture_quote_reference VALUES (" + values + ")");
            List<String> denied = List.of(
                id + ", " + id + ", NULL, NULL, NULL, NULL",
                id + ", NULL, " + id + ", NULL, NULL, NULL",
                id + ", NULL, NULL, 1, NULL, NULL",
                id + ", NULL, " + id + ", 0, NULL, NULL",
                id + ", NULL, NULL, NULL, '{}'::jsonb, NULL",
                "NULL, " + id + ", NULL, NULL, NULL, '{}'::jsonb",
                id + ", NULL, " + id + ", 1, '{}'::jsonb, NULL");
            for (String values : denied) {
                try {
                    sql.executeUpdate("INSERT INTO fixture_quote_reference VALUES (" + values + ")");
                    throw new AssertionError("Quote reference CHECK accepted inconsistent input: " + values);
                } catch (SQLException expected) {
                    if (!"23514".equals(expected.getSQLState())) throw expected;
                }
            }
            System.out.println("Installed quote reference constraint verified: 8 allowed / 7 rejected");
        }
    }

    private static void cleanup() throws Exception {
        try (Connection connection = connect(true); Statement sql = connection.createStatement()) {
            boolean owned = false;
            try (ResultSet rows = sql.executeQuery("SELECT shobj_description(oid, 'pg_database') FROM pg_database WHERE datname = " + literal(DATABASE))) {
                if (rows.next()) {
                    if (!MARKER.equals(rows.getString(1))) throw new IllegalStateException("Refusing to drop unowned database " + DATABASE);
                    owned = true;
                }
            }
            if (owned) sql.execute("DROP DATABASE " + DATABASE + " WITH (FORCE)");
            for (String base : ROLES) {
                String name = role(base);
                boolean ownedRole = false;
                try (ResultSet rows = sql.executeQuery("SELECT shobj_description(oid, 'pg_authid') FROM pg_roles WHERE rolname = " + literal(name))) {
                    if (rows.next()) {
                        if (!MARKER.equals(rows.getString(1))) throw new IllegalStateException("Refusing to drop unowned role " + name);
                        ownedRole = true;
                    }
                }
                if (ownedRole) sql.execute("DROP ROLE " + name);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (!"true".equals(System.getenv("STUDIO_TEST_ALLOW_DATABASE_CREATE"))) {
            throw new IllegalArgumentException("Disposable database permission marker is required");
        }
        if (!SUFFIX.matches("[a-f0-9]{12}") || !DATABASE.equals("guangxu_test_" + SUFFIX)) throw new IllegalArgumentException("Unsafe test resource name");
        switch (args[0]) {
            case "prepare" -> prepare();
            case "grants" -> grants();
            case "permissions" -> permissions();
            case "quote-reference-integrity" -> quoteReferenceIntegrity();
            case "ledger" -> ledger();
            case "cleanup" -> cleanup();
            case "seed-voice-audio" -> {
                UUID account = UUID.fromString(args[1]);
                UUID project = UUID.fromString(args[2]);
                byte[] bytes = Files.readAllBytes(Path.of(args[3]));
                int duration = Integer.parseInt(args[4]);
                byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
                UUID id = UUID.randomUUID();
                try (Connection connection = connect(false); var sql = connection.prepareStatement("""
                        insert into studio_project_audio_asset (
                            id, project_id, account_id, kind, content_type, duration_ms, bytes, fingerprint, cues, voice_model_id)
                        select ?, id, account_id, 'VOICE', 'audio/wav', ?, ?, ?, cast(? as jsonb), ?
                        from studio_canvas_project where id = ? and account_id = ?
                        """)) {
                    sql.setObject(1, id);
                    sql.setInt(2, duration);
                    sql.setBytes(3, bytes);
                    sql.setBytes(4, digest);
                    sql.setString(5, args[5]);
                    sql.setString(6, args.length > 6 ? args[6] : null);
                    sql.setObject(7, project);
                    sql.setObject(8, account);
                    if (sql.executeUpdate() != 1) throw new AssertionError("Fixture must seed one owned project asset");
                }
                System.out.println(id);
            }
            case "expire-email-code" -> {
                try (Connection connection = connect(false); var sql = connection.prepareStatement("""
                        UPDATE studio_email_challenge
                        SET issued_at = clock_timestamp() - interval '11 minutes',
                            expires_at = clock_timestamp() - interval '1 minute'
                        WHERE email = ? AND purpose = ?
                        """)) {
                    sql.setString(1, args[1]);
                    sql.setString(2, args[2]);
                    if (sql.executeUpdate() != 1) throw new AssertionError("Fixture must age one email challenge");
                }
            }
            case "expire-temporary-password" -> {
                try (Connection connection = connect(false); var sql = connection.prepareStatement("""
                        UPDATE studio_account SET temporary_password_expires_at = clock_timestamp() - interval '1 second'
                        WHERE id = ? AND must_change_password
                        """)) {
                    sql.setObject(1, UUID.fromString(args[1]));
                    if (sql.executeUpdate() != 1) throw new AssertionError("Fixture must expire one temporary password");
                }
            }
            case "expire-support-password" -> {
                try (Connection connection = connect(false); var sql = connection.prepareStatement("""
                        UPDATE studio_admin_account SET temporary_password_expires_at = clock_timestamp() - interval '1 second'
                        WHERE email = ? AND role = 'SUPPORT' AND must_change_password
                        """)) {
                    sql.setString(1, args[1]);
                    if (sql.executeUpdate() != 1) throw new AssertionError("Fixture must expire one support account password");
                }
            }
            case "announcement-window" -> {
                var expiry = switch (args[2]) {
                    case "visible" -> "clock_timestamp() + interval '1 hour'";
                    case "expired" -> "clock_timestamp() - interval '1 second'";
                    default -> throw new IllegalArgumentException("Unknown announcement window");
                };
                try (Connection connection = connect(false); var sql = connection.prepareStatement("""
                        UPDATE studio_announcement
                        SET publish_at = clock_timestamp() - interval '1 minute', expires_at = %s
                        WHERE title = ?
                        """.formatted(expiry))) {
                    sql.setString(1, args[1]);
                    if (sql.executeUpdate() != 1) throw new AssertionError("Fixture must move one announcement window");
                }
            }
            case "legacy-video" -> {
                UUID id = UUID.fromString(args[1]);
                try (Connection connection = connect(false); var sql = connection.prepareStatement("""
                        UPDATE studio_generation_task
                        SET storage_state = NULL, storage_auto_save = NULL, storage_auto_cleanup = NULL,
                            storage_retention_days = NULL, media_expires_at = NULL
                        WHERE id = ? AND status = 'SUCCEEDED'
                        """)) {
                    sql.setObject(1, id);
                    if (sql.executeUpdate() != 1) throw new AssertionError("Fixture must simulate a single legacy work");
                }
            }
            case "expire-media" -> {
                UUID id = UUID.fromString(args[1]);
                try (Connection connection = connect(false); var sql = connection.prepareStatement("""
                        UPDATE studio_generation_task
                        SET media_expires_at = clock_timestamp() - interval '1 second',
                            completed_at = least(completed_at, clock_timestamp() - interval '8 days')
                        WHERE id = ? AND status = 'SUCCEEDED' AND media_expires_at IS NOT NULL
                        """)) {
                    sql.setObject(1, id);
                    if (sql.executeUpdate() != 1) throw new AssertionError("Fixture must expire one stored work");
                }
            }
            case "admin-role" -> {
                UUID id = UUID.fromString(args[1]);
                String role = args[2];
                if (!List.of("ADMIN", "PUBLISHER").contains(role)) throw new IllegalArgumentException("Invalid fixture role");
                try (Connection connection = connect(false);
                     var sql = connection.prepareStatement("UPDATE studio_admin_account SET role = ? WHERE id = ?")) {
                    sql.setString(1, role);
                    sql.setObject(2, id);
                    if (sql.executeUpdate() != 1) throw new AssertionError("Fixture must update exactly one test admin");
                }
            }
            case "expire", "uncertain" -> {
                UUID id = UUID.fromString(args[1]);
                try (Connection connection = connect(false); Statement sql = connection.createStatement()) {
                    int changed = args[0].equals("expire")
                        ? sql.executeUpdate("UPDATE studio_generation_quote SET expires_at = clock_timestamp() - interval '1 second' WHERE id = '" + id + "'")
                        : sql.executeUpdate("UPDATE studio_generation_task SET status = 'RUNNING', attempts = 1, lease_id = '" + UUID.randomUUID()
                            + "', lease_until = clock_timestamp() - interval '1 second' WHERE id = '" + id + "'");
                    if (changed != 1) throw new AssertionError("Fixture must change exactly one test row");
                }
            }
            default -> throw new IllegalArgumentException("Unknown fixture action");
        }
    }
}
