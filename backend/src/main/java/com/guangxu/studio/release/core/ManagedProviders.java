package com.guangxu.studio.release.core;

import static com.guangxu.studio.release.core.ReleaseInput.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.ApiException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal provider metadata and write-only administrative credential management. */
@Service
@Profile("release")
public class ManagedProviders {
    private static final String SELECT = """
        select id, alias, name, api_mode, base_url, chat_path, models_path, enabled,
            credential_cipher is not null as key_configured, version, route_version, updated_by
        from studio_provider_connection
        """;

    public record Connection(UUID id, String alias, String name, String apiMode, String baseUrl,
            String chatPath, String modelsPath, boolean enabled, boolean keyConfigured,
            int version, int routeVersion, UUID updatedBy) {}
    public record Settings(String name, String apiMode, String baseUrl, String chatPath,
            String modelsPath, Boolean enabled, Integer version, String reason) {}
    record TestSnapshot(Connection connection, String key) {
        @Override public String toString() { return "TestSnapshot[redacted]"; }
    }

    private final JdbcTemplate db;
    private final ProviderSecretCipher secrets;
    private final ProviderHttp http;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;

    ManagedProviders(JdbcTemplate db, ProviderSecretCipher secrets, ProviderHttp http,
            ObjectMapper json, PlatformTransactionManager manager) {
        this.db = db;
        this.secrets = secrets;
        this.http = http;
        this.json = json;
        transactions = new TransactionTemplate(manager);
        transactions.setTimeout(3);
    }

    public List<Connection> list() {
        return db.query(SELECT + "where api_mode is not null order by created_at, id", this::row);
    }

    public Optional<Connection> find(UUID id) {
        return db.query(SELECT + "where id = ? and api_mode is not null", this::row, id).stream().findFirst();
    }

    public Optional<Connection> byAlias(String alias) {
        return db.query(SELECT + "where alias = ? and api_mode is not null", this::row, alias).stream().findFirst();
    }

    public boolean configured(UUID id) {
        if (!secrets.available()) return false;
        return find(id).map(connection -> connection.enabled() && connection.keyConfigured()).orElse(false);
    }

    public String readKey(UUID id) { return storedKey(id, true); }

    public boolean secretStorageAvailable() { return secrets.available(); }

