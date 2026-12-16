import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.guangxu.studio.release.core.ProviderSecretCipher;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.UUID;

/** Explicit plaintext handoff export. Reads only managed configuration, never accounts or generation data. */
public final class ExportPortableProviders {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static void main(String[] args) {
        try { export(args); }
        catch (Exception failure) {
            // SQL and decryption diagnostics must not print keys, connection strings or config bodies.
            System.err.println("Portable provider export failed (" + failure.getClass().getSimpleName() + ").");
            System.exit(1);
        }
    }
    private static void export(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected export output path");
        Path output = Path.of(args[0]).toAbsolutePath().normalize();
        JsonNode config = JSON.readTree(Files.readString(Path.of(System.getenv("STUDIO_EXPORT_RUNTIME"))));
        var postgres = config.path("postgres");
        if (!"127.0.0.1".equals(postgres.path("host").asText())) throw new IllegalArgumentException("Expected loopback database");
        int port = postgres.path("port").asInt();
        String database = postgres.path("database").asText();
        if (port < 1024 || port > 65535 || !database.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Invalid local database");
        var cipher = new ProviderSecretCipher(System.getenv("STUDIO_EXPORT_MASTER"));
        ObjectNode payload = JSON.createObjectNode();
        payload.put("version", 3);
        payload.put("createdAt", Instant.now().toString());
        payload.put("testPlan", "FLAGSHIP");
        ArrayNode providers = payload.putArray("providers");
        int keys = 0, models = 0, retired = 0;
        try (Connection db = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/" + database + "?connectTimeout=5",
                postgres.path("username").asText(), postgres.path("password").asText())) {
            db.setReadOnly(true);
            db.setAutoCommit(false);
            db.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try (var query = db.createStatement(); var rows = query.executeQuery("""
                select id,name,alias,api_mode,base_url,chat_path,models_path,enabled,credential_cipher
                from studio_provider_connection where api_mode is not null order by created_at,id
                """)) {
                while (rows.next()) {
                    UUID id = rows.getObject("id", UUID.class);
                    ObjectNode provider = providers.addObject();
                    for (String field : new String[]{"name","alias"}) provider.put(field, rows.getString(field));
                    provider.put("apiMode", rows.getString("api_mode"));
                    provider.put("baseUrl", rows.getString("base_url"));
                    provider.put("chatPath", rows.getString("chat_path"));
                    provider.put("modelsPath", rows.getString("models_path"));
                    provider.put("enabled", rows.getBoolean("enabled"));
                    byte[] encrypted = rows.getBytes("credential_cipher");
                    if (encrypted != null) { provider.put("apiKey", cipher.decrypt(id, encrypted)); keys++; }
                    else provider.putNull("apiKey");
                    ArrayNode definitions = provider.putArray("models");
                    ArrayNode historical = provider.putArray("retiredModels");
                    try (var statement = db.prepareStatement("""
                        select id,name,provider_model,tier,type,mode,cost,ratio,quality,duration,status,priority,image_input,
                            image_local_edit,image_specs,video_specs,ratio_options
                        from studio_model_revision where provider_id=? and status<>'DELETED' order by created_at,id
                        """)) {
                        statement.setObject(1, id);
                        try (var revisions = statement.executeQuery()) {
                            while (revisions.next()) {
                                ObjectNode model = (revisions.getBoolean("image_local_edit") ? historical : definitions).addObject();
                                if (revisions.getBoolean("image_local_edit")) retired++; else models++;
                                for (String field : new String[]{"name","tier","type","mode","ratio","quality","status"}) model.put(field, revisions.getString(field));
                                model.put("providerModel", revisions.getString("provider_model"));
                                model.put("cost", revisions.getBigDecimal("cost"));
                                model.put("priority", revisions.getInt("priority"));
                                model.put("imageInput", revisions.getBoolean("image_input"));
                                Integer duration = revisions.getObject("duration", Integer.class);
                                if (duration != null) model.put("duration", duration);
                                copyJson(revisions, model, "image_specs", "imageSpecs");
                                copyJson(revisions, model, "video_specs", "videoSpecs");
                                copyJson(revisions, model, "ratio_options", "ratios");
                                if (revisions.getString("video_specs") != null) {
                                    var defaults = model.putObject("videoDefaults");
                                    defaults.put("quality", revisions.getString("quality"));
                                    defaults.put("duration", duration);
                                }
                            }
                        }
                    }
                }
            }
            ObjectNode voice = payload.putObject("voice");
            try (var statement = db.createStatement(); var control = statement.executeQuery("select active_provider_id,managed_routing from studio_speech_control")) {
                if (control.next()) { voice.put("activeId", control.getString(1)); voice.put("managedRouting", control.getBoolean(2)); }
            }
            ArrayNode voices = voice.putArray("providers");
            try (var statement = db.createStatement(); var rows = statement.executeQuery("""
                select provider_id,workspace_id,enabled,credential_cipher,published_points,draft_points
                from studio_speech_connection order by provider_id
                """)) {
                while (rows.next()) {
                    String id = rows.getString("provider_id");
                    ObjectNode item = voices.addObject();
                    item.put("id", id); item.put("workspaceId", rows.getString("workspace_id"));
                    item.put("enabled", rows.getBoolean("enabled"));
                    if (rows.getBigDecimal("published_points") != null) item.put("publishedPoints", rows.getBigDecimal("published_points"));
                    if (rows.getBigDecimal("draft_points") != null) item.put("draftPoints", rows.getBigDecimal("draft_points"));
                    byte[] encrypted = rows.getBytes("credential_cipher");
                    if (encrypted != null) {
                        UUID target = UUID.nameUUIDFromBytes(("merchvibe:speech-connection:" + id).getBytes(StandardCharsets.UTF_8));
                        item.put("apiKey", cipher.decrypt(target, encrypted)); keys++;
                    }
                }
            }
            ArrayNode policies = payload.putArray("accessPolicies");
            try (var statement = db.createStatement(); var rows = statement.executeQuery("""
                select name,subject_type,subject_selector,tier,effect,enabled from studio_model_access_policy
                where subject_type in ('GROUP','TASK') order by created_at,id
                """)) {
                while (rows.next()) {
                    ObjectNode item = policies.addObject();
                    item.put("name", rows.getString("name")); item.put("subjectType", rows.getString("subject_type"));
                    item.put("subject", rows.getString("subject_selector")); item.put("tier", rows.getString("tier"));
                    item.put("effect", rows.getString("effect")); item.put("enabled", rows.getBoolean("enabled"));
                }
            }
            db.rollback();
        }
        ObjectNode runtime = payload.putObject("runtime");
        for (String field : new String[]{"providerAllowedHosts","providerDownloadHosts","arkDownloadHosts","tokenPlanDownloadHosts"}) {
            if (config.hasNonNull(field)) runtime.set(field, config.get(field));
        }
        if (providers.isEmpty()) throw new IllegalStateException("No managed providers found");
        Files.createDirectories(output.getParent());
        Files.writeString(output, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(payload), StandardCharsets.UTF_8);
        System.out.println("Portable export complete: providers=" + providers.size() + ", models=" + models + ", credentials=" + keys + ", retiredModelDefinitions=" + retired + ".");
    }
    private static void copyJson(ResultSet rows, ObjectNode target, String column, String field) throws Exception {
        String value = rows.getString(column);
        if (value != null) target.set(field, JSON.readTree(value));
    }
}
