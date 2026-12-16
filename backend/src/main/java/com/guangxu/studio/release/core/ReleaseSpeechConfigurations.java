package com.guangxu.studio.release.core;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.guangxu.studio.ApiException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static com.guangxu.studio.release.core.ReleaseInput.conflict;
import static com.guangxu.studio.release.core.ReleaseInput.invalid;

@Service
@Profile("release & (admin-api | user-api)")
public class ReleaseSpeechConfigurations {
    private static final String STATUS_QUERY = """
        select provider_id, active_provider_id, version, workspace_id, enabled, credential_cipher is not null as configured,
            published_revision, published_points, draft_revision, draft_points
        """;

    private final JdbcTemplate db;
    private final ProviderSecretCipher secrets;

    ReleaseSpeechConfigurations(JdbcTemplate db, ProviderSecretCipher secrets) {
        this.db = db;
        this.secrets = secrets;
    }

    public record Connection(String id, String workspaceId, @JsonIgnore String apiKey, int version) {
        @Override
        public String toString() {
            return "Connection[id=" + id + ", version=" + version + "]";
        }
    }

    record PublishedPrice(int revision, BigDecimal points) {}
    record Offered(String id, String name, boolean defaultModel, BigDecimal points, Integer priceRevision) {}
    record Catalog(String activeId, List<Provider> providers) {}
    record Provider(String id, String label, String model, String endpoint, List<ReleaseSpeechCatalog.Voice> voices,
                    String alignment, String notes, boolean implemented, boolean configured, Integer version,
                    String workspaceId, boolean enabled, PublishedPrice publishedPrice, PublishedPrice draftPrice) {}
    record Saved(int version, boolean credentialChanged) {}

    private record Status(String id, String activeId, int version, String workspaceId, boolean configured,
                          boolean enabled, PublishedPrice published, PublishedPrice draft) {}

    public Optional<Connection> active() {
        return readConnection("""
            select provider_id, workspace_id, credential_cipher, version from studio_active_speech_connection
            """);
    }

    Optional<Connection> enabled(String id) {
        return readConnection("""
            select provider_id, workspace_id, credential_cipher, version
            from studio_available_speech_connection where provider_id = ?
            """, id);
    }

