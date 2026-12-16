package com.guangxu.studio.release.core;

import com.fasterxml.jackson.core.type.TypeReference;
import com.guangxu.studio.ApiException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("release & (user-api | worker)")
public class ReleaseAudioAssetStore {
    public static final int MAX_MUSIC_BYTES = 20 * 1024 * 1024;
    private static final long MAX_PROJECT_BYTES = 100L * 1024 * 1024;
    private static final int MAX_PROJECT_ASSETS = 100;
    static final int PREVIEW_DAILY_LIMIT = 5;
    private static final int DRAFT_DAILY_LIMIT = 5;
    private static final int ACCOUNT_AUDIO_LOCK = 1480344101;
    private static final TypeReference<List<Cue>> CUES = new TypeReference<>() {};
    private static final String SELECT = """
        select id, content_type, bytes, duration_ms, cues
        from studio_project_audio_asset where project_id = ? and account_id = ?
        """;
    private final JdbcTemplate db;
    private final ReleaseJson json;

    ReleaseAudioAssetStore(JdbcTemplate db, ReleaseJson json) {
        this.db = db;
        this.json = json;
    }

    public record Cue(String text, int startMs, int endMs) {}
    public record Asset(UUID id, String contentType, byte[] bytes, int durationMs, List<Cue> cues) {}
    record PreviewReservation(UUID id, Asset cached) {}