    @Transactional
    public Connection create(UUID actor, Settings input) {
        Settings valid = validate(input);
        lock();
        UUID id = UUID.randomUUID();
        String alias = "managed-" + UUID.randomUUID().toString().replace("-", "");
        db.update("""
            insert into studio_provider_connection
                (id, name, alias, vendor, channel, api_mode, base_url, chat_path, models_path, enabled, updated_by)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, id, valid.name(), alias, vendor(valid.apiMode()), MediaProviderRules.channel(valid.apiMode()), valid.apiMode(), valid.baseUrl(),
                valid.chatPath(), valid.modelsPath(), valid.enabled(), actor);
        audit(actor, id, "PROVIDER_SETTINGS_CREATE", valid.reason(), Map.of("apiMode", valid.apiMode()));
        return required(id);
    }

    @Transactional
    public Connection update(UUID actor, UUID id, Settings input) {
        Settings valid = validate(input);
        lock();
        Connection before = required(id);
        version(before, valid.version());
        boolean credentialDestinationChanged = !Objects.equals(before.apiMode(), valid.apiMode())
                || !Objects.equals(before.baseUrl(), valid.baseUrl());
        boolean destinationChanged = credentialDestinationChanged || !Objects.equals(before.chatPath(), valid.chatPath())
                || !Objects.equals(before.modelsPath(), valid.modelsPath());
        if (destinationChanged && Boolean.TRUE.equals(db.queryForObject("""
            select exists (select 1 from studio_generation_task t
                join studio_generation_quote q on q.id = t.quote_id
                join studio_model_revision m on m.id = q.model_id
                where m.provider_id = ? and t.status = 'RUNNING')
            """, Boolean.class, id))) {
            throw conflict("PROVIDER_BUSY", "该供应商仍有正在执行的任务，请等待完成后修改接口配置");
        }
        boolean routeChanged = destinationChanged || before.enabled() != valid.enabled();
        db.update("""
            update studio_provider_connection set name = ?, vendor = ?, channel = ?, api_mode = ?, base_url = ?, chat_path = ?,
                models_path = ?, enabled = ?, version = version + 1, route_version = route_version + ?, updated_by = ?,
                credential_cipher = case when ? then null else credential_cipher end,
                credential_updated_at = case when ? then null else credential_updated_at end
            where id = ?
            """, valid.name(), vendor(valid.apiMode()), MediaProviderRules.channel(valid.apiMode()), valid.apiMode(), valid.baseUrl(), valid.chatPath(),
                valid.modelsPath(), valid.enabled(), routeChanged ? 1 : 0, routeChanged ? actor : before.updatedBy(),
                credentialDestinationChanged, credentialDestinationChanged, id);
        if (routeChanged) {
            db.update("update studio_model_revision set status = 'SUSPENDED', version = version + 1 where provider_id = ? and status = 'PUBLISHED'", id);
        }
        audit(actor, id, "PROVIDER_SETTINGS_UPDATE", valid.reason(), Map.of("routeChanged", routeChanged,
                "credentialCleared", credentialDestinationChanged && before.keyConfigured()));
        return required(id);
    }

    @Transactional
    public void delete(UUID actor, UUID id, Integer expectedVersion, String rawReason) {
        String reason = note(rawReason);
        lock();
        Connection current = required(id);
        version(current, expectedVersion);
        if (Boolean.TRUE.equals(db.queryForObject(
                "select exists (select 1 from studio_model_revision where provider_id = ?)", Boolean.class, id))) {
            throw conflict("PROVIDER_REFERENCED", "该连接仍被模型记录引用（含历史版本），可在配置中停用该连接");
        }
        if (!Boolean.TRUE.equals(db.queryForObject(
                "select public.studio_remove_managed_provider(?, ?, ?)", Boolean.class, actor, id, expectedVersion))) {
            throw conflict("PROVIDER_VERSION_CONFLICT", "供应商配置或权限已变化，请刷新后再操作");
        }
        audit(actor, id, "PROVIDER_DELETED", reason, Map.of("apiMode", current.apiMode()));
    }

    @Transactional
    public Connection rotate(UUID actor, UUID id, String apiKey, Integer expectedVersion, String rawReason) {
        if (apiKey == null || !apiKey.matches("[!-~]{8,8191}")) throw invalid("请输入有效 API Key，不能包含空格、换行或非 ASCII 字符");
        String note = note(rawReason);
        if (note.contains(apiKey)) throw invalid("操作原因不能包含 API Key");
        lock();
        Connection before = required(id);
        version(before, expectedVersion);
        if (!MediaProviderRules.validCredential(before.apiMode(), apiKey)) {
            throw invalid("凭据格式与当前供应商通道不匹配");
        }
        byte[] envelope = secrets.encrypt(id, apiKey);
        db.update("""
            update studio_provider_connection set credential_cipher = ?, credential_updated_at = now(), version = version + 1
            where id = ?
            """, envelope, id);
        audit(actor, id, "PROVIDER_CREDENTIAL_ROTATE", note, Map.of("configured", true));
        return required(id);
    }

    public Map<String, Object> test(UUID actor, UUID id, Integer expectedVersion) {
        TestSnapshot snapshot = testSnapshot(id, expectedVersion);
        Connection connection = snapshot.connection();
        if (!MediaProviderRules.connectionTestSupported(connection.apiMode())) {
            throw invalid("该媒体通道未提供兼容的模型列表接口");
        }
        String key = snapshot.key();
        acquireTestLimit(actor);
        try {
            ProviderHttp.Response response = http.request(connection, "GET",
                    MediaProviderRules.connectionTestPath(connection.apiMode(), connection.modelsPath()), null,
                    key, 256 * 1024, Duration.ofSeconds(15));
            if (response.status() != 200) {
                audit(actor, id, "PROVIDER_CONNECTION_TEST", "检查供应商连接", Map.of("ok", false));
                throw new ApiException(response.status() == 429 ? 429 : 502, "PROVIDER_CONNECTION_REJECTED",
                        "连接未通过，请检查 API Key、接口路径和厂商账户权限");
            }
            JsonNode data = json.readTree(response.body());
            if (data == null || !data.path("data").isArray()) throw new IOException("Invalid model list");
            List<String> models = new ArrayList<>();
            for (JsonNode item : data.path("data")) {
                String model = item.path("id").asText("");
                if (models.size() >= 200) break;
                if (model.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,119}") && !model.contains(key)) models.add(model);
            }
            audit(actor, id, "PROVIDER_CONNECTION_TEST", "检查供应商连接", Map.of("ok", true, "modelCount", models.size()));
            return Map.of("ok", true, "models", models);
        } catch (IOException failure) {
            audit(actor, id, "PROVIDER_CONNECTION_TEST", "检查供应商连接", Map.of("ok", false));
            throw new ApiException(502, "PROVIDER_CONNECTION_UNAVAILABLE", "无法连接供应商，请检查接口配置和服务器网络");
        }
    }

    TestSnapshot testSnapshot(UUID id, Integer expectedVersion) {
        return Objects.requireNonNull(transactions.execute(transaction -> {
            // Settings and credential writers acquire this same catalog row exclusively.
            // Release the shared lock before DNS/TLS; only the consistent snapshot leaves this transaction.
            db.queryForObject("select singleton from studio_catalog_control where singleton for share", Boolean.class);
            Connection connection = required(id);
            if (expectedVersion != null) version(connection, expectedVersion);
            // Administrators can verify a disabled draft connection before enabling it.
            return new TestSnapshot(connection, storedKey(id, false));
        }));
    }

    private String storedKey(UUID id, boolean requireEnabled) {
        List<byte[]> rows = db.query("""
            select credential_cipher from studio_provider_connection
            where id = ? and api_mode is not null and credential_cipher is not null and (? = false or enabled)
            """, (row, index) -> row.getBytes(1), id, requireEnabled);
        if (rows.isEmpty()) throw new ApiException(503, "PROVIDER_CREDENTIAL_MISSING", "供应商尚未启用或没有配置凭据");
        String value = secrets.decrypt(id, rows.getFirst());
        if (!value.matches("[!-~]{8,8191}")) throw new ApiException(503, "PROVIDER_SECRET_UNAVAILABLE", "供应商凭据暂不可用");
        return value;
    }

    private Settings validate(Settings input) {
        String name = text(input.name(), 100, "请输入 100 字以内的供应商名称");
        String mode = choice(input.apiMode(), MediaProviderRules.apiModes(), "请选择支持的 API 模式");
        String defaultBase = MediaProviderRules.defaultBase(mode);
        String base = http.canonicalBaseUrl(input.baseUrl() == null || input.baseUrl().isBlank() ? defaultBase : input.baseUrl());
        String fixedBase = MediaProviderRules.fixedBase(mode);
        if (fixedBase != null && !fixedBase.equals(base)) {
            throw invalid("该媒体通道固定使用 " + fixedBase);
        }
        String chat = http.safePath(input.chatPath() == null || input.chatPath().isBlank() ? "/chat/completions" : input.chatPath());
        String models = http.safePath(input.modelsPath() == null || input.modelsPath().isBlank() ? "/models" : input.modelsPath());
        if (MediaProviderRules.isQwenMedia(mode)) {
            chat = "/compatible-mode/v1/chat/completions";
            models = "/compatible-mode/v1/models";
        } else if (fixedBase != null) {
            chat = "/chat/completions";
            models = MediaProviderRules.connectionTestPath(mode, "/models");
        }
        return new Settings(name, mode, base, chat, models, Boolean.TRUE.equals(input.enabled()), input.version(), note(input.reason()));
    }

    private static String note(String raw) {
        String value = reason(raw);
        if (value.matches("(?s).*sk-[A-Za-z0-9_-]{16,}.*")) throw invalid("操作原因不能包含 API Key");
        return value;
    }

    private static void version(Connection current, Integer expected) {
        if (expected == null || expected != current.version()) throw conflict("PROVIDER_VERSION_CONFLICT", "供应商配置已变化，请刷新后再操作");
    }

    private static String vendor(String mode) {
        return switch (mode) {
            case "ARK", "ARK_AGENT_PLAN" -> "VOLCENGINE_ARK";
            case "TOKEN_PLAN" -> "QWEN_TOKEN_PLAN";
            default -> mode;
        };
    }

    private Connection required(UUID id) { return find(id).orElseThrow(ReleaseInput::missing); }

    private Connection row(ResultSet row, int index) throws SQLException {
        return new Connection(row.getObject("id", UUID.class), row.getString("alias"), row.getString("name"), row.getString("api_mode"),
                row.getString("base_url"), row.getString("chat_path"), row.getString("models_path"), row.getBoolean("enabled"),
                row.getBoolean("key_configured"), row.getInt("version"), row.getInt("route_version"), row.getObject("updated_by", UUID.class));
    }

    private void lock() { db.queryForObject("select singleton from studio_catalog_control where singleton for update", Boolean.class); }

    private void audit(UUID actor, UUID provider, String action, String reason, Map<String, Object> details) {
        try {
            db.update("""
                insert into studio_admin_audit (id, actor_id, action, target_id, target_kind, reason, details)
                values (?, ?, ?, ?, 'provider', ?, cast(? as jsonb))
                """, UUID.randomUUID(), actor, action, provider, reason, json.writeValueAsString(details));
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Cannot serialize provider audit metadata");
        }
    }

    private void acquireTestLimit(UUID actor) {
        transactions.executeWithoutResult(transaction -> {
            rateBucket("provider-test:v1:global", 30);
            rateBucket("provider-test:v1:admin:" + actor, 6);
        });
    }

    private void rateBucket(String label, int limit) {
        byte[] hash;
        try { hash = MessageDigest.getInstance("SHA-256").digest(label.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 is unavailable"); }
        boolean allowed = !db.query("""
            insert into studio_auth_rate_limit as bucket (bucket_hash, attempts, expires_at)
            values (?, 1, now() + interval '60 seconds')
            on conflict (bucket_hash) do update set
                attempts = case when bucket.expires_at <= now() then 1 else bucket.attempts + 1 end,
                expires_at = case when bucket.expires_at <= now() then excluded.expires_at else bucket.expires_at end
            where bucket.expires_at <= now() or bucket.attempts < ? returning attempts
            """, (row, index) -> row.getInt(1), hash, limit).isEmpty();
        if (!allowed) throw new ApiException(429, "PROVIDER_TEST_RATE_LIMITED", "检查次数较多，请一分钟后再试");
    }
}