    boolean managed() {
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from studio_voice_model_pricing where managed_routing)
            """, Boolean.class));
    }

    List<Offered> offered() {
        return db.query("""
            select provider_id, default_model, published_points, published_revision
            from studio_voice_model_pricing where enabled order by default_model desc, provider_id
            """, (row, index) -> {
                String id = row.getString("provider_id");
                return new Offered(id, ReleaseSpeechCatalog.find(id).orElseThrow().label(), row.getBoolean("default_model"),
                    row.getBigDecimal("published_points"), row.getObject("published_revision", Integer.class));
            });
    }

    Optional<PublishedPrice> publishedPrice(String id) {
        return db.query("""
            select published_points, published_revision from studio_voice_model_pricing
            where provider_id = ? and published_revision is not null
            """, (row, index) -> new PublishedPrice(row.getInt("published_revision"), row.getBigDecimal("published_points")), id)
            .stream().findFirst();
    }

    private Optional<Connection> readConnection(String sql, Object... args) {
        return db.query(sql, (row, index) -> {
                String id = row.getString("provider_id");
                return new Connection(id, row.getString("workspace_id"),
                    secrets.decrypt(auditTarget(id), row.getBytes("credential_cipher")), row.getInt("version"));
            }, args).stream().findFirst();
    }

    Catalog catalog() {
        List<Status> states = db.query(STATUS_QUERY + """
            from studio_speech_connection cross join studio_speech_control
            """, ReleaseSpeechConfigurations::status);
        Map<String, Status> byId = new HashMap<>();
        states.forEach(state -> byId.put(state.id(), state));
        String activeId = states.isEmpty() ? null : states.getFirst().activeId();
        return new Catalog(activeId, ReleaseSpeechCatalog.PROVIDERS.stream().map(provider -> {
            Status state = byId.get(provider.id());
            return new Provider(provider.id(), provider.label(), provider.model(), provider.endpoint(), provider.voices(),
                provider.alignment(), provider.notes(), provider.implemented(), state != null && state.configured(),
                state == null ? null : state.version(), state == null ? null : state.workspaceId(),
                state != null && state.enabled(), state == null ? null : state.published(), state == null ? null : state.draft());
        }).toList());
    }

    Saved save(String id, int expectedVersion, String apiKey, String workspaceId) {
        Status previous = lockConfiguration(id, expectedVersion);
        boolean cosyVoice = ReleaseSpeechCatalog.COSYVOICE.equals(id);
        String workspace = workspaceId == null ? previous.workspaceId() : workspaceId;
        if (cosyVoice && (workspace == null || !workspace.matches("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?"))) {
            throw invalid("请输入有效的百炼工作空间 ID");
        }
        if (!cosyVoice && workspace != null) throw invalid("该语音供应商不需要工作空间 ID");
        if (apiKey == null && !previous.configured()) throw invalid("首次配置时请输入 API Key");
        if (apiKey != null && !apiKey.matches("[!-~]{1,500}")) throw invalid("API Key 格式无效");
        if (apiKey != null && apiKey.toLowerCase(Locale.ROOT).startsWith("sk-sp-")) {
            throw invalid("Token Plan Key 无法用于产品后台，请填写对应平台的按量计费 API Key");
        }
        byte[] encrypted = apiKey == null ? null : secrets.encrypt(auditTarget(id), apiKey);
        int nextVersion = nextVersion(id, expectedVersion, workspace, encrypted);
        return new Saved(nextVersion, encrypted != null);
    }

    int activate(String id, int expectedVersion) {
        Status previous = lockConfiguration(id, expectedVersion);
        requireCredentials(previous);
        int version = updateAvailability(previous, true);
        setDefault(id);
        return version;
    }

    int availability(String id, int expectedVersion, boolean enabled) {
        Status previous = lockConfiguration(id, expectedVersion);
        if (enabled) requireCredentials(previous);
        int version = updateAvailability(previous, enabled);
        if (enabled && previous.activeId() == null) {
            setDefault(id);
        } else if (!enabled && id.equals(previous.activeId())) {
            String next = db.query("""
                select provider_id from studio_speech_connection where enabled order by provider_id limit 1
                """, (row, index) -> row.getString(1)).stream().findFirst().orElse(null);
            setDefault(next);
        }
        return version;
    }

    PublishedPrice savePriceDraft(String id, Integer expectedPublishedRevision, Integer expectedDraftRevision, BigDecimal points) {
        Status previous = lockPrice(id, expectedPublishedRevision, expectedDraftRevision);
        int revision = Math.incrementExact(previous.draft() == null
            ? Objects.requireNonNullElse(revision(previous.published()), 0) : previous.draft().revision());
        db.update("""
            update studio_speech_connection set draft_revision = ?, draft_points = ? where provider_id = ?
            """, revision, points, id);
        return new PublishedPrice(revision, points);
    }

    PublishedPrice publishPrice(String id, Integer expectedPublishedRevision, Integer expectedDraftRevision) {
        Status previous = lockPrice(id, expectedPublishedRevision, expectedDraftRevision);
        if (previous.draft() == null) throw conflict("VOICE_PRICE_DRAFT_REQUIRED", "请先保存模型费用草稿");
        db.update("""
            update studio_speech_connection
            set published_revision = draft_revision, published_points = draft_points, draft_revision = null, draft_points = null
            where provider_id = ?
            """, id);
        return previous.draft();
    }

    private void requireCredentials(Status previous) {
        if (!previous.configured()) throw invalid("请先保存该语音供应商的 API Key");
        if (previous.published() == null) throw invalid("请先发布该语音模型的口播费用");
        byte[] encrypted = db.queryForObject("select credential_cipher from studio_speech_connection where provider_id = ?",
            byte[].class, previous.id());
        secrets.decrypt(auditTarget(previous.id()), encrypted);
    }

    private int updateAvailability(Status previous, boolean enabled) {
        db.update("update studio_speech_connection set enabled = ?, version = version + 1 where provider_id = ?",
            enabled, previous.id());
        return previous.version() + 1;
    }

    private void setDefault(String id) {
        db.update("update studio_speech_control set active_provider_id = ?, managed_routing = true where singleton", id);
    }

    private Status lockConfiguration(String id, int expectedVersion) {
        Status current = lockProvider(id);
        if (current.version() != expectedVersion) throw stale();
        return current;
    }

    private Status lockPrice(String id, Integer expectedPublished, Integer expectedDraft) {
        Status current = lockProvider(id);
        if (!Objects.equals(revision(current.published()), expectedPublished)
                || !Objects.equals(revision(current.draft()), expectedDraft)) {
            throw conflict("VOICE_PRICE_VERSION_CONFLICT", "语音模型费用配置已更新，请刷新后重试");
        }
        return current;
    }

    private static Integer revision(PublishedPrice price) {
        return price == null ? null : price.revision();
    }

    private Status lockProvider(String id) {
        ReleaseSpeechCatalog.Definition provider = ReleaseSpeechCatalog.find(id).orElseThrow(ReleaseInput::missing);
        if (!provider.implemented()) throw invalid("该语音供应商的协议还未接入");
        db.queryForObject("select singleton from studio_speech_control where singleton for update", Boolean.class);
        return db.query(STATUS_QUERY + """
            from studio_speech_connection cross join studio_speech_control where provider_id = ?
            """, ReleaseSpeechConfigurations::status, id).stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    private static Status status(ResultSet row, int index) throws SQLException {
        return new Status(row.getString("provider_id"), row.getString("active_provider_id"), row.getInt("version"),
            row.getString("workspace_id"), row.getBoolean("configured"), row.getBoolean("enabled"),
            price(row, "published"), price(row, "draft"));
    }

    private static PublishedPrice price(ResultSet row, String state) throws SQLException {
        Integer revision = row.getObject(state + "_revision", Integer.class);
        return revision == null ? null : new PublishedPrice(revision, row.getBigDecimal(state + "_points"));
    }

    private int nextVersion(String id, int expectedVersion, String workspaceId, byte[] encrypted) {
        int count = db.update("""
            update studio_speech_connection set version = version + 1, workspace_id = ?,
                credential_cipher = coalesce(?, credential_cipher)
            where provider_id = ? and version = ?
            """, workspaceId, encrypted, id, expectedVersion);
        if (count != 1) throw stale();
        return expectedVersion + 1;
    }

    static UUID auditTarget(String id) {
        return UUID.nameUUIDFromBytes(("merchvibe:speech-connection:" + id).getBytes(StandardCharsets.UTF_8));
    }

    private static ApiException stale() {
        return conflict("VOICE_PROVIDER_VERSION_CONFLICT", "语音供应商配置已更新，请刷新后重试");
    }
}