    void requireProject(UUID owner, UUID project) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
            select exists (select 1 from studio_canvas_project where id = ? and account_id = ?)
            """, Boolean.class, project, owner))) throw ReleaseInput.missing();
    }

    public Asset require(UUID owner, UUID project, UUID id, String kind) {
        return db.query(SELECT + " and id = ? and kind = ?", mapper(), project, owner, id, kind)
            .stream().findFirst().orElseThrow(ReleaseAudioAssetStore::missing);
    }

    int durationMs(UUID owner, UUID project, UUID id, String kind) {
        return db.query("""
            select duration_ms from studio_project_audio_asset
            where project_id = ? and account_id = ? and id = ? and kind = ?
            """, (row, index) -> row.getInt(1), project, owner, id, kind)
            .stream().findFirst().orElseThrow(ReleaseAudioAssetStore::missing);
    }

    String voiceModelId(UUID owner, UUID project, UUID id) {
        List<String> models = db.query("""
            select voice_model_id from studio_project_audio_asset
            where project_id = ? and account_id = ? and id = ? and kind = 'VOICE'
            """, (row, index) -> row.getString(1), project, owner, id);
        if (models.isEmpty()) throw missing();
        return models.getFirst();
    }

    Asset read(UUID owner, UUID project, UUID id) {
        return db.query(SELECT + " and id = ?", mapper(), project, owner, id)
            .stream().findFirst().orElseThrow(ReleaseAudioAssetStore::missing);
    }

    boolean exists(UUID owner, UUID project, UUID id) {
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists (select 1 from studio_project_audio_asset
                where project_id = ? and account_id = ? and id = ?)
            """, Boolean.class, project, owner, id));
    }

    Optional<Asset> find(UUID owner, UUID project, String kind, byte[] fingerprint) {
        return db.query(SELECT + " and kind = ? and fingerprint = ?", mapper(), project, owner, kind, fingerprint)
            .stream().findFirst();
    }

    @Transactional(timeout = 5)
    public Asset saveMusic(UUID owner, UUID project, byte[] fingerprint, byte[] bytes, String contentType, int durationMs) {
        lock(owner);
        requireProject(owner, project);
        return find(owner, project, "MUSIC", fingerprint)
            .orElseGet(() -> insert(owner, project, "MUSIC", contentType, bytes, durationMs, fingerprint, List.of(), null));
    }

    @Transactional(timeout = 5)
    public PreviewReservation reservePreview(UUID owner, UUID project, byte[] fingerprint) {
        lock(owner);
        requireProject(owner, project);
        Optional<Asset> cached = find(owner, project, "VOICE", fingerprint);
        if (cached.isPresent()) return new PreviewReservation(null, cached.orElseThrow());
        requireCapacity(owner, project, 1);
        return new PreviewReservation(reserveVoiceAttempt(owner, project, false), null);
    }

    @Transactional(timeout = 5)
    public UUID reserveDraft(UUID owner, UUID project) {
        lock(owner);
        requireProject(owner, project);
        return reserveVoiceAttempt(owner, project, true);
    }

    private UUID reserveVoiceAttempt(UUID owner, UUID project, boolean draft) {
        String operation = draft ? "DRAFT" : "PREVIEW";
        if (Boolean.TRUE.equals(db.queryForObject("""
            select exists (select 1 from studio_voice_preview_attempt
                where account_id = ? and operation = ? and completed_at is null
                    and created_at > clock_timestamp() - interval '2 minutes')
            """, Boolean.class, owner, operation))) {
            throw new ApiException(409, "VOICE_" + operation + "_IN_PROGRESS",
                draft ? "口播正在拟稿，请稍后再试。" : "已有口播正在合成，请稍后再试。");
        }
        int used = db.queryForObject("""
            select count(*) from studio_voice_preview_attempt
            where account_id = ? and operation = ? and created_at >= date_trunc('day', clock_timestamp(), 'Asia/Shanghai')
            """, Integer.class, owner, operation);
        if (used >= (draft ? DRAFT_DAILY_LIMIT : PREVIEW_DAILY_LIMIT)) {
            throw new ApiException(429, "VOICE_" + operation + "_LIMIT",
                draft ? "今天的 AI 口播拟稿次数已用完。" : "今天的口播试听额度已用完。");
        }
        UUID id = UUID.randomUUID();
        db.update("insert into studio_voice_preview_attempt (id, account_id, project_id, operation) values (?, ?, ?, ?)",
            id, owner, project, operation);
        return id;
    }

    @Transactional(timeout = 5)
    public Asset completePreview(UUID owner, UUID project, UUID reservation, byte[] fingerprint, byte[] bytes,
                                 int durationMs, List<Cue> cues, String voiceModelId) {
        lock(owner);
        int updated = db.update("""
            update studio_voice_preview_attempt set completed_at = clock_timestamp()
            where id = ? and account_id = ? and project_id = ? and operation = 'PREVIEW' and completed_at is null
              and created_at > clock_timestamp() - interval '2 minutes'
            """, reservation, owner, project);
        if (updated != 1) throw new ApiException(409, "VOICE_PREVIEW_UNAVAILABLE", "口播试听已失效，请重新试听。");
        return insert(owner, project, "VOICE", "audio/wav", bytes, durationMs, fingerprint, cues, voiceModelId);
    }

    void finishAttempt(UUID owner, UUID reservation) {
        db.update("""
            update studio_voice_preview_attempt set completed_at = clock_timestamp()
            where id = ? and account_id = ? and completed_at is null
            """, reservation, owner);
    }

    void cleanPreviewAttempts() {
        db.update("""
            delete from studio_voice_preview_attempt where id in (
                select id from studio_voice_preview_attempt
                where created_at < clock_timestamp() - interval '2 days' order by created_at limit 200)
            """);
    }

    private Asset insert(UUID owner, UUID project, String kind, String contentType, byte[] bytes, int durationMs,
                         byte[] fingerprint, List<Cue> cues, String voiceModelId) {
        requireCapacity(owner, project, bytes.length);
        UUID id = UUID.randomUUID();
        db.update("""
            insert into studio_project_audio_asset (
                id, project_id, account_id, kind, content_type, duration_ms, bytes, fingerprint, cues, voice_model_id)
            values (?, ?, ?, ?, ?, ?, ?, ?, cast(? as jsonb), ?)
            """, id, project, owner, kind, contentType, durationMs, bytes, fingerprint, json.encode(cues), voiceModelId);
        return new Asset(id, contentType, bytes, durationMs, cues);
    }

    private void requireCapacity(UUID owner, UUID project, int bytes) {
        boolean room = Boolean.TRUE.equals(db.queryForObject("""
            select count(*) < ? and coalesce(sum(octet_length(bytes)), 0) + ? <= ?
            from studio_project_audio_asset where project_id = ? and account_id = ?
            """, Boolean.class, MAX_PROJECT_ASSETS, bytes, MAX_PROJECT_BYTES, project, owner));
        if (!room) throw new ApiException(409, "AUDIO_STORAGE_LIMIT", "当前项目的音频空间已满。");
    }

    private void lock(UUID owner) {
        db.queryForList("select pg_advisory_xact_lock(?, ?)", ACCOUNT_AUDIO_LOCK, owner.hashCode());
    }

    private RowMapper<Asset> mapper() {
        return (row, index) -> new Asset(row.getObject("id", UUID.class), row.getString("content_type"), row.getBytes("bytes"),
            row.getInt("duration_ms"), json.decode(row.getString("cues"), CUES));
    }

    private static ApiException missing() {
        return new ApiException(404, "AUDIO_ASSET_NOT_FOUND", "未找到项目音频。");
    }
}
