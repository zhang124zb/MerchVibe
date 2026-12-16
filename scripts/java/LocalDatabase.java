import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import com.guangxu.studio.release.core.ProviderSecretCipher;

/** Database administration for the repository-owned, persistent loopback cluster. */
public class LocalDatabase {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected setup action");
        if (args[0].equals("hash")) {
            String password = System.getenv("STUDIO_SETUP_PASSWORD");
            if (password == null || password.length() < 12 || password.getBytes(StandardCharsets.UTF_8).length > 72) {
                throw new IllegalArgumentException("Invalid local account password");
            }
            System.out.println(new BCryptPasswordEncoder(12).encode(password));
            return;
        }
        JsonNode config = JSON.readTree(Files.readString(Path.of(System.getenv("STUDIO_SETUP_CONFIG_FILE"))));
        JsonNode postgres = config.path("postgres");
        if (!"127.0.0.1".equals(postgres.path("host").asText())) throw new IllegalArgumentException("Expected loopback database");
        String database = identifier(postgres.path("database").asText());
        int port = postgres.path("port").asInt();
        if (port < 1024 || port > 65535) throw new IllegalArgumentException("Invalid local database port");
        String owner = "guangxu-desktop:" + UUID.fromString(config.path("ownerId").asText());
        String maintenance = "jdbc:postgresql://127.0.0.1:" + port + "/postgres?connectTimeout=5";
        try (Connection connection = DriverManager.getConnection(maintenance, postgres.path("username").asText(), postgres.path("password").asText())) {
            switch (args[0]) {
                case "infrastructure" -> infrastructure(connection, config, database, owner);
                case "seed-prompt" -> seedPrompt(config, port, database);
                case "grants" -> {
                    var migration = config.path("roles").path("migration");
                    try (var business = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/" + database,
                            migration.path("username").asText(), migration.path("password").asText());
                         var sql = business.createStatement()) {
                        sql.execute(Files.readString(Path.of(System.getenv("STUDIO_SETUP_GRANTS_FILE"))));
                    }
                }
                default -> throw new IllegalArgumentException("Unknown setup action");
            }
        }
    }

    private static void seedPrompt(JsonNode config, int port, String database) throws Exception {
        var migration = config.path("roles").path("migration");
        try (var db = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/" + database,
                migration.path("username").asText(), migration.path("password").asText())) {
            db.setAutoCommit(false);
            try (var control = db.createStatement()) {
                control.executeQuery("select singleton from studio_catalog_control where singleton for update").close();
                try (var existing = control.executeQuery("select exists(select 1 from studio_model_revision where type = 'PROMPT')")) {
                    existing.next();
                    if (existing.getBoolean(1)) { db.rollback(); return; }
                }
                String key = System.getenv("STUDIO_SETUP_PROMPT_KEY");
                if (key == null || key.isBlank()) { db.rollback(); return; }
                if (!key.matches("[!-~]{8,8192}")) throw new IllegalStateException("Legacy credential has an invalid format");
                UUID admin;
                try (var lookup = db.prepareStatement("select id from studio_admin_account where email = ? and enabled")) {
                    lookup.setString(1, config.path("localAdminEmail").asText());
                    try (var rows = lookup.executeQuery()) { if (!rows.next()) throw new IllegalStateException("Local administrator is missing"); admin = rows.getObject(1, UUID.class); }
                }
                UUID provider = UUID.randomUUID();
                byte[] envelope = new ProviderSecretCipher(System.getenv("STUDIO_SETUP_PROVIDER_MASTER_KEY")).encrypt(provider, key);
                try (var insert = db.prepareStatement("""
                    insert into studio_provider_connection (id,name,alias,vendor,api_mode,base_url,chat_path,models_path,
                        enabled,credential_cipher,credential_updated_at,updated_by)
                    values (?,'DeepSeek','local-deepseek','OPENAI_COMPATIBLE','OPENAI_COMPATIBLE','https://api.deepseek.com',
                        '/chat/completions','/models',true,?,now(),?)
                    """)) { insert.setObject(1,provider); insert.setBytes(2,envelope); insert.setObject(3,admin); insert.executeUpdate(); }
                UUID model = UUID.randomUUID();
                try (var insert = db.prepareStatement("""
                    insert into studio_model_revision (id,created_by,provider_id,provider_model,name,tier,type,cost,ratio,quality,status,priority)
                    values (?,?,?,'deepseek-flash','提示词优化','BASIC','PROMPT',0,'1:1','TEXT','PUBLISHED',100)
                    """)) { insert.setObject(1,model); insert.setObject(2,admin); insert.setObject(3,provider); insert.executeUpdate(); }
                try (var audit = db.prepareStatement("""
                    insert into studio_admin_audit (id,actor_id,action,target_id,target_kind,reason)
                    values (?,?,'PROMPT_CONFIGURATION_MIGRATE',?,'provider','迁移既有提示词优化配置')
                    """)) { audit.setObject(1,UUID.randomUUID()); audit.setObject(2,admin); audit.setObject(3,provider); audit.executeUpdate(); }
                db.commit();
                System.out.println("Existing prompt optimization configuration migrated to managed settings.");
            } catch (Exception failure) { db.rollback(); throw failure; }
        }
    }

    private static void infrastructure(Connection db, JsonNode config, String database, String owner) throws Exception {
        var roles = config.path("roles").fields();
        while (roles.hasNext()) {
            var role = roles.next().getValue();
            String name = identifier(role.path("username").asText());
            String password = role.path("password").asText();
            if (!password.matches("[a-fA-F0-9]{64}")) throw new IllegalArgumentException("Invalid generated role password");
            boolean exists;
            try (var query = db.prepareStatement("SELECT shobj_description(oid, 'pg_authid') FROM pg_roles WHERE rolname = ?")) {
                query.setString(1, name);
                try (var rows = query.executeQuery()) {
                    exists = rows.next();
                    if (exists && !owner.equals(rows.getString(1))) throw new IllegalStateException("Existing local database role has a different owner");
                }
            }
            if (!exists) {
                try (var sql = db.createStatement()) {
                    sql.execute("CREATE ROLE " + name + " LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION PASSWORD '" + password + "'");
                    sql.execute("COMMENT ON ROLE " + name + " IS '" + owner + "'");
                }
            }
        }
        String migrationRole = identifier(config.path("roles").path("migration").path("username").asText());
        boolean exists;
        try (var query = db.prepareStatement("SELECT shobj_description(oid, 'pg_database') FROM pg_database WHERE datname = ?")) {
            query.setString(1, database);
            try (var rows = query.executeQuery()) {
                exists = rows.next();
                if (exists && !owner.equals(rows.getString(1))) throw new IllegalStateException("Existing local database has a different owner");
            }
        }
        if (!exists) {
            try (var sql = db.createStatement()) {
                sql.execute("CREATE DATABASE " + database + " OWNER " + migrationRole);
                sql.execute("COMMENT ON DATABASE " + database + " IS '" + owner + "'");
            }
        }
        System.out.println("Local database infrastructure ready.");
    }

    private static String identifier(String value) {
        if (value == null || !value.matches("[a-z][a-z0-9_]{0,50}")) throw new IllegalArgumentException("Invalid database identifier");
        return value;
    }
}
