package com.guangxu.studio.release.core;

import static com.guangxu.studio.release.core.ReleaseInput.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.ReferenceImageStore;
import com.guangxu.studio.release.ReferenceImageStore.TaskInput;
import com.guangxu.studio.release.ReleaseImageUpload;
import com.guangxu.studio.release.provider.RegionImageTools;
import com.guangxu.studio.release.provider.ReleaseMediaStore;
import com.guangxu.studio.release.provider.VideoEditMedia;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("release")
public class ReleaseJobs {
    static final int QUOTES_PER_MINUTE = 30;
    static final int MAX_UNUSED_QUOTES = 20;
    static final int QUOTE_CLEANUP_BATCH = 200;
    private static final int MAX_HIGH_SPEED_LIMIT = 32;
    private static final String DECIMAL_VIDEO_EDIT_PRICING = "decimalVideoEditPricing";
    private static final String MEASURED_VOICE_VIDEO_MS = "measuredVoiceVideoMs";
    private static final int HIGH_SPEED_ADMISSION_LOCK = 570126377;
    private static final int MEDIA_CLEANUP_BATCH = 24;
    private static final int IMAGE_HISTORY_PAGE_SIZE = 24;
    private static final int SESSION_PAGE_SIZE = 12;
    private static final int SESSION_TASK_PAGE_SIZE = 24;
    private static final Set<String> IMAGE_HISTORY_STATUSES = Set.of(
        "ALL", "ACTIVE", "QUEUED", "RUNNING", "SUCCEEDED", "FAILED", "CANCELED");
    private static final int POSTER_MAX_ATTEMPTS = 3;
    private static final int GENERATION_MAX_ATTEMPTS = 180;
    private static final String GENERATION_EXPIRED = """
        coalesce(t.first_claimed_at, t.created_at) <= clock_timestamp() - interval '30 minutes'
        """;
    private static final String VIEWABLE_MEDIA = """
        t.status = 'SUCCEEDED' and t.media_deleted_at is null and t.media_cleaned_at is null
        and (t.media_expires_at is null or t.media_expires_at > clock_timestamp()
            or public.studio_media_referenced(t.account_id, 'TASK', t.id))
        """;
    private static final String VIEWABLE_IMAGE = """
        from studio_generation_task t
        join studio_generation_quote q on q.id = t.quote_id
        join studio_model_revision m on m.id = q.model_id
        where t.id = ? and t.account_id = ? and m.type = 'IMAGE'
          and jsonb_array_length(t.result_urls) > ? and
        """ + VIEWABLE_MEDIA;
    private static final String SAVED_MEDIA = """
        t.status = 'SUCCEEDED' and t.media_deleted_at is null and t.media_cleaned_at is null
        and ((t.storage_state is distinct from 'TEMPORARY'
                and (t.media_expires_at is null or t.media_expires_at > statement_timestamp()))
            or public.studio_media_referenced(t.account_id, 'TASK', t.id))
        """;
    private static final String SESSION_TASK_TYPE = """
        and (cast(? as text) is null or exists (
            select 1 from studio_generation_quote q
            join studio_model_revision m on m.id = q.model_id
            where q.id = t.quote_id and m.type = ?))
        """;
    private static final String TASK_SELECT = """
        select t.id, t.account_id, t.quote_id, t.status, t.created_at, t.attempts, t.upstream_job_id,
            t.canvas_project_id, t.canvas_target_item_id, t.create_canvas_project, t.session_id,
            t.error_code, t.result_urls, t.processing_stage, t.completed_at, t.first_claimed_at,
            t.preparation_started_at, t.generation_started_at, t.delivery_started_at,
            (%s) as execution_expired,
            t.storage_auto_save, t.storage_auto_cleanup, t.storage_retention_days,
            case when kept.active then null else t.media_expires_at end as media_expires_at,
            t.poster_ready, (t.poster_attempts < %d or t.poster_retry_at > statement_timestamp()) as poster_pending,
            case when t.media_deleted_at is not null then 'DELETED'
                 when kept.active then 'SAVED'
                 when t.media_expires_at <= statement_timestamp() then 'EXPIRED'
                 else t.storage_state end as visible_storage_state,
            q.model_id, q.model_version, q.prompt, q.points, q.params, q.adapt_aspect_ratio,
            q.reference_image_id, q.reference_asset_project_id, q.reference_asset_id, q.reference_task_media_index,
            q.optimizer_model_id, q.optimizer_model_version, q.image_edit, q.video_edit,
            case when q.image_edit is not null or q.video_edit is not null then (
                select count(*)::int
                from studio_generation_task sibling
                join studio_generation_quote sq on sq.id = sibling.quote_id
                where sibling.account_id = t.account_id
                  and coalesce(sibling.session_id, sibling.id) = coalesce(t.session_id, t.id)
                  and (case when q.image_edit is not null then sq.image_edit is not null else sq.video_edit is not null end)
                  and (sibling.created_at < t.created_at or (sibling.created_at = t.created_at and sibling.id <= t.id))
            ) end as edit_sequence,
            (m.type = 'VIDEO' and m.provider_model = 'wan3.0-video'
              and ((p.api_mode = 'TOKEN_PLAN' and p.base_url = 'https://token-plan.maas.qianwenaiapi.com')
                or (p.api_mode = 'QWEN_METERED' and p.base_url = 'https://maas.qianwenaiapi.com'))
              and p.enabled and m.status = 'PUBLISHED'
              and m.provider_version = p.route_version) as video_edit_supported,
            m.name, m.type, q.generation_mode as mode, a.email
        from studio_generation_task t
        join studio_generation_quote q on q.id = t.quote_id
        join studio_model_revision m on m.id = q.model_id
        left join studio_provider_connection p on p.id = m.provider_id
        join studio_account a on a.id = t.account_id
        cross join lateral (
            select case when t.media_expires_at is not null and t.media_deleted_at is null and t.media_cleaned_at is null
                then public.studio_media_referenced(t.account_id, 'TASK', t.id) else false end as active
        ) kept
        """.formatted(GENERATION_EXPIRED, POSTER_MAX_ATTEMPTS);

    private static final TypeReference<Map<String, Object>> PARAMS = new TypeReference<>() {};
    private static final TypeReference<List<String>> URLS = new TypeReference<>() {};
    private static final TypeReference<RegionEdit> REGION_EDIT = new TypeReference<>() {};
    private static final TypeReference<VideoEdit> VIDEO_EDIT = new TypeReference<>() {};

    public record Rect(Integer x, Integer y, Integer width, Integer height, Integer imageWidth, Integer imageHeight) {}

    public record RegionEdit(UUID projectId, UUID itemId, String sourceType, UUID sourceId, int mediaIndex, Rect rect,
                             boolean autoReplace) {
        public boolean standalone() {
            return projectId == null && itemId == null && "TASK".equals(sourceType);
        }

        public boolean usesSnapshot() {
            return "REFERENCE".equals(sourceType) || "UPLOAD".equals(sourceType);
        }
    }

    record RegionGeneration(String mode, UUID modelId, String quality, String ratio) {}

    record AssetReference(UUID projectId, UUID id, Integer taskMediaIndex) {
        AssetReference(UUID projectId, UUID id) {
            this(projectId, id, null);
        }

        boolean standaloneTask() {
            return projectId == null && taskMediaIndex != null;
        }
    }

    public record VideoEdit(UUID projectId, UUID itemId, UUID sourceId, int startMs, int endMs) {
        public boolean standalone() {
            return projectId == null && itemId == null;
        }

        public int durationSeconds() {
            int seconds = (endMs - startMs + 999) / 1000;
            return standalone() ? Math.max(2, seconds) : seconds;
        }
    }

    public record CommerceSource(UUID projectId, UUID itemId, UUID sourceId, int mediaIndex, boolean alreadyComposed,
                                 String generationMode) {}

    private static CommerceSource readCommerceSource(Map<String, Object> params) {
        if (!(params.get("commerceSource") instanceof Map<?, ?> source)) return null;
        return new CommerceSource(id((String) source.get("projectId")), id((String) source.get("itemId")),
            id((String) source.get("sourceId")), ((Number) source.get("mediaIndex")).intValue(),
            Boolean.TRUE.equals(source.get("alreadyComposed")), (String) source.get("generationMode"));
    }

    private static boolean textOptimization(UUID optimizer, boolean hasReferenceImage, RegionEdit regionEdit, VideoEdit videoEdit) {
        return optimizer != null && !hasReferenceImage && regionEdit == null && videoEdit == null;
    }

    public record Claim(UUID id, UUID lease, UUID owner, String modelId, String providerAlias, String providerModel,
                        String type, String mode, String prompt, Map<String, Object> params, String upstreamJobId, int attempts,
                        UUID referenceImageId, boolean hasReferenceImage, UUID optimizerId, Integer optimizerVersion,
                        RegionEdit regionEdit, VideoEdit videoEdit, boolean adaptAspectRatio) {
        public CommerceSource commerceSource() { return readCommerceSource(params); }

        public boolean optimizesTextPrompt() {
            return textOptimization(optimizerId, hasReferenceImage, regionEdit, videoEdit);
        }
    }

    public record PosterClaim(UUID id, int attempt, OffsetDateTime leaseUntil) {}

    @FunctionalInterface
    public interface PosterPublisher {
        void publish() throws IOException;
    }

    record Task(UUID id, UUID account, UUID quote, UUID model, int version, String modelName, String type, String mode,
                String email, String prompt, BigDecimal points, Map<String, Object> params, String status, OffsetDateTime createdAt,
                int attempts, String upstreamJobId, String errorCode, List<String> resultUrls, String stage, boolean delivering,
                boolean executionExpired,
                UUID referenceImageId, AssetReference referenceAsset, UUID optimizerId, Integer optimizerVersion,
                Map<String, Long> timings,
                OffsetDateTime completedAt, OffsetDateTime mediaExpiresAt, String storageState,
                Boolean autoSaveMedia, Boolean autoCleanupMedia, Integer retentionDays,
                boolean posterReady, boolean posterPending, boolean createCanvasProject, UUID canvasProjectId,
                UUID canvasTargetItemId, UUID sessionId,
                RegionEdit regionEdit, VideoEdit videoEdit, Integer editSequence, boolean videoEditSupported, boolean adaptAspectRatio) {
        UUID sessionRoot() {
            return sessionId == null ? id : sessionId;
        }

        boolean matchesSession(UUID requested) {
            return Objects.equals(sessionId, requested)
                || requested == null && ((referenceAsset != null && referenceAsset.standaloneTask())
                    || (regionEdit != null && regionEdit.standalone()) || (videoEdit != null && videoEdit.standalone()));
        }

        boolean hasReferenceImage() {
            return referenceImageId != null || referenceAsset != null;
        }

        boolean optimizesTextPrompt() {
            return textOptimization(optimizerId, hasReferenceImage(), regionEdit, videoEdit);
        }

        boolean canvasRequested() {
            return regionEdit == null && videoEdit == null && (createCanvasProject || canvasProjectId != null);
        }

        boolean matchesCanvasDestination(boolean create, UUID project, UUID targetItem) {
            if (regionEdit != null || videoEdit != null || commerceSource() != null) return !create && project == null && targetItem == null;
            return createCanvasProject == create && (create || Objects.equals(canvasProjectId, project))
                && Objects.equals(canvasTargetItemId, targetItem);
        }

        CommerceSource commerceSource() { return readCommerceSource(params); }

        String sourceGenerationMode() {
            CommerceSource source = commerceSource();
            return source != null && source.generationMode() != null ? source.generationMode() : mode;
        }

        Map<String, Object> view(String reference, boolean admin) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", reference);
            result.put("taskId", reference);
            result.put("type", type);
            result.put("mode", mode);
            if (!admin) result.put("modelId", model);
            result.put("modelName", modelName);
            result.put("status", status);
            if (!admin && "RUNNING".equals(status) && delivering) result.put("stage", "DELIVERING");
            else if (stage != null) result.put("stage", "UNDERSTANDING".equals(stage) && optimizesTextPrompt()
                ? "OPTIMIZING_PROMPT" : stage);
            result.put("cancellable", "QUEUED".equals(status));
            result.put("points", points);
            if (!admin) result.put("prompt", prompt);
            result.put("createdAt", createdAt);
            List<String> visibleResults = admin || "DELETED".equals(storageState) || "EXPIRED".equals(storageState)
                ? List.of() : resultUrls;
            result.put("resultUrl", visibleResults.isEmpty() ? null : visibleResults.getFirst());
            result.put("resultUrls", visibleResults);
            result.put("errorCode", errorCode);
            String downloadHint = ProviderDownloadHosts.hint(errorCode);
            if (downloadHint != null) result.put("errorHint", admin ? downloadHint : "服务端下载配置异常，请联系管理员。");
            if ("TASK_EXECUTION_EXPIRED".equals(errorCode)) result.put("errorHint", "任务已超时结束，已释放冻结余额。");
            if (!admin) {
                result.put("sessionId", sessionRoot());
                result.put("completedAt", completedAt);
                result.put("storageState", storageState);
                result.put("mediaExpiresAt", mediaExpiresAt);
                if (canvasRequested()) result.put("canvasRequested", true);
                if (canvasProjectId != null) result.put("canvasProjectId", canvasProjectId);
                if (canvasTargetItemId != null) result.put("canvasTargetItemId", canvasTargetItemId);
                if (regionEdit != null) result.put("imageEdit", regionEdit);
                if (videoEdit != null) result.put("videoEdit", videoEdit);
                if (editSequence != null) result.put("editSequence", editSequence);
                CommerceSource source = commerceSource();
                if (source != null) result.put("commerceSource", source);
                if (source != null || params.containsKey(ReleaseCommerce.PRICE_SNAPSHOT) || params.containsKey(DECIMAL_VIDEO_EDIT_PRICING)) {
                    var publicParams = new LinkedHashMap<>(params);
                    publicParams.remove("commerceSource");
                    publicParams.remove(ReleaseCommerce.PRICE_SNAPSHOT);
                    publicParams.remove(DECIMAL_VIDEO_EDIT_PRICING);
                    publicParams.remove(MEASURED_VOICE_VIDEO_MS);
                    result.put("params", publicParams);
                } else {
                    result.put("params", params);
                }
                if (referenceImageId != null) result.put("referenceImageId", referenceImageId);
                if (referenceAsset != null) {
                    if (referenceAsset.projectId() != null) result.put("referenceAssetProjectId", referenceAsset.projectId());
                    if (referenceAsset.taskMediaIndex() == null) result.put("referenceAssetId", referenceAsset.id());
                    else {
                        result.put("referenceTaskId", referenceAsset.id());
                        result.put("referenceTaskMediaIndex", referenceAsset.taskMediaIndex());
                    }
                }
                if ("IMAGE".equals(type) && !timings.isEmpty()) result.put("timings", timings);
                if ("VIDEO".equals(type) && "SUCCEEDED".equals(status) && !visibleResults.isEmpty()) {
                    result.put("videoEditSupported", videoEditSupported);
                    if (posterReady) result.put("posterUrl", "/api/v1/generation/tasks/" + id + "/poster");
                    else if (posterPending) result.put("posterPending", true);
                }
            }
            if (admin) result.put("user", email.substring(0, 1) + "***@***");
            if (admin && !timings.isEmpty()) result.put("timings", timings);
            return result;
        }

        Map<String, Object> userView() {
            return view(id.toString(), false);
        }
    }

    private record Quote(UUID model, int version, BigDecimal points, boolean fresh, String mode, UUID referenceImageId,
                         AssetReference referenceAsset, UUID optimizerId, Integer optimizerVersion, RegionEdit regionEdit,
                         VideoEdit videoEdit, Map<String, Object> params, boolean adaptAspectRatio,
                         BigDecimal listPoints, BillingTerms billing) {}
    private record GeneratedImage(String quality, boolean adaptAspectRatio) {}
    private record CompositionInput(Task task, CommerceSource source) {}
    private record Wallet(String plan, BigDecimal available) {}
    record Price(BigDecimal points, BigDecimal generationPoints, BigDecimal referenceAnalysisPoints) {}
    private static final BigDecimal ENTERPRISE_RATE = new BigDecimal("0.625");
    private record BillingTerms(boolean generation, boolean addons) {
        BigDecimal total(BigDecimal generationPoints, BigDecimal extraPoints) {
            BigDecimal eligible = (generation ? generationPoints : BigDecimal.ZERO)
                .add(addons ? extraPoints : BigDecimal.ZERO);
            return generationPoints.add(extraPoints).subtract(eligible)
                .add(eligible.multiply(ENTERPRISE_RATE)).setScale(2, RoundingMode.HALF_UP);
        }
    }
    private record BilledQuote(Price price, List<ReleaseCommerce.Charge> charges, BigDecimal commercePoints,
                               BigDecimal total, BigDecimal listPoints, BillingTerms terms) {}
    record ImageHistory(List<Map<String, Object>> items, List<String> models, String nextCursor) {}
    record WorkStorage(int limit, long used, int retentionDays) {}
    private record StoragePreferences(boolean autoSave, boolean autoCleanup) {}
    private record StorageTier(int limit, int days) {
        static StorageTier forPlan(String plan) {
            return switch (plan) {
                case "BASIC" -> new StorageTier(7, 30);
                case "PRO" -> new StorageTier(30, 30);
                case "FLAGSHIP" -> new StorageTier(60, 90);
                default -> new StorageTier(2, 7);
            };
        }
    }

    private final JdbcTemplate db;
    private final ReleaseCatalog catalog;
    private final ReleaseJson json;
    private final ReleaseCanvasProjects canvasProjects;
    private final ObjectProvider<ReleaseCanvasAssets> canvasAssets;
    private final ObjectProvider<ReferenceImageStore> referenceImages;
    private final ObjectProvider<ReleaseMediaStore> media;
    private final ReleaseCommerce commerce;
    private final ReleaseCommerceLogoStore commerceLogos;
    private final ObjectProvider<ReleaseAudioAssetStore> audioAssets;
    private final int imageLimit;
    private final int videoLimit;
    private final String providerLimits;
    @Value("${STUDIO_ENTERPRISE_DISCOUNT_IMAGE:false}")
    private boolean enterpriseDiscountImage;
    @Value("${STUDIO_ENTERPRISE_DISCOUNT_ADDONS:false}")
    private boolean enterpriseDiscountAddons;

    ReleaseJobs(JdbcTemplate db, ReleaseCatalog catalog, ReleaseJson json, ReleaseCanvasProjects canvasProjects,
            ObjectProvider<ReferenceImageStore> referenceImages, ObjectProvider<ReleaseCanvasAssets> canvasAssets,
            ObjectProvider<ReleaseMediaStore> media, ReleaseCommerce commerce, ReleaseCommerceLogoStore commerceLogos,
            ObjectProvider<ReleaseAudioAssetStore> audioAssets,
            @Value("${studio.release.high-speed-image-limit:2}") int imageLimit,
            @Value("${studio.release.high-speed-video-limit:1}") int videoLimit,
            @Value("${studio.release.high-speed-provider-limits:}") String overrides) {
        this.db = db;
        this.catalog = catalog;
        this.json = json;
        this.canvasProjects = canvasProjects;
        this.canvasAssets = canvasAssets;
        this.referenceImages = referenceImages;
        this.media = media;
        this.commerce = commerce;
        this.commerceLogos = commerceLogos;
        this.audioAssets = audioAssets;
        this.imageLimit = validateHighSpeedLimit(imageLimit);
        this.videoLimit = validateHighSpeedLimit(videoLimit);
        this.providerLimits = json.encode(readProviderLimits(overrides));
    }

    private static Map<String, Map<String, Integer>> readProviderLimits(String overrides) {
        Map<String, Map<String, Integer>> limits = new LinkedHashMap<>();
        if (overrides.isBlank()) return limits;
        for (String entry : overrides.split(",", -1)) {
            String[] fields = entry.strip().split(":", -1);
            if (fields.length != 3 || !fields[0].matches("[a-z][a-z0-9-]{0,47}")
                    || !fields[1].matches("[0-9]{1,2}") || !fields[2].matches("[0-9]{1,2}")) {
                throw new IllegalArgumentException("Invalid high-speed provider limits; expected alias:images:videos");
            }
            Map<String, Integer> quota = Map.of("IMAGE", validateHighSpeedLimit(Integer.parseInt(fields[1])),
                    "VIDEO", validateHighSpeedLimit(Integer.parseInt(fields[2])));
            if (limits.putIfAbsent(fields[0], quota) != null) {
                throw new IllegalArgumentException("Duplicate alias in high-speed provider limits");
            }
        }
        return limits;
    }

    private static int validateHighSpeedLimit(int limit) {
        if (limit < 1 || limit > MAX_HIGH_SPEED_LIMIT) {
            throw new IllegalArgumentException("High-speed provider limits must be 1–" + MAX_HIGH_SPEED_LIMIT);
        }
        return limit;
    }
    @Transactional(timeout = 5)
    public Map<String, Object> quote(UUID user, String requestedType, String requestedMode, String modelId,
                                     String requestedPrompt, Map<String, Object> input) {
        return quote(user, requestedType, requestedMode, modelId, requestedPrompt, input, null, null, null, null, false);
    }

    @Transactional(timeout = 5)
    public Map<String, Object> quote(UUID user, String requestedType, String requestedMode, String modelId,
                                     String requestedPrompt, Map<String, Object> input, UUID referenceImageId,
                                     AssetReference referenceAsset, boolean optimizePrompt) {
        return quote(user, requestedType, requestedMode, modelId, requestedPrompt, input, referenceImageId, referenceAsset,
            null, null, optimizePrompt);
    }

    @Transactional(timeout = 5)
    public Map<String, Object> quoteRegion(UUID user, String requestedMode, String modelId, String instruction, RegionEdit edit) {
        return quote(user, "IMAGE", requestedMode, modelId, instruction, null, null, null, edit, null, false);
    }

    @Transactional(timeout = 5)
    public Map<String, Object> quoteVideoEdit(UUID user, String instruction, VideoEdit edit) {
        return quote(user, "VIDEO", null, null, instruction, null, null, null, null, edit, false);
    }

    @Transactional(timeout = 5)
    public Map<String, Object> quoteStandaloneVideoEdit(UUID user, String requestedMode, String modelId,
            String instruction, VideoEdit edit, int sourceDurationMs, double sourceFps) {
        if (edit == null || !edit.standalone() || sourceDurationMs < VideoEditMedia.MIN_CLIP_MS || sourceDurationMs > 31_000
                || !Double.isFinite(sourceFps) || sourceFps < 16 || sourceFps > 60
                || edit.startMs() < 0 || edit.endMs() > sourceDurationMs + 1
                || edit.endMs() - edit.startMs() < VideoEditMedia.MIN_CLIP_MS
                || edit.endMs() - edit.startMs() > VideoEditMedia.MAX_CLIP_MS) {
            throw invalid("请选择有效的 1 到 12 秒视频片段");
        }
        return quote(user, "VIDEO", requestedMode, modelId, instruction,
            Map.of("sourceDurationMs", sourceDurationMs, "sourceFrameRate", sourceFps),
            null, null, null, edit, false);
    }

    @Transactional(timeout = 5)
    public Map<String, Object> quoteCommerce(UUID user, UUID projectId, UUID itemId, UUID expectedSource,
                                             Integer expectedIndex, Object options) {
        Wallet wallet = lockWallet(user);
        CompositionInput input = compositionInput(user, projectId, itemId, expectedSource, expectedIndex);
        var params = new LinkedHashMap<>(input.task().params());
        var settings = ReleaseCommerce.normalize(options, input.task().type());
        params.put("commerce", settings);
        params.remove("audioSkillOperation");
        if (settings.containsKey("musicTrack") && params.get("videoAudio") instanceof Map<?, ?> previous) {
            var audio = new LinkedHashMap<>(previous);
            audio.remove("musicAssetId");
            params.put("videoAudio", audio);
        }
        return quoteComposition(user, wallet, input, params, commerce.quoteBreakdown(params));
    }

    @Transactional(timeout = 5)
    public void requireVoiceVideo(UUID user, UUID projectId, UUID itemId, UUID sourceId) {
        CompositionInput input = compositionInput(user, projectId, itemId, sourceId, 0);
        if (!"VIDEO".equals(input.task().type())) throw invalid("请选择当前画布中的视频");
    }

    @Transactional(timeout = 5)
    public Map<String, Object> quoteAudio(UUID user, UUID projectId, UUID itemId, UUID expectedSource,
                                         String operation, String musicTrack, UUID musicAsset, UUID voiceAsset,
                                         Boolean muteOriginal, Integer measuredVideoMs) {
        Wallet wallet = lockWallet(user);
        CompositionInput input = compositionInput(user, projectId, itemId, expectedSource, 0);
        if (!"VIDEO".equals(input.task().type())) throw invalid("请选择当前画布中的视频");
        var params = new LinkedHashMap<>(input.task().params());
        Map<String, Object> settings = copySettings(params.get("commerce"));
        Map<String, Object> audio = copySettings(params.get("videoAudio"));
        boolean musicRequested = musicTrack != null || musicAsset != null;
        if ((musicTrack != null && musicAsset != null) || (musicTrack != null && !ReleaseCommerce.knownMusic(musicTrack))) {
            throw invalid("请选择一首曲库音乐或上传的音乐");
        }
        String voiceModel = null;
        if ("MUSIC".equals(operation)) {
            if (!musicRequested || voiceAsset != null) throw invalid("请选择一首曲库音乐或上传的音乐");
        } else if ("VOICE".equals(operation)) {
            if (voiceAsset == null) throw invalid("请先生成并确认口播试听");
            var store = audioAssets.getIfAvailable();
            if (store == null) throw conflict("VIDEO_AUDIO_UNAVAILABLE", "此站点尚未启用视频音频技能");
            voiceModel = store.voiceModelId(user, projectId, voiceAsset);
            audio.put("voiceAssetId", voiceAsset.toString());
        } else {
            throw invalid("请选择有效的视频技能");
        }
        if (musicRequested) {
            settings.remove("musicTrack");
            audio.remove("musicAssetId");
            if (musicTrack != null) settings.put("musicTrack", musicTrack);
            if (musicAsset != null) audio.put("musicAssetId", musicAsset.toString());
        }
        if (muteOriginal != null) audio.put("muteOriginal", muteOriginal);
        params.put("commerce", settings);
        params.put("videoAudio", audio);
        if (measuredVideoMs != null) params.put(MEASURED_VOICE_VIDEO_MS, measuredVideoMs);
        params.put("audioSkillOperation", operation);
        return quoteComposition(user, wallet, input, params,
            commerce.quoteAudioBreakdown(params, operation, voiceModel, musicRequested));
    }

    private static Map<String, Object> copySettings(Object value) {
        var copy = new LinkedHashMap<String, Object>();
        if (value instanceof Map<?, ?> saved) saved.forEach((key, entry) -> copy.put((String) key, entry));
        return copy;
    }

    private CompositionInput compositionInput(UUID user, UUID projectId, UUID itemId, UUID expectedSource,
                                               Integer expectedIndex) {
        canvasProjects.lock(user);
        var item = requireCommerceItem(user, projectId, itemId);
        if ((expectedSource != null && !expectedSource.equals(item.sourceId())) || (expectedIndex != null && expectedIndex != 0)) {
            throw commerceSourceChanged();
        }
        Task original = requireCommerceMedia(user, item.sourceId(), item.type());
        var source = new CommerceSource(projectId, itemId, original.id(), 0, original.params().containsKey("commerce"),
            original.sourceGenerationMode());
        requireCommerceFile(source, item.type());
        return new CompositionInput(original, source);
    }

    private Map<String, Object> quoteComposition(UUID user, Wallet wallet, CompositionInput input, Map<String, Object> params,
                                                 List<ReleaseCommerce.Charge> breakdown) {
        Task original = input.task();
        CommerceSource source = input.source();
        params.put("commerceSource", source);
        UUID commerceLogo = ReleaseCommerce.logoId(params);
        if (commerceLogo != null) commerceLogos.requireForComposition(user, commerceLogo, inheritedLogo(original, commerceLogo));
        validateVideoAudio(user, source.projectId(), params);
        acquireQuoteLimit(user);
        requireQuoteCapacity(user);
        Price generation = new Price(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        BilledQuote billed = bill(generation, breakdown, billingTerms(user, original.type(), true));
        BigDecimal points = billed.total();
        UUID quote = UUID.randomUUID();
        OffsetDateTime expires = db.queryForObject("""
            insert into studio_generation_quote (id, account_id, model_id, model_version, prompt, params, points,
                expires_at, generation_mode, adapt_aspect_ratio, billing_list_points, billing_discount_generation, billing_discount_addons)
            values (?, ?, ?, ?, ?, cast(? as jsonb), ?, clock_timestamp() + interval '5 minutes', ?, ?, ?, ?, ?)
            returning expires_at
            """, (row, index) -> row.getObject(1, OffsetDateTime.class), quote, user, original.model(), original.version(),
            original.prompt(), json.encode(params), points, ECONOMY, original.adaptAspectRatio(),
            billed.listPoints(), billed.terms().generation(), billed.terms().addons());
        String temporaryReason = temporaryReason(storagePreferences(user).autoSave(), wallet.plan(), user, 1);
        Map<String, Object> result = quoteView(quote, expires, ECONOMY, billed, temporaryReason);
        result.put("commerceRecompose", true);
        return result;
    }

    private void validateVideoAudio(UUID owner, UUID project, Map<String, Object> params) {
        if (!(params.get("videoAudio") instanceof Map<?, ?> audio)) return;
        var store = audioAssets.getIfAvailable();
        if (store == null) throw conflict("VIDEO_AUDIO_UNAVAILABLE", "此站点尚未启用视频音频技能");
        if (audio.get("musicAssetId") instanceof String music) store.durationMs(owner, project, id(music), "MUSIC");
        if (audio.get("voiceAssetId") instanceof String voice) {
            int durationMs = store.durationMs(owner, project, id(voice), "VOICE");
            long limitMs = params.get(MEASURED_VOICE_VIDEO_MS) instanceof Number measured ? measured.longValue()
                : params.get("duration") instanceof Number seconds ? seconds.intValue() * 1000L : Long.MAX_VALUE;
            if (durationMs > limitMs) {
                throw conflict("VOICE_TOO_LONG", "口播超过视频时长，请精简稿件或调整语速并重新试听");
            }
        }
    }

    private static UUID inheritedLogo(Task original, UUID logo) {
        return original != null && logo.equals(ReleaseCommerce.logoId(original.params())) ? original.id() : null;
    }

    private ReleaseCanvasProjects.Item requireCommerceItem(UUID user, UUID project, UUID itemId) {
        var item = canvasProjects.owned(user, project).items().stream().filter(candidate -> itemId.equals(candidate.id()))
            .findFirst().orElseThrow(ReleaseJobs::commerceSourceChanged);
        if (!Set.of("IMAGE", "VIDEO").contains(item.type()) || !"TASK".equals(item.sourceType())
                || item.sourceId() == null || (item.mediaIndex() != null && item.mediaIndex() != 0)) {
            throw commerceSourceChanged();
        }
        return item;
    }

    private Task requireCommerceMedia(UUID user, UUID source, String type) {
        return findTask("where t.id = ? and t.account_id = ? and m.type = ? and jsonb_array_length(t.result_urls) > 0 and "
            + VIEWABLE_MEDIA, source, user, type).orElseThrow(ReleaseJobs::commerceSourceChanged);
    }

    private void requireCommerceFile(CommerceSource source, String type) {
        ReleaseMediaStore store = media.getIfAvailable();
        try {
            if (store == null) throw new IOException("Media store unavailable");
            store.openCommerceInput(source.sourceId(), source.mediaIndex(), "VIDEO".equals(type), source.alreadyComposed());
        } catch (IOException unavailable) {
            throw conflict("COMMERCE_ORIGINAL_UNAVAILABLE", "此素材的原始文件不可用，请选择其他素材");
        }
    }

    private static ApiException commerceSourceChanged() {
        return conflict("CANVAS_COMMERCE_SOURCE_CHANGED", "素材已更换、移除或过期，请重新选择");
    }

    private Map<String, Object> quote(UUID user, String requestedType, String requestedMode, String modelId,
                                     String requestedPrompt, Map<String, Object> input, UUID referenceImageId,
                                      AssetReference referenceAsset, RegionEdit edit, VideoEdit videoEdit, boolean optimizePrompt) {
        String type = type(requestedType);
        String prompt = edit == null && videoEdit == null ? text(requestedPrompt, 4000, "请输入 4000 字以内的生成提示词")
            : text(requestedPrompt, 1000, "请输入 1000 字以内的修改要求");
        catalog.lockForRead();
        // The wallet is an existing, stable per-account lock shared by every API instance.
        // Quoting never requires a positive balance; only submission reserves points.
        Wallet wallet = lockWallet(user);
        String selectedMode = requestedMode;
        RegionGeneration origin = null;
        Task videoSource = null;
        if (edit != null) {
            if (!edit.standalone()) canvasProjects.lock(user);
            origin = requireRegionSource(user, edit);
            if (origin.mode() != null) selectedMode = origin.mode();
            else if (selectedMode == null) selectedMode = catalog.generationAccess(user).selectedMode();
        }
        if (videoEdit != null) {
            if (!videoEdit.standalone()) canvasProjects.lock(user);
            videoSource = requireVideoEditSource(user, videoEdit);
            if (!videoEdit.standalone()) {
                selectedMode = videoSource.sourceGenerationMode();
                modelId = videoSource.model().toString();
            }
        }
        ReleaseCatalog.Model model = quoteModel(user, type, selectedMode, modelId, wallet.plan());
        Map<String, Object> params = videoSource != null ? videoEdit.standalone()
            ? standaloneVideoEditParams(model, videoSource) : new LinkedHashMap<>(videoSource.params())
            : edit == null ? quoteParams(model, input) : modelParams(model);
        if (videoSource != null) {
            params.remove("commerce");
            params.remove("commerceSource");
            params.remove(ReleaseCommerce.PRICE_SNAPSHOT);
            params.remove("videoAudio");
            params.remove("audioSkillOperation");
            params.put(DECIMAL_VIDEO_EDIT_PRICING, true);
            if (videoEdit.standalone()) {
                params.put("sourceDurationMs", input.get("sourceDurationMs"));
                params.put("sourceFrameRate", input.get("sourceFrameRate"));
            }
        }
        if (origin != null) {
            if (origin.quality() != null && model.imageSpecs() != null) params.put("quality", origin.quality());
            if (model.supportsRatio(origin.ratio())) params.put("ratio", origin.ratio());
        }
        if (!model.supportsRatio(params.get("ratio"))) throw invalid("请选择有效的画面比例");
        acquireQuoteLimit(user);
        UUID commerceLogo = ReleaseCommerce.logoId(params);
        if (commerceLogo != null) commerceLogos.requireOwned(user, commerceLogo);
        ReleaseCatalog.Model optimizer;
        if (origin != null) {
            requireRegionModel(origin, model);
            optimizer = visionOptimizer(user, "当前没有可用的图片理解模型，请联系管理员");
        } else if (videoEdit != null) {
            requireVideoEditSupport(model);
            optimizer = catalog.promptCandidates(user).stream().findFirst().orElse(null);
            if (videoEdit.standalone() && optimizer == null) {
                throw conflict("OPTIMIZER_UNAVAILABLE", "当前没有可用的提示词优化模型，请联系管理员");
            }
        } else {
            optimizer = generationOptimizer(user, model, referenceImageId, referenceAsset, optimizePrompt);
        }
        Price price = price(model, optimizer, params, videoEdit);
        List<ReleaseCommerce.Charge> commerceBreakdown = commerce.quoteBreakdown(params);
        BilledQuote billed = bill(price, commerceBreakdown, billingTerms(user, model.type(), false));
        requireQuoteCapacity(user);
        UUID quote = UUID.randomUUID();
        OffsetDateTime expires = db.queryForObject("""
            insert into studio_generation_quote (id, account_id, model_id, model_version, prompt, params, points, expires_at, generation_mode,
                reference_image_id, reference_asset_project_id, reference_asset_id, reference_task_media_index,
                optimizer_model_id, optimizer_model_version, image_edit, video_edit, adapt_aspect_ratio,
                billing_list_points, billing_discount_generation, billing_discount_addons)
            values (?, ?, ?, ?, ?, cast(? as jsonb), ?, clock_timestamp() + interval '5 minutes', ?, ?, ?, ?, ?, ?, ?,
                    cast(? as jsonb), cast(? as jsonb), true, ?, ?, ?)
            returning expires_at
            """, (row, index) -> row.getObject(1, OffsetDateTime.class),
            quote, user, model.id(), model.version(), prompt, json.encode(params), billed.total(), model.mode(),
            referenceImageId, referenceAsset == null ? null : referenceAsset.projectId(),
            referenceAsset == null ? null : referenceAsset.id(),
            referenceAsset == null ? null : referenceAsset.taskMediaIndex(),
            optimizer == null ? null : optimizer.id(), optimizer == null ? null : optimizer.version(),
            edit == null ? null : json.encode(edit), videoEdit == null ? null : json.encode(videoEdit),
            billed.listPoints(), billed.terms().generation(), billed.terms().addons());
        String temporaryReason = (edit != null && edit.standalone()) || (videoEdit != null && videoEdit.standalone()) ? null : videoEdit == null
            ? temporaryReason(storagePreferences(user).autoSave(), wallet.plan(), user, 1) : "EDIT_CANDIDATE";
        Map<String, Object> result = quoteView(quote, expires, model.mode(), billed, temporaryReason);
        if (referenceImageId != null || referenceAsset != null) result.put("referenceAnalysis", optimizer != null);
        if (optimizePrompt && referenceImageId == null && referenceAsset == null) result.put("promptOptimization", true);
        if (videoEdit != null) {
            result.put("generatedSeconds", videoEdit.durationSeconds());
            result.put("startMs", videoEdit.startMs());
            result.put("endMs", videoEdit.endMs());
            if (videoEdit.standalone()) result.put("sourceDurationMs", params.get("sourceDurationMs"));
        }
        return result;
    }

    private void requireQuoteCapacity(UUID user) {
        deleteExpiredQuotesForAccount(user, QUOTE_CLEANUP_BATCH);
        Integer unused = db.queryForObject("""
            select count(*) from (
                select q.id from studio_generation_quote q
                where q.account_id = ? and q.expires_at > clock_timestamp()
                    and not exists (select 1 from studio_generation_task t where t.quote_id = q.id)
                limit ?
            ) pending
            """, Integer.class, user, MAX_UNUSED_QUOTES);
        if (unused != null && unused >= MAX_UNUSED_QUOTES) {
            throw new ApiException(429, "QUOTE_LIMIT_REACHED", "尚未使用的报价较多，请使用已有报价或等待五分钟后重试");
        }
    }

    private BillingTerms billingTerms(UUID user, String mediaType, boolean composition) {
        if (!ReleaseBilling.enterprise(db, user)) return new BillingTerms(false, false);
        return new BillingTerms(!composition && (mediaType.equals("VIDEO") || enterpriseDiscountImage),
            enterpriseDiscountAddons);
    }

    private static BilledQuote bill(Price list, List<ReleaseCommerce.Charge> charges, BillingTerms terms) {
        BigDecimal extras = list.referenceAnalysisPoints();
        BigDecimal generation = terms.total(list.generationPoints(), BigDecimal.ZERO);
        BigDecimal referenceTotal = terms.total(list.generationPoints(), extras);
        BigDecimal runningTotal = referenceTotal;
        var billedCharges = new java.util.ArrayList<ReleaseCommerce.Charge>();
        for (var charge : charges) {
            extras = extras.add(charge.points());
            BigDecimal nextTotal = terms.total(list.generationPoints(), extras);
            billedCharges.add(new ReleaseCommerce.Charge(charge.code(), charge.label(), nextTotal.subtract(runningTotal)));
            runningTotal = nextTotal;
        }
        var billedPrice = new Price(referenceTotal, generation, referenceTotal.subtract(generation));
        return new BilledQuote(billedPrice, billedCharges, runningTotal.subtract(referenceTotal), runningTotal,
            list.generationPoints().add(extras), terms);
    }

    private static Map<String, Object> quoteView(UUID quote, OffsetDateTime expires, String mode, BilledQuote billed,
            String temporaryReason) {
        Map<String, Object> result = new LinkedHashMap<>(Map.of("id", quote, "quoteId", quote, "points", billed.total(),
            "generationPoints", billed.price().generationPoints(), "referenceAnalysisPoints", billed.price().referenceAnalysisPoints(),
            "expiresAt", expires, "mode", mode));
        if (!billed.charges().isEmpty()) {
            result.put("commercePoints", billed.commercePoints());
            result.put("commerceBreakdown", billed.charges());
        }
        if (billed.terms().generation() || billed.terms().addons()) {
            result.put("listPoints", billed.listPoints());
            result.put("enterpriseRate", ENTERPRISE_RATE);
        }
        result.put("storageState", temporaryReason == null ? "SAVED" : "TEMPORARY");
        if (temporaryReason != null) result.put("storageReason", temporaryReason);
        return result;
    }

    @Transactional(timeout = 5)
    public Price estimatePrice(UUID user, String requestedType, String requestedMode, String modelId, UUID referenceImageId,
                               AssetReference referenceAsset, String quality, Integer duration, boolean optimizePrompt) {
        catalog.lockForRead();
        String plan = catalog.plan(user);
        if (plan == null) throw missing();
        ReleaseCatalog.Model model = quoteModel(user, type(requestedType), requestedMode, modelId, plan);
        Map<String, Object> params = modelParams(model);
        if ("VIDEO".equals(model.type()) && (model.videoSpecs() != null || quality != null || duration != null)) {
            if (!model.supportsVideoSpec(quality, duration)) {
                throw MediaProviderRules.videoSpecNotSupported("模型未开放所选视频规格", model.videoCombinations());
            }
            params.put("quality", quality);
            params.put("duration", duration);
        } else if (model.imageSpecs() != null) {
            if (model.imagePoints(quality) == null) throw invalid("当前图片清晰度未开放");
            params.put("quality", quality);
        }
        Price list = price(model, generationOptimizer(user, model, referenceImageId, referenceAsset, optimizePrompt), params, null);
        return optimizePrompt ? bill(list, List.of(), billingTerms(user, model.type(), false)).price() : list;
    }

    private ReleaseCatalog.Model quoteModel(UUID user, String type, String requestedMode, String modelId, String plan) {
        ReleaseCatalog.Model model = catalog.get(id(modelId));
        // A model revision belongs to exactly one mode. Older requests may omit the explicit mode.
        String selectedMode = requestedMode == null ? model.mode() : mode(requestedMode);
        ReleaseCatalog.requireMode(plan, selectedMode);
        if (!model.type().equals(type) || !model.mode().equals(selectedMode) || !catalog.available(model, user, plan)
                || model.imageLocalEdit()) {
            throw new ApiException(403, "MODEL_UNAVAILABLE", "当前账户无法使用该模型");
        }
        return model;
    }

    RegionGeneration requireRegionSource(UUID user, RegionEdit edit) {
        if (edit.standalone()) {
            return regionSource(user, null, new ReleaseCanvasProjects.ImageSource("TASK", edit.sourceId(), edit.mediaIndex()));
        }
        if (edit.projectId() == null || edit.itemId() == null) throw invalid("局部修改来源无效");
        return regionSource(user, edit.projectId(), canvasProjects.requireRegionItem(user, edit));
    }

    RegionGeneration regionSource(UUID user, UUID project, ReleaseCanvasProjects.ImageSource source) {
        if ("REFERENCE".equals(source.sourceType())) {
            requireReferenceStore().requireOwned(user, source.sourceId(), false);
            return new RegionGeneration(null, null, null, null);
        }
        if ("UPLOAD".equals(source.sourceType())) {
            requireCanvasAssets().requireOwned(user, project, source.sourceId());
            return new RegionGeneration(null, null, null, null);
        }
        // Legacy results may have been produced by a retired specialty model. Follow their
        // source chain to its ordinary model, even if an older link's media has since expired.
        return db.query("""
            with recursive origin(task_id, mode, model_id, specialty, edit, quality, ratio) as (
                select t.id, coalesce(q.params #>> '{commerceSource,generationMode}', q.generation_mode),
                    q.model_id, m.image_local_edit, q.image_edit,
                    q.params ->> 'quality', q.params ->> 'ratio'
            """ + VIEWABLE_IMAGE + """
                union all
                select t.id, coalesce(q.params #>> '{commerceSource,generationMode}', q.generation_mode),
                    q.model_id, m.image_local_edit, q.image_edit,
                    q.params ->> 'quality', q.params ->> 'ratio'
                from origin child
                join studio_generation_task t on t.id = (child.edit ->> 'sourceId')::uuid and t.account_id = ?
                join studio_generation_quote q on q.id = t.quote_id
                join studio_model_revision m on m.id = q.model_id and m.type = 'IMAGE'
                where child.specialty and child.edit ->> 'sourceType' = 'TASK'
            ) cycle task_id set is_cycle using route
            select mode, case when not specialty then model_id end, case when not specialty then quality end,
                case when not specialty then ratio end from origin
            where not is_cycle order by cardinality(route) desc limit 1
            """, (row, index) -> new RegionGeneration(row.getString(1), row.getObject(2, UUID.class), row.getString(3), row.getString(4)),
            source.sourceId(), user, source.mediaIndex(), user)
            .stream().findFirst().orElseThrow(() ->
                new ApiException(404, "CANVAS_IMAGE_NOT_FOUND", "图片已失效或无法使用"));
    }

    private void requireRegionModel(RegionGeneration origin, ReleaseCatalog.Model model) {
        if (origin.mode() != null && !origin.mode().equals(model.mode())) {
            throw conflict("CANVAS_EDIT_MODE_CHANGED", "请按原图生成模式重新获取局部修改报价");
        }
        if (origin.modelId() != null && !origin.modelId().equals(model.id())) {
            throw conflict("CANVAS_EDIT_MODEL_CHANGED", "请使用生成原图时的生图模型");
        }
        requireReferenceSupport(model);
    }

    boolean lockViewableImage(UUID user, UUID task, int index) {
        return lockViewableImageOutput(user, task, index).isPresent();
    }

    private Optional<GeneratedImage> lockViewableImageOutput(UUID user, UUID task, int index) {
        return db.query("select q.params ->> 'quality', q.adapt_aspect_ratio " + VIEWABLE_IMAGE + " for update of t",
            (row, i) -> new GeneratedImage(row.getString(1), row.getBoolean(2)), task, user, index).stream().findFirst();
    }

    private Task requireVideoEditSource(UUID user, VideoEdit edit) {
        if (edit == null || edit.sourceId() == null || (edit.projectId() == null) != (edit.itemId() == null)) {
            throw invalid("视频修改来源无效");
        }
        if (!edit.standalone()) canvasProjects.requireVideoItem(user, edit);
        Task original = requireViewableVideo(user, edit.sourceId(), true);
        Object sourceDuration = original.params().get("sourceDurationMs");
        if (sourceDuration instanceof Number duration && edit.endMs() > duration.intValue() + 50L) {
            throw invalid("修改区间超出原视频时长");
        }
        sourceDuration = original.params().get("duration");
        if (!edit.standalone() && !original.params().containsKey("sourceDurationMs")
                && sourceDuration instanceof Number duration && edit.endMs() > duration.intValue() * 1000L + 1000) {
            throw invalid("修改区间超出原视频时长");
        }
        return original;
    }

    Task requireViewableVideo(UUID user, UUID id, boolean lock) {
        return findTask("""
            where t.account_id = ? and t.id = ? and m.type = 'VIDEO' and jsonb_array_length(t.result_urls) > 0 and
            """ + VIEWABLE_MEDIA + (lock ? " for update of t" : ""), user, id).orElseThrow(() ->
                new ApiException(404, "CANVAS_VIDEO_MEDIA_UNAVAILABLE", "视频已失效或无法使用"));
    }

    private void requireVideoEditSupport(ReleaseCatalog.Model model) {
        if (!"VIDEO".equals(model.type()) || !catalog.referenceImageSupported(model)) {
            throw conflict("VIDEO_EDIT_UNAVAILABLE", "所选模型暂不支持片段重做");
        }
    }

    static Map<String, Object> standaloneVideoEditParams(ReleaseCatalog.Model model, Task source) {
        var params = modelParams(model);
        Object quality = source.params().get("quality");
        if (model.supportsVideoSpec(quality, params.get("duration"))) params.put("quality", quality);
        if (model.supportsRatio(source.params().get("ratio"))) params.put("ratio", source.params().get("ratio"));
        return params;
    }

    TaskInput regionInputSnapshot(UUID user, UUID project, String sourceType, UUID sourceId) {
        if ("UPLOAD".equals(sourceType)) {
            return assetSnapshot(user, new AssetReference(project, sourceId));
        }
        return requireReferenceStore().snapshot(user, sourceId, false);
    }

    private TaskInput assetSnapshot(UUID user, AssetReference asset) {
        var image = requireCanvasAssets().read(user, asset.projectId(), asset.id());
        if (!image.contentType().startsWith("image/")) throw invalid("请选择图片作为参考素材");
        return new TaskInput(image.contentType(), image.content());
    }

    private TaskInput referenceSnapshot(UUID user, AssetReference asset, boolean video) {
        LibraryReference library = libraryReference(user, asset);
        if (library != null) {
            if ("TASK".equals(library.sourceType())) {
                return referenceSnapshot(user, new AssetReference(null, library.sourceId(), library.mediaIndex()), video);
            }
            if ("REFERENCE".equals(library.sourceType())) {
                return requireReferenceStore().snapshot(user, library.sourceId(), video);
            }
            if (!"UPLOAD".equals(library.sourceType())) throw invalid("请选择图片作为参考素材");
            var stored = requireCanvasAssets().read(user, library.sourceId());
            if (!List.of("image/jpeg", "image/png").contains(stored.contentType())) {
                throw invalid("请选择 JPG 或 PNG 图片作为参考素材");
            }
            TaskInput snapshot = new TaskInput(stored.contentType(), stored.content());
            if (video) ReferenceImageStore.requireVideoFirstFrame(snapshot);
            return snapshot;
        }
        if (asset.taskMediaIndex() == null) {
            TaskInput snapshot = assetSnapshot(user, asset);
            if (video) ReferenceImageStore.requireVideoFirstFrame(snapshot);
            return snapshot;
        }
        int index = asset.taskMediaIndex();
        var store = media.getIfAvailable();
        if (store == null || (!asset.standaloneTask() && !canvasProjects.hasTaskImage(user, asset.projectId(), asset.id(), index))) {
            throw missing();
        }
        GeneratedImage output = lockViewableImageOutput(user, asset.id(), index).orElseThrow(ReleaseInput::missing);
        try {
            Path stored = store.openStoredImage(asset.id(), index);
            return video ? generatedVideoFirstFrame(stored, output) : generatedImageReference(stored, output);
        } catch (IOException failure) {
            throw invalid("原图已不可用，或不符合 JPG／PNG 首帧规格");
        }
    }

    private LibraryReference libraryReference(UUID user, AssetReference asset) {
        if (asset.projectId() == null || asset.taskMediaIndex() != null) return null;
        return db.query("""
            select i.source_type, i.source_id, i.media_index
            from studio_asset_project_item i
            join studio_asset_project p on p.id = i.project_id and p.account_id = i.account_id
            where i.account_id = ? and i.project_id = ? and i.id = ? and i.type = 'IMAGE'
            """, (row, ignored) -> new LibraryReference(row.getString(1), row.getObject(2, UUID.class), row.getInt(3)),
            user, asset.projectId(), asset.id()).stream().findFirst().orElse(null);
    }

    private record LibraryReference(String sourceType, UUID sourceId, int mediaIndex) {}

    private static TaskInput generatedImageReference(Path stored, GeneratedImage output) throws IOException {
        if (!"4K".equals(output.quality()) && Files.size(stored) <= ReleaseImageUpload.MAX_BYTES) {
            try {
                return storedImageSnapshot(stored);
            } catch (ApiException dimensions) {
                if (!"REFERENCE_IMAGE_DIMENSIONS".equals(dimensions.code())) throw dimensions;
            }
        }
        return new TaskInput("image/png", RegionImageTools.videoFirstFrameFromStoredImage(stored));
    }

    private static TaskInput generatedVideoFirstFrame(Path stored, GeneratedImage output) throws IOException {
        if (!"4K".equals(output.quality())) {
            try {
                TaskInput snapshot = storedImageSnapshot(stored);
                ReferenceImageStore.requireVideoFirstFrame(snapshot);
                return snapshot;
            } catch (IOException | ApiException needsNormalization) {
                if (!output.adaptAspectRatio()) throw needsNormalization;
            }
        }
        TaskInput normalized = new TaskInput("image/png", RegionImageTools.videoFirstFrameFromStoredImage(stored));
        ReferenceImageStore.requireVideoFirstFrame(normalized);
        return normalized;
    }

    private static TaskInput storedImageSnapshot(Path stored) throws IOException {
        try (var stream = Files.newInputStream(stored, LinkOption.NOFOLLOW_LINKS)) {
            var image = ReleaseImageUpload.read(stream);
            return new TaskInput(image.contentType().toString(), image.bytes());
        }
    }

    private ReleaseCatalog.Model generationOptimizer(UUID user, ReleaseCatalog.Model model, UUID referenceImageId,
                                                     AssetReference referenceAsset, boolean optimizePrompt) {
        if (referenceImageId == null && referenceAsset == null) {
            return optimizePrompt ? catalog.promptCandidates(user).stream().findFirst()
                .orElseThrow(() -> conflict("OPTIMIZER_UNAVAILABLE", "当前没有可用的提示词优化模型，请联系管理员")) : null;
        }
        if (referenceAsset != null) {
            boolean video = "VIDEO".equals(model.type());
            requireReferenceSupport(model);
            if (!video && referenceAsset.taskMediaIndex() != null) throw invalid("生成作品引用用于视频首帧");
            referenceSnapshot(user, referenceAsset, video);
        } else {
            ReferenceImageStore store = requireReferenceStore();
            requireReferenceSupport(model);
            store.requireOwned(user, referenceImageId, "VIDEO".equals(model.type()));
        }
        // A video first frame is sent to the video model itself. Visual prompt preparation is
        // optional, and an unavailable analyzer must not prevent a valid first-frame quote.
        if ("VIDEO".equals(model.type())) {
            return optimizePrompt ? catalog.visionPromptCandidates(user).stream().findFirst().orElse(null) : null;
        }
        return visionOptimizer(user, "当前没有可用的商品图分析模型，请联系管理员");
    }

    private ReleaseCatalog.Model visionOptimizer(UUID user, String unavailable) {
        return catalog.visionPromptCandidates(user).stream().findFirst()
            .orElseThrow(() -> conflict("VISION_MODEL_UNAVAILABLE", unavailable));
    }

    private static Price price(ReleaseCatalog.Model model, ReleaseCatalog.Model optimizer,
                               Map<String, Object> params, VideoEdit edit) {
        BigDecimal analysis = optimizer == null ? BigDecimal.ZERO : optimizer.cost();
        BigDecimal points = model.pointsFor(params);
        if (points == null) throw invalid(model.videoSpecs() == null ? "当前图片清晰度未开放" : "当前清晰度和时长组合未开放");
        if (edit != null) {
            int sourceSeconds = ((Number) params.get("duration")).intValue();
            // Outstanding video-edit quotes from before decimal pricing still settle at the original whole-unit price.
            boolean decimalPricing = Boolean.TRUE.equals(params.get(DECIMAL_VIDEO_EDIT_PRICING));
            points = points.multiply(BigDecimal.valueOf(edit.durationSeconds()))
                .divide(BigDecimal.valueOf(sourceSeconds), decimalPricing ? 2 : 0, RoundingMode.CEILING)
                .max(decimalPricing ? ReleaseAmount.MIN_PAID : BigDecimal.ONE);
        }
        return new Price(points.add(analysis), points, analysis);
    }

    private StoragePreferences storagePreferences(UUID user) {
        return db.query("select auto_save, auto_cleanup from studio_user_settings where account_id = ?",
                (row, index) -> new StoragePreferences(row.getBoolean(1), row.getBoolean(2)), user)
            .stream().findFirst().orElse(new StoragePreferences(true, true));
    }

    private long savedMediaCount(UUID user) {
        return db.queryForObject("""
            select coalesce(sum(jsonb_array_length(t.result_urls)), 0) from studio_generation_task t
            where t.account_id = ? and
            """ + SAVED_MEDIA, Long.class, user);
    }

    private String temporaryReason(boolean autoSave, String plan, UUID user, int resultCount) {
        if (!autoSave) return "AUTO_SAVE_DISABLED";
        return savedMediaCount(user) + resultCount > StorageTier.forPlan(plan).limit() ? "CAPACITY_FULL" : null;
    }

    WorkStorage workStorage(UUID user) {
        return db.query("""
            select w.plan, (select coalesce(sum(jsonb_array_length(t.result_urls)), 0) from studio_generation_task t
            where t.account_id = w.account_id and
            """ + SAVED_MEDIA + ") as used from studio_wallet w where w.account_id = ?", (row, index) -> {
                StorageTier tier = StorageTier.forPlan(row.getString("plan"));
                return new WorkStorage(tier.limit(), row.getLong("used"), tier.days());
            }, user).stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    private ReferenceImageStore requireReferenceStore() {
        ReferenceImageStore store = referenceImages.getIfAvailable();
        if (store == null) throw conflict("REFERENCE_WORKFLOW_UNAVAILABLE", "当前站点暂未启用商品图生成");
        return store;
    }

    private ReleaseCanvasAssets requireCanvasAssets() {
        ReleaseCanvasAssets store = canvasAssets.getIfAvailable();
        if (store == null) throw conflict("REFERENCE_WORKFLOW_UNAVAILABLE", "当前站点暂未启用项目素材生成");
        return store;
    }

    private void requireReferenceSupport(ReleaseCatalog.Model model) {
        if (!catalog.referenceImageSupported(model)) {
            throw conflict("REFERENCE_MODEL_UNSUPPORTED", "当前生成模型不支持商品图，请选择支持商品图的模型");
        }
    }

    private Wallet lockWallet(UUID user) {
        ReleaseBilling.expire(db, user);
        return db.query("""
                select studio_billing_plan(w.account_id, w.plan), w.credits - w.held
                from studio_wallet w join studio_account a on a.id = w.account_id
                where w.account_id = ? and a.enabled for update of w
                """, (row, index) -> new Wallet(row.getString(1), row.getBigDecimal(2)), user)
            .stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    String lockStoragePlan(UUID user) {
        return lockWallet(user).plan();
    }

    void promoteRegionCandidate(UUID user, String plan, Task task) {
        if (!"TEMPORARY".equals(task.storageState()) || !Boolean.TRUE.equals(task.autoSaveMedia())
                || temporaryReason(true, plan, user, 1) != null) return;
        Integer retention = Boolean.TRUE.equals(task.autoCleanupMedia()) ? task.retentionDays() : null;
        int promoted = db.update("""
            update studio_generation_task set storage_state = 'SAVED',
                media_expires_at = completed_at + (cast(? as integer) * interval '24 hours')
            where id = ? and account_id = ? and status = 'SUCCEEDED' and storage_state = 'TEMPORARY'
              and media_deleted_at is null and media_expires_at > clock_timestamp()
            """, retention, task.id(), user);
        if (promoted != 1) throw conflict("CANVAS_EDIT_MEDIA_UNAVAILABLE", "候选作品已失效，请重新生成后再应用");
    }

    private void acquireQuoteLimit(UUID user) {
        byte[] bucket;
        try {
            bucket = MessageDigest.getInstance("SHA-256")
                .digest(("generation-quote:v1:user:" + user).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable");
        }
        boolean allowed = !db.query("""
            insert into studio_auth_rate_limit as bucket (bucket_hash, attempts, expires_at)
            values (?, 1, clock_timestamp() + interval '60 seconds')
            on conflict (bucket_hash) do update set
                attempts = case when bucket.expires_at <= clock_timestamp() then 1 else bucket.attempts + 1 end,
                expires_at = case when bucket.expires_at <= clock_timestamp() then excluded.expires_at else bucket.expires_at end
            where bucket.expires_at <= clock_timestamp() or bucket.attempts < ? returning attempts
            """, (row, index) -> row.getInt(1), bucket, QUOTES_PER_MINUTE).isEmpty();
        if (!allowed) throw new ApiException(429, "QUOTE_RATE_LIMITED", "报价请求较多，请一分钟后重试");
    }

    private int deleteExpiredQuotesForAccount(UUID user, int limit) {
        // Caller already owns this account's wallet lock. The task FK retains historical quotes.
        return db.update("""
            delete from studio_generation_quote q where q.id in (
                select expired.id from studio_generation_quote expired
                where expired.account_id = ? and expired.expires_at <= clock_timestamp()
                    and not exists (select 1 from studio_generation_task t where t.quote_id = expired.id)
                order by expired.expires_at, expired.id limit ?
            )
            """, user, limit);
    }

    @Transactional(timeout = 5)
    public int deleteExpiredQuotes() {
        // Lock accounts before deleting quotes, matching quote/submit lock ordering. Busy accounts
        // are skipped, and concurrent cleaners take disjoint wallets without extra quote UPDATE grants.
        List<UUID> accounts = db.query("""
            select w.account_id from studio_wallet w
            where exists (
                select 1 from studio_generation_quote q
                where q.account_id = w.account_id and q.expires_at <= clock_timestamp()
                    and not exists (select 1 from studio_generation_task t where t.quote_id = q.id)
            )
            order by w.account_id limit 20 for update of w skip locked
            """, (row, index) -> row.getObject(1, UUID.class));
        int removed = 0;
        for (UUID account : accounts) {
            // A fresh READ COMMITTED statement after acquiring wallet locks observes any task
            // committed immediately before those locks were taken, rather than a stale CTE snapshot.
            removed += deleteExpiredQuotesForAccount(account, QUOTE_CLEANUP_BATCH - removed);
            if (removed == QUOTE_CLEANUP_BATCH) break;
        }
        return removed;
    }

    private Map<String, Object> quoteParams(ReleaseCatalog.Model model, Map<String, Object> input) {
        Map<String, Object> expected = modelParams(model);
        Object enhancements = null;
        if (input != null && input.containsKey("commerce")) {
            if (input.get("commerce") == null) {
                throw invalid("请选择有效的电商增强选项");
            }
            input = new LinkedHashMap<>(input);
            enhancements = input.remove("commerce");
        }
        if (input != null) {
            Object ratio = input.get("ratio");
            if (!model.supportsRatio(ratio)) throw invalid("请选择有效的画面比例");
            expected.put("ratio", ratio);
        }
        if ("VIDEO".equals(model.type()) && input != null) {
            Object quality = input.get("quality");
            Object duration = input.get("duration");
            if (!model.supportsVideoSpec(quality, duration)) {
                throw MediaProviderRules.videoSpecNotSupported("模型未开放所选视频规格", model.videoCombinations());
            }
            expected.put("quality", quality);
            expected.put("duration", duration);
        } else if (model.imageSpecs() != null && input != null) {
            Object quality = input.get("quality");
            if (model.imagePoints(quality) == null) throw invalid("当前图片清晰度未开放");
            expected.put("quality", quality);
        }
        if (!expected.equals(input)) throw invalid("生成规格与已发布模型不匹配");
        if (enhancements != null) expected.put("commerce", ReleaseCommerce.normalize(enhancements, model.type()));
        return expected;
    }

    private static Map<String, Object> modelParams(ReleaseCatalog.Model model) {
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("ratio", model.ratio());
        expected.put("quality", model.quality());
        expected.put("quantity", 1);
        if (model.duration() != null) expected.put("duration", model.duration());
        return expected;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> submit(UUID user, String quoteId, String requestKey, boolean createCanvasProject,
                                      UUID canvasProjectId, UUID sessionId) {
        return submit(user, quoteId, requestKey, createCanvasProject, canvasProjectId, null, sessionId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> submit(UUID user, String quoteId, String requestKey, boolean createCanvasProject,
                                      UUID canvasProjectId, UUID canvasTargetItemId, UUID sessionId) {
        UUID quote = id(quoteId);
        String key = text(requestKey, 128, "提交标识无效");
        if (createCanvasProject && canvasProjectId != null) throw invalid("请选择创建新项目或使用现有项目");
        if (canvasTargetItemId != null && (createCanvasProject || canvasProjectId == null)) {
            throw invalid("目标节点仅适用于现有项目画布");
        }
        catalog.lockForRead();
        Wallet wallet = lockWallet(user);
        Optional<Task> prior = findTask("where t.account_id = ? and t.idempotency_key = ?", user, key);
        if (prior.isPresent()) {
            if (!quote.equals(prior.get().quote())
                    || !prior.get().matchesCanvasDestination(createCanvasProject, canvasProjectId, canvasTargetItemId)
                    || !prior.get().matchesSession(sessionId)) {
                throw conflict("IDEMPOTENCY_CONFLICT", "此提交标识已使用");
            }
            return prior.get().userView();
        }
        Quote quoted = db.query("""
                select model_id, model_version, points, expires_at > clock_timestamp(), generation_mode,
                    reference_image_id, reference_asset_project_id, reference_asset_id, reference_task_media_index,
                    optimizer_model_id, optimizer_model_version, image_edit, video_edit, params, adapt_aspect_ratio,
                    billing_list_points,billing_discount_generation,billing_discount_addons
                from studio_generation_quote where id = ? and account_id = ?
                """, (row, index) -> new Quote(row.getObject(1, UUID.class), row.getInt(2), row.getBigDecimal(3), row.getBoolean(4),
                    row.getString(5), row.getObject("reference_image_id", UUID.class), assetReference(row),
                    row.getObject("optimizer_model_id", UUID.class), row.getObject("optimizer_model_version", Integer.class),
                    regionEdit(row.getString("image_edit")), videoEdit(row.getString("video_edit")),
                    json.decode(row.getString("params"), PARAMS), row.getBoolean("adapt_aspect_ratio"),
                    row.getBigDecimal("billing_list_points"), new BillingTerms(row.getBoolean("billing_discount_generation"),
                    row.getBoolean("billing_discount_addons"))),
                quote, user).stream().findFirst().orElseThrow(ReleaseInput::missing);
        if (findTask("where t.quote_id = ?", quote).isPresent()) {
            throw conflict("QUOTE_ALREADY_USED", "此报价已生成任务");
        }
        if (!quoted.fresh()) throw conflict("QUOTE_EXPIRED", "报价已过期，请重新确认");
        ReleaseCatalog.requireMode(wallet.plan(), quoted.mode());
        ReleaseCatalog.Model model = catalog.get(quoted.model());
        RegionEdit edit = quoted.regionEdit();
        VideoEdit videoEdit = quoted.videoEdit();
        CommerceSource commerceSource = readCommerceSource(quoted.params());
        if (commerceSource == null) {
            if (model.version() != quoted.version() || !model.mode().equals(quoted.mode()) || !catalog.available(model, user, wallet.plan())
                    || model.imageLocalEdit() || (edit != null && !edit.autoReplace())) {
                throw conflict("MODEL_UNAVAILABLE", "模型状态或账户权限已变化，请重新报价");
            }
            if (!model.supportsTaskRatio(quoted.params(), quoted.adaptAspectRatio()) || model.pointsFor(quoted.params()) == null) {
                throw conflict("MODEL_UNAVAILABLE", "输出规格已变化，请重新报价");
            }
        }
        ReferenceImageStore store = quoted.referenceImageId() == null ? null : requireReferenceStore();
        AssetReference referenceAsset = quoted.referenceAsset();
        boolean libraryReference = referenceAsset != null && libraryReference(user, referenceAsset) != null;
        if (referenceAsset != null && (libraryReference ? canvasProjectId != null || createCanvasProject
                : !Objects.equals(referenceAsset.projectId(), canvasProjectId)
                    || referenceAsset.standaloneTask() && createCanvasProject)) {
            throw invalid("请选择与参考图匹配的工作台");
        }
        UUID targetProject = commerceSource != null ? commerceSource.projectId()
            : videoEdit != null ? videoEdit.projectId() : edit == null ? canvasProjectId : edit.projectId();
        UUID session;
        if ((edit != null && edit.standalone()) || (videoEdit != null && videoEdit.standalone())) {
            UUID sourceId = edit != null ? edit.sourceId() : videoEdit.sourceId();
            Task original = requireTask("where t.id = ? and t.account_id = ?", sourceId, user);
            session = original.sessionRoot();
            if (sessionId != null && !sessionId.equals(session)) throw invalid("请延续原作品所在的创作会话");
        } else {
            session = submissionSession(user, sessionId, referenceAsset);
        }
        if (session != null && (targetProject != null || createCanvasProject)) {
            throw invalid("创作会话用于图片或视频工作台");
        }
        if (store != null || referenceAsset != null) requireReferenceSupport(model);
        ReleaseCatalog.Model optimizer = null;
        if (edit != null || ((store != null || referenceAsset != null)
                && (!"VIDEO".equals(model.type()) || quoted.optimizerId() != null))) {
            optimizer = catalog.visionPromptCandidates(user).stream()
                .filter(candidate -> candidate.id().equals(quoted.optimizerId()) && candidate.version() == quoted.optimizerVersion())
                .findFirst().orElseThrow(() -> conflict("VISION_MODEL_UNAVAILABLE", "图片理解配置已变化，请重新报价"));
        } else if (quoted.optimizerId() != null) {
            optimizer = catalog.promptCandidates(user).stream()
                .filter(candidate -> candidate.id().equals(quoted.optimizerId()) && candidate.version() == quoted.optimizerVersion())
                .findFirst().orElseThrow(() -> conflict("OPTIMIZER_UNAVAILABLE", "提示词优化配置已变化，请重新报价"));
        }
        BigDecimal commercePoints = commerce.quotedPoints(quoted.params());
        Price listPrice = commerceSource == null ? price(model, optimizer, quoted.params(), videoEdit)
            : new Price(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        BigDecimal extras = listPrice.referenceAnalysisPoints().add(commercePoints);
        BillingTerms currentBilling = billingTerms(user, model.type(), commerceSource != null);
        if (!currentBilling.equals(quoted.billing()) || currentBilling.total(listPrice.generationPoints(), extras).compareTo(quoted.points()) != 0
            || (quoted.listPoints() != null && listPrice.generationPoints().add(extras).compareTo(quoted.listPoints()) != 0)) {
            throw conflict("MODEL_UNAVAILABLE", "生成价格或会员权益已变化，请重新报价");
        }
        if (wallet.available().compareTo(quoted.points()) < 0) throw conflict("INSUFFICIENT_POINTS", "可用余额不足");
        enforceActiveTaskLimit(user, wallet.plan());
        if (edit != null) {
            if (createCanvasProject || canvasProjectId != null) throw invalid("局部修改的项目已由报价确定");
            if (!edit.standalone()) canvasProjects.lock(user);
            if (edit.standalone() && !lockViewableImage(user, edit.sourceId(), edit.mediaIndex())) {
                throw new ApiException(404, "IMAGE_EDIT_SOURCE_UNAVAILABLE", "原图已失效或无法使用");
            }
            requireRegionModel(requireRegionSource(user, edit), model);
            if (!edit.standalone() && Boolean.TRUE.equals(db.queryForObject("""
                select exists (
                    select 1 from studio_generation_task t join studio_generation_quote q on q.id = t.quote_id
                    where t.account_id = ? and t.canvas_project_id = ? and t.status in ('QUEUED', 'RUNNING')
                      and q.image_edit ->> 'itemId' = ?)
                """, Boolean.class, user, edit.projectId(), edit.itemId().toString()))) {
                throw conflict("CANVAS_EDIT_ACTIVE", "这张卡片已有修改任务，请等待完成后再试");
            }
        }
        if (videoEdit != null) {
            if (createCanvasProject || canvasProjectId != null) throw invalid("片段重做的项目已由报价确定");
            if (!videoEdit.standalone()) canvasProjects.lock(user);
            requireVideoEditSupport(model);
            Task source = requireVideoEditSource(user, videoEdit);
            if (!videoEdit.standalone() && (!model.id().equals(source.model()) || !model.mode().equals(source.sourceGenerationMode()))) {
                throw conflict("CANVAS_VIDEO_SOURCE_CHANGED", "原视频的生成模型已变化，请重新报价");
            }
            if (!videoEdit.standalone() && Boolean.TRUE.equals(db.queryForObject("""
                select exists (
                    select 1 from studio_generation_task t join studio_generation_quote q on q.id = t.quote_id
                    where t.account_id = ? and t.canvas_project_id = ? and t.status in ('QUEUED', 'RUNNING')
                      and q.video_edit ->> 'itemId' = ?)
                """, Boolean.class, user, videoEdit.projectId(), videoEdit.itemId().toString()))) {
                throw conflict("CANVAS_VIDEO_EDIT_ACTIVE", "此视频正在重做片段，请等待当前任务结束");
            }
        }
        Task compositionOriginal = null;
        if (commerceSource != null) {
            if (createCanvasProject || canvasProjectId != null || canvasTargetItemId != null) throw invalid("电商增强的项目已由报价确定");
            compositionOriginal = validateCommerceSubmission(user, commerceSource, model);
            validateVideoAudio(user, commerceSource.projectId(), quoted.params());
        } else if (createCanvasProject || canvasProjectId != null) {
            if (createCanvasProject && !"IMAGE".equals(model.type())) throw invalid("请在现有项目中生成视频");
            canvasProjects.reserveGeneration(user, createCanvasProject, canvasProjectId, canvasTargetItemId, model.type());
            if (canvasTargetItemId != null && Boolean.TRUE.equals(db.queryForObject("""
                select exists (
                    select 1 from studio_generation_task
                    where account_id = ? and canvas_project_id = ? and canvas_target_item_id = ?
                      and status in ('QUEUED', 'RUNNING'))
                """, Boolean.class, user, canvasProjectId, canvasTargetItemId))) {
                throw conflict("CANVAS_NODE_ACTIVE", "该节点正在生成中，请等待当前任务完成");
            }
        }
        TaskInput snapshot = null;
        if (store != null) {
            snapshot = store.snapshot(user, quoted.referenceImageId(), "VIDEO".equals(model.type()));
        } else if (referenceAsset != null) {
            snapshot = referenceSnapshot(user, referenceAsset, "VIDEO".equals(model.type()));
        } else if (edit != null && edit.usesSnapshot()) {
            snapshot = regionInputSnapshot(user, edit.projectId(), edit.sourceType(), edit.sourceId());
        }
        UUID task = UUID.randomUUID();
        StoragePreferences storage = storagePreferences(user);
        db.update("""
            insert into studio_generation_task (id, account_id, quote_id, idempotency_key, generation_plan,
                storage_auto_save, storage_auto_cleanup, storage_retention_days, create_canvas_project,
                canvas_project_id, canvas_target_item_id, session_id)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, task, user, quote, key, wallet.plan(), storage.autoSave(), storage.autoCleanup(), StorageTier.forPlan(wallet.plan()).days(),
            createCanvasProject, targetProject, canvasTargetItemId, session);
        if (snapshot != null) {
            db.update("insert into studio_task_reference_image (task_id, content_type, bytes) values (?, ?, ?)",
                task, snapshot.contentType(), snapshot.bytes());
        }
        UUID commerceLogo = ReleaseCommerce.logoId(quoted.params());
        if (commerceLogo != null) commerceLogos.attachForComposition(task, user, commerceLogo, inheritedLogo(compositionOriginal, commerceLogo));
        db.update("update studio_wallet set held = held + ? where account_id = ?", quoted.points(), user);
        db.update("insert into studio_wallet_ledger (account_id, task_id, operation, amount) values (?, ?, 'HOLD', ?)",
            user, task, quoted.points());
        ReleaseNotificationEvents.taskSubmitted(db, user, task, quoted.mode(), model.type());
        return requireTask("where t.id = ?", task).userView();
    }

    private UUID submissionSession(UUID user, UUID requested, AssetReference reference) {
        if (reference != null && reference.standaloneTask()) {
            UUID sourceSession = db.query("""
                select coalesce(session_id, id) from studio_generation_task where id = ? and account_id = ?
                """, (row, index) -> row.getObject(1, UUID.class), reference.id(), user)
                .stream().findFirst().orElseThrow(ReleaseInput::missing);
            if (requested != null && !sourceSession.equals(requested)) throw invalid("请延续参考图所在的创作会话");
            return sourceSession;
        }
        if (requested != null) requireSession(user, requested);
        return requested;
    }

    private Task validateCommerceSubmission(UUID user, CommerceSource source, ReleaseCatalog.Model model) {
        canvasProjects.lock(user);
        var item = requireCommerceItem(user, source.projectId(), source.itemId());
        if (!source.sourceId().equals(item.sourceId()) || !model.type().equals(item.type())) throw commerceSourceChanged();
        Task original = requireCommerceMedia(user, source.sourceId(), item.type());
        if (!original.model().equals(model.id()) || source.alreadyComposed() != original.params().containsKey("commerce")) {
            throw commerceSourceChanged();
        }
        requireCommerceFile(source, item.type());
        if (Boolean.TRUE.equals(db.queryForObject("""
            select exists (
                select 1 from studio_generation_task t join studio_generation_quote q on q.id = t.quote_id
                where t.account_id = ? and t.canvas_project_id = ? and t.status in ('QUEUED', 'RUNNING')
                  and q.params #>> '{commerceSource,itemId}' = ?)
            """, Boolean.class, user, source.projectId(), source.itemId().toString()))) {
            throw conflict("CANVAS_COMMERCE_ACTIVE", "该素材正在合成，请等待当前任务结束");
        }
        canvasProjects.reserveGeneration(user, false, source.projectId());
        return original;
    }

    private void enforceActiveTaskLimit(UUID user, String plan) {
        int limit = switch (plan) {
            case "PRO" -> 3;
            case "FLAGSHIP" -> 5;
            default -> 1;
        };
        // The caller holds the account's wallet lock, which serializes submission across modes and API instances.
        long active = db.queryForObject("""
            select count(*) from studio_generation_task
            where account_id = ? and status in ('QUEUED', 'RUNNING')
            """, Long.class, user);
        if (active >= limit) {
            throw conflict("ACTIVE_TASK_LIMIT", "当前账号最多可同时进行 " + limit + " 个任务。请等待已有任务结束后再提交。");
        }
    }

    List<Map<String, Object>> userTasks(UUID user, boolean savedOnly) {
        String filter = savedOnly ? " and " + SAVED_MEDIA : "";
        return db.query(TASK_SELECT + "where t.account_id = ?" + filter + " order by t.created_at desc, t.id limit 100", this::task, user)
            .stream().map(Task::userView).toList();
    }

    record Session(UUID id, List<Map<String, Object>> tasks, UUID nextCursor) {}
    record SessionPage(List<Session> items, UUID nextCursor) {}
    record SessionTasks(List<Map<String, Object>> items, UUID nextCursor) {}

    SessionPage userSessions(UUID user, UUID before, boolean savedOnly, String type) {
        if (before != null) requireSession(user, before);
        String filter = SESSION_TASK_TYPE + (savedOnly ? " and " + SAVED_MEDIA : "");
        List<Task> tasks = db.query("""
            with roots as (
                select root.id, root.created_at from studio_generation_task root
                where root.account_id = ? and root.session_id is null
                  and (cast(? as uuid) is null or (root.created_at, root.id) < (
                      select anchor.created_at, anchor.id from studio_generation_task anchor
                      where anchor.account_id = ? and anchor.id = ?))
                  and exists (
                      select 1 from studio_generation_task t
                      where t.account_id = root.account_id and coalesce(t.session_id, t.id) = root.id
            """ + filter + """
                  )
                order by root.created_at desc, root.id desc limit ?
            ), page as (
                select roots.id as root_id, roots.created_at as root_created_at, member.id
                from roots cross join lateral (
                    select t.id from studio_generation_task t
                    where t.account_id = ? and coalesce(t.session_id, t.id) = roots.id
            """ + filter + """
                    order by t.created_at desc, t.id desc limit ?
                ) member
            )
            """ + TASK_SELECT + """
            join page on page.id = t.id
            order by page.root_created_at desc, page.root_id desc, t.created_at desc, t.id desc
            """, this::task, user, before, user, before, type, type, SESSION_PAGE_SIZE + 1, user, type, type, SESSION_TASK_PAGE_SIZE + 1);
        var grouped = new LinkedHashMap<UUID, List<Task>>();
        for (Task task : tasks) grouped.computeIfAbsent(task.sessionRoot(), unused -> new ArrayList<>()).add(task);
        List<Session> sessions = grouped.entrySet().stream().limit(SESSION_PAGE_SIZE).map(entry -> {
            SessionTasks versions = sessionTaskPage(entry.getValue());
            return new Session(entry.getKey(), versions.items(), versions.nextCursor());
        }).toList();
        UUID next = grouped.size() > SESSION_PAGE_SIZE ? sessions.getLast().id() : null;
        return new SessionPage(sessions, next);
    }

    SessionTasks sessionTasks(UUID user, UUID session, UUID before, boolean savedOnly, String type) {
        requireSession(user, session);
        if (before != null && !Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from studio_generation_task
                where account_id = ? and id = ? and coalesce(session_id, id) = ?)
            """, Boolean.class, user, before, session))) throw missing();
        String filter = SESSION_TASK_TYPE + (savedOnly ? " and " + SAVED_MEDIA : "");
        List<Task> tasks = db.query(TASK_SELECT + """
            where t.account_id = ? and coalesce(t.session_id, t.id) = ?
              and (cast(? as uuid) is null or (t.created_at, t.id) < (
                  select anchor.created_at, anchor.id from studio_generation_task anchor
                  where anchor.account_id = ? and anchor.id = ?))
            """ + filter + """
            order by t.created_at desc, t.id desc limit ?
            """, this::task, user, session, before, user, before, type, type, SESSION_TASK_PAGE_SIZE + 1);
        return sessionTaskPage(tasks);
    }

    private static SessionTasks sessionTaskPage(List<Task> tasks) {
        UUID next = tasks.size() > SESSION_TASK_PAGE_SIZE ? tasks.get(SESSION_TASK_PAGE_SIZE - 1).id() : null;
        return new SessionTasks(tasks.stream().limit(SESSION_TASK_PAGE_SIZE).map(Task::userView).toList(), next);
    }

    private void requireSession(UUID user, UUID session) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from studio_generation_task
                where account_id = ? and id = ? and session_id is null)
            """, Boolean.class, user, session))) throw missing();
    }

    ImageHistory imageHistory(UUID user, String status, String model, String query, UUID before, UUID projectId) {
        return mediaHistory(user, "IMAGE", status, model, query, before, projectId);
    }

    ImageHistory mediaHistory(UUID user, String type, String status, String model, String query, UUID before, UUID projectId) {
        if (projectId != null) canvasProjects.owned(user, projectId);
        String selected = status == null || status.isBlank() ? "ALL"
            : choice(status, IMAGE_HISTORY_STATUSES, "任务状态无效");
        String modelName = model == null || model.isBlank() ? null : text(model, 100, "模型名称最多 100 字");
        String search = query == null || query.isBlank() ? null : text(query, 200, "搜索内容最多 200 字");
        List<Task> page = db.query(TASK_SELECT + """
            where t.account_id = ? and m.type = ?
              and (cast(? as uuid) is null or t.canvas_project_id = ?)
              and case cast(? as text) when 'ALL' then true when 'ACTIVE' then t.status in ('QUEUED', 'RUNNING')
                   else t.status = ? end
              and (cast(? as text) is null or m.name = ?)
              and (cast(? as text) is null or strpos(lower(q.prompt), lower(?)) > 0)
              and (cast(? as uuid) is null or (t.created_at, t.id) < (
                   select anchor.created_at, anchor.id from studio_generation_task anchor
                   where anchor.account_id = ? and anchor.id = ? and (cast(? as uuid) is null or anchor.canvas_project_id = ?)))
            order by t.created_at desc, t.id desc limit ?
            """, this::task, user, type, projectId, projectId, selected, selected, modelName, modelName, search, search,
            before, user, before, projectId, projectId, IMAGE_HISTORY_PAGE_SIZE + 1);
        List<String> modelNames = db.queryForList("""
            select distinct m.name from studio_generation_task t
            join studio_generation_quote q on q.id = t.quote_id
            join studio_model_revision m on m.id = q.model_id
            where t.account_id = ? and m.type = ? and (cast(? as uuid) is null or t.canvas_project_id = ?) order by m.name
            """, String.class, user, type, projectId, projectId);
        String nextCursor = page.size() > IMAGE_HISTORY_PAGE_SIZE
            ? page.get(IMAGE_HISTORY_PAGE_SIZE - 1).id().toString() : null;
        return new ImageHistory(page.stream().limit(IMAGE_HISTORY_PAGE_SIZE).map(Task::userView).toList(), modelNames, nextCursor);
    }

    Map<String, Object> userTask(UUID user, UUID id) {
        return requireTask("where t.account_id = ? and t.id = ?", user, id).userView();
    }

    List<Map<String, Object>> projectEdits(UUID owner, UUID project, UUID item) {
        return db.query(TASK_SELECT + """
            where t.account_id = ? and t.canvas_project_id = ? and q.image_edit is not null
              and (cast(? as uuid) is null or q.image_edit ->> 'itemId' = ?)
            order by t.created_at desc, t.id desc limit 50
            """, this::task, owner, project, item, item == null ? null : item.toString())
            .stream().map(Task::userView).toList();
    }

    Task editCandidate(UUID owner, UUID project, UUID task) {
        return requireTask("""
            where t.account_id = ? and t.canvas_project_id = ? and t.id = ? and q.image_edit is not null
            """, owner, project, task);
    }

    Task videoEditCandidate(UUID owner, UUID project, UUID task) {
        return requireTask("""
            where t.account_id = ? and t.canvas_project_id = ? and t.id = ? and q.video_edit is not null
            """, owner, project, task);
    }

    @Transactional
    public void deleteUserMedia(UUID user, UUID id) {
        lockWallet(user);
        canvasProjects.lock(user);
        if (ReleaseAssetLibrary.isReferenced(db, user, "TASK", id)) {
            throw conflict("MEDIA_IN_USE", "作品仍被资产、画布或修改版本引用，请先移除引用");
        }
        if (Boolean.TRUE.equals(db.queryForObject("""
            select exists (
                select 1 from studio_generation_quote q join studio_generation_task t on t.quote_id = q.id
                where t.account_id = ? and q.video_edit ->> 'sourceId' = ? and t.status in ('QUEUED', 'RUNNING'))
            """, Boolean.class, user, id.toString()))) {
            throw conflict("CANVAS_VIDEO_EDIT_ACTIVE", "此视频正在重做片段，请等待任务结束后再删除");
        }
        if (Boolean.TRUE.equals(db.queryForObject("""
            select exists (
                select 1 from studio_generation_quote q join studio_generation_task t on t.quote_id = q.id
                where t.account_id = ? and q.params #>> '{commerceSource,sourceId}' = ? and t.status in ('QUEUED', 'RUNNING'))
            """, Boolean.class, user, id.toString()))) {
            throw conflict("CANVAS_COMMERCE_ACTIVE", "素材正在合成，请等待当前任务结束后再删除");
        }
        int deleted = db.update("""
            update studio_generation_task set media_deleted_at = statement_timestamp()
            where id = ? and account_id = ? and status = 'SUCCEEDED' and media_deleted_at is null
              and (media_expires_at is null or media_expires_at > statement_timestamp())
            """, id, user);
        if (deleted == 0 && !Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from studio_generation_task where id = ? and account_id = ? and status = 'SUCCEEDED')
            """, Boolean.class, id, user))) throw missing();
    }

    List<Task> adminTasks() {
        return db.query(TASK_SELECT + "order by t.created_at desc, t.id limit 100", this::task);
    }

    @Transactional
    public Map<String, Object> cancelUser(UUID user, UUID id) {
        Task task = requireTask("where t.account_id = ? and t.id = ? for update of t", user, id);
        return cancel(task).userView();
    }

    record Cancellation(Task task, boolean changed) {}

    Cancellation cancelAdmin(UUID id) {
        Task task = requireTask("where t.id = ? for update of t", id);
        return new Cancellation(cancel(task), !"CANCELED".equals(task.status()));
    }

    private Task cancel(Task task) {
        if ("CANCELED".equals(task.status())) return task;
        if (!"QUEUED".equals(task.status())) {
            throw conflict("TASK_NOT_CANCELLABLE", "只有尚未开始生成的任务可以取消");
        }
        settle(task, "CANCELED", null, List.of());
        return requireTask("where t.id = ?", task.id());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    public Optional<Claim> claim() {
        return claimForMode(null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    public Optional<Claim> claim(String mode) {
        return claimForMode(mode(mode));
    }

    private Optional<Claim> claimForMode(String mode) {
        // Coordinate only the short admission transaction across worker processes. The next
        // statement sees committed claims while provider I/O runs outside this lock.
        if (!ECONOMY.equals(mode)) {
            db.queryForList("select pg_advisory_xact_lock(?, ?)", HIGH_SPEED_ADMISSION_LOCK, 1);
        }
        catalog.lockForRead();
        Optional<Task> next = findTask("""
            left join (
                select active_model.provider_id, active_model.type, count(*) as jobs
                from studio_generation_task active
                join studio_generation_quote active_quote on active_quote.id = active.quote_id
                join studio_model_revision active_model on active_model.id = active_quote.model_id
                where active.status = 'RUNNING' and active_quote.generation_mode = 'HIGH_SPEED'
                  and cast(? as text) is distinct from 'ECONOMY'
                group by active_model.provider_id, active_model.type
            ) occupied on q.generation_mode = 'HIGH_SPEED' and t.status = 'QUEUED'
                         and occupied.provider_id = m.provider_id and occupied.type = m.type
            where t.status in ('QUEUED', 'RUNNING') and t.available_at <= clock_timestamp()
              and (t.lease_until is null or t.lease_until <= clock_timestamp())
              and (cast(? as text) is null or q.generation_mode = ?)
              and case when q.generation_mode = 'HIGH_SPEED' and t.status = 'QUEUED' then
                coalesce(occupied.jobs, 0) <
                    coalesce((cast(? as jsonb) -> (select p.alias from studio_provider_connection p where p.id = m.provider_id)
                              ->> m.type)::integer, case when m.type = 'IMAGE' then ? else ? end)
                else true end
            order by case when q.generation_mode = 'ECONOMY' then
                case t.generation_plan when 'FLAGSHIP' then 3 when 'PRO' then 2 when 'BASIC' then 1 else 0 end
                else 0 end desc,
                t.available_at, t.created_at, t.id limit 1 for update of t skip locked
            """, mode, mode, mode, providerLimits, imageLimit, videoLimit);
        if (next.isEmpty()) return Optional.empty();
        Task task = next.get();
        if ("RUNNING".equals(task.status()) && (task.executionExpired() || task.attempts() >= GENERATION_MAX_ATTEMPTS)) {
            settle(task, "FAILED", "TASK_EXECUTION_EXPIRED", List.of());
            return Optional.empty();
        }
        ReleaseCatalog.Model model = catalog.get(task.model());
        if ("QUEUED".equals(task.status()) && task.commerceSource() == null && (model.version() != task.version()
                || !model.mode().equals(task.mode()) || !catalog.available(model, task.account(), catalog.plan(task.account()))
                || model.imageLocalEdit()
                || !model.supportsTaskRatio(task.params(), task.adaptAspectRatio()) || model.pointsFor(task.params()) == null
                || (task.regionEdit() != null && !task.regionEdit().autoReplace())
                || (task.videoEdit() != null && (!catalog.referenceImageSupported(model)
                    || !canReadMedia(task.account(), task.videoEdit().sourceId(), 0)))
                || ((task.hasReferenceImage() || task.regionEdit() != null) && !catalog.referenceImageSupported(model)))) {
            settle(task, "FAILED", "MODEL_UNAVAILABLE", List.of());
            return Optional.empty();
        }
        UUID lease = UUID.randomUUID();
        int attempts = task.attempts() + 1;
        boolean preparesInput = task.hasReferenceImage() || task.regionEdit() != null || task.videoEdit() != null
            || task.optimizesTextPrompt();
        String stage = preparesInput && task.stage() == null ? "UNDERSTANDING" : task.stage();
        db.update("""
            update studio_generation_task set status = 'RUNNING', lease_id = ?,
                lease_until = clock_timestamp() + interval '3 minutes', attempts = ?, processing_stage = ?,
                first_claimed_at = case when status = 'QUEUED' then coalesce(first_claimed_at, clock_timestamp()) else first_claimed_at end
            where id = ?
            """, lease, attempts, stage, task.id());
        if ("QUEUED".equals(task.status())) {
            ReleaseNotificationEvents.taskStarted(db, task.account(), task.id(), task.mode(), task.type());
        }
        Map<String, Object> workerParams = task.params();
        if (workerParams.containsKey(ReleaseCommerce.PRICE_SNAPSHOT)) {
            workerParams = new LinkedHashMap<>(workerParams);
            workerParams.remove(ReleaseCommerce.PRICE_SNAPSHOT);
        }
        return Optional.of(new Claim(task.id(), lease, task.account(), model.id().toString(), model.providerAlias(), model.providerModel(),
            task.type(), task.mode(), task.prompt(), workerParams, task.upstreamJobId(), attempts,
            task.referenceImageId(), task.hasReferenceImage(), task.optimizerId(), task.optimizerVersion(),
            task.regionEdit(), task.videoEdit(), task.adaptAspectRatio()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 5)
    public boolean expireOneRunningTask() {
        Optional<Task> expired = findTask("""
            where t.status = 'RUNNING' and ((%s) or
                (t.attempts >= ? and (t.lease_until is null or t.lease_until <= clock_timestamp())))
            order by t.first_claimed_at nulls first, t.id limit 1 for update of t skip locked
            """.formatted(GENERATION_EXPIRED), GENERATION_MAX_ATTEMPTS);
        if (expired.isEmpty()) return false;
        settle(expired.get(), "FAILED", "TASK_EXECUTION_EXPIRED", List.of());
        return true;
    }

    public TaskInput taskInput(UUID id, UUID lease) {
        return db.query("""
            select r.content_type, r.bytes
            from studio_task_reference_image r join studio_generation_task t on t.id = r.task_id
            where t.id = ? and t.status = 'RUNNING' and t.lease_id = ? and t.lease_until > clock_timestamp()
            """, (row, index) -> new TaskInput(row.getString(1), row.getBytes(2)), id, lease)
            .stream().findFirst().orElseThrow(() -> new ApiException(409, "REFERENCE_IMAGE_UNAVAILABLE", "任务参考图已不可用"));
    }

    public byte[] taskCommerceLogo(UUID id, UUID lease) {
        return commerceLogos.readForTask(id, lease);
    }

    public boolean markGenerating(UUID id, UUID lease) {
        return db.update("""
            update studio_generation_task
            set processing_stage = case when processing_stage = 'UNDERSTANDING' then 'GENERATING' else processing_stage end,
                generation_started_at = clock_timestamp(),
                lease_until = clock_timestamp() + interval '3 minutes'
            where id = ? and status = 'RUNNING' and lease_id = ? and lease_until > clock_timestamp()
              and generation_started_at is null and upstream_job_id is null
              and (processing_stage is null or processing_stage = 'UNDERSTANDING')
            """, id, lease) == 1;
    }

    public boolean renew(UUID id, UUID lease) {
        return db.update("""
            update studio_generation_task set lease_until = clock_timestamp() + interval '3 minutes'
            where id = ? and status = 'RUNNING' and lease_id = ? and lease_until > clock_timestamp()
            """, id, lease) == 1;
    }

    public boolean defer(UUID id, UUID lease, String upstreamJobId, Duration delay) {
        String upstream = text(upstreamJobId, 200, "供应商任务标识无效");
        if (delay.isNegative() || delay.compareTo(Duration.ofMinutes(30)) > 0) {
            throw new IllegalArgumentException("Invalid worker polling delay");
        }
        return db.update("""
            update studio_generation_task
            set lease_id = null, lease_until = null, upstream_job_id = ?,
                available_at = clock_timestamp() + (? * interval '1 millisecond')
            where id = ? and status = 'RUNNING' and lease_id = ? and lease_until > clock_timestamp()
                and (upstream_job_id is null or upstream_job_id = ?)
            """, upstream, delay.toMillis(), id, lease, upstream) == 1;
    }

    @Transactional
    public boolean succeed(UUID id, UUID lease, List<String> resultUrls) {
        if (!List.of("/api/v1/generation/tasks/" + id + "/media/0").equals(resultUrls)) {
            throw new IllegalArgumentException("Unexpected result URLs for worker task");
        }
        return finish(id, lease, "SUCCEEDED", null, resultUrls);
    }

    @Transactional
    public boolean fail(UUID id, UUID lease, String errorCode) {
        if (errorCode == null || !errorCode.matches("[A-Z][A-Z0-9_]{0,63}")) {
            throw new IllegalArgumentException("Invalid worker error code");
        }
        return finish(id, lease, "FAILED", errorCode, List.of());
    }

    public boolean canReadMedia(UUID user, UUID id, int index) {
        if (index < 0) return false;
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists(
                select 1 from studio_generation_task t
                where t.id = ? and t.account_id = ? and jsonb_array_length(t.result_urls) > ? and
            """ + VIEWABLE_MEDIA + ")", Boolean.class, id, user, index));
    }

    void requireAttachableMedia(UUID owner, UUID source, int index, String type) {
        boolean found = !db.query("""
            select t.id from studio_generation_task t
            join studio_generation_quote q on q.id = t.quote_id
            join studio_model_revision m on m.id = q.model_id
            where t.id = ? and t.account_id = ? and m.type = ? and jsonb_array_length(t.result_urls) > ? and
            """ + VIEWABLE_MEDIA + " for update of t", (row, ignored) -> row.getObject(1, UUID.class),
            source, owner, type, index).isEmpty();
        if (!found) throw new ApiException(404, "MEDIA_NOT_FOUND", "作品已失效或无法使用");
    }

    public boolean canReadVideoEditSource(UUID task, UUID lease, UUID source) {
        // An active edit may finish after its source's public retention window. Cleanup keeps
        // the source file until the edit settles, and only the active worker lease can read it.
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists (
                select 1 from studio_generation_task edit
                join studio_generation_quote q on q.id = edit.quote_id
                join studio_generation_task original on original.id = ? and original.account_id = edit.account_id
                where edit.id = ? and edit.status = 'RUNNING' and edit.lease_id = ?
                  and edit.lease_until > clock_timestamp() and q.video_edit ->> 'sourceId' = original.id::text
                  and original.status = 'SUCCEEDED' and original.media_deleted_at is null and original.media_cleaned_at is null
                  and jsonb_array_length(original.result_urls) > 0)
            """, Boolean.class, source, task, lease));
    }

    public boolean canReadCommerceSource(UUID task, UUID lease, CommerceSource source) {
        if (source == null || source.mediaIndex() != 0) return false;
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists (
                select 1 from studio_generation_task edit
                join studio_generation_quote q on q.id = edit.quote_id
                join studio_generation_task t on t.id = ? and t.account_id = edit.account_id
                join studio_generation_quote original on original.id = t.quote_id and original.model_id = q.model_id
                join studio_model_revision model on model.id = original.model_id
                join studio_canvas_project project on project.id = ? and project.account_id = edit.account_id
                cross join lateral jsonb_array_elements(project.items) item
                where edit.id = ? and edit.status = 'RUNNING' and edit.lease_id = ? and edit.lease_until > clock_timestamp()
                  and edit.canvas_project_id = project.id and q.params #>> '{commerceSource,projectId}' = project.id::text
                  and q.params #>> '{commerceSource,itemId}' = ? and q.params #>> '{commerceSource,sourceId}' = t.id::text
                  and q.params #>> '{commerceSource,mediaIndex}' = '0'
                  and jsonb_exists(original.params, 'commerce') = ?
                  and item ->> 'id' = q.params #>> '{commerceSource,itemId}' and item ->> 'type' = model.type
                  and item ->> 'sourceType' = 'TASK' and item ->> 'sourceId' = t.id::text
                  and coalesce(item ->> 'mediaIndex', '0') = '0' and jsonb_array_length(t.result_urls) > 0 and
            """ + VIEWABLE_MEDIA + ")", Boolean.class, source.sourceId(), source.projectId(), task, lease,
                source.itemId().toString(), source.alreadyComposed()));
    }

    public boolean canReadPoster(UUID user, UUID id) {
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists(
                select 1 from studio_generation_task t
                where t.id = ? and t.account_id = ? and t.poster_ready and jsonb_array_length(t.result_urls) > 0 and
            """ + VIEWABLE_MEDIA + ")", Boolean.class, id, user));
    }

    public Optional<PosterClaim> claimVideoPoster() {
        String available = """
            and not t.poster_ready and t.media_cleaned_at is null and jsonb_array_length(t.result_urls) > 0
            and t.poster_attempts < %d and (t.poster_retry_at is null or t.poster_retry_at <= statement_timestamp())
            """.formatted(POSTER_MAX_ATTEMPTS);
        return db.query("""
            with next as (
                select t.id from studio_generation_task t
                join studio_generation_quote q on q.id = t.quote_id
                join studio_model_revision m on m.id = q.model_id and m.type = 'VIDEO'
                where
            """ + VIEWABLE_MEDIA + available + """
                order by t.completed_at, t.id limit 1 for update of t skip locked
            )
            update studio_generation_task t
            set poster_attempts = t.poster_attempts + 1, poster_retry_at = statement_timestamp() + interval '1 minute'
            from next where t.id = next.id
            returning t.id, t.poster_attempts, t.poster_retry_at
            """, (row, i) -> new PosterClaim(row.getObject("id", UUID.class), row.getInt("poster_attempts"),
                row.getObject("poster_retry_at", OffsetDateTime.class)))
            .stream().findFirst();
    }

    @Transactional(rollbackFor = IOException.class)
    public void publishVideoPoster(PosterClaim claim, PosterPublisher publisher) throws IOException {
        // Keep the row locked for the atomic rename so deletion cannot complete before the poster is published.
        boolean reserved = db.update("""
            update studio_generation_task t set poster_ready = true, poster_retry_at = null
            where t.id = ? and t.poster_attempts = ? and t.poster_retry_at = ? and t.poster_retry_at > clock_timestamp()
            and not t.poster_ready and t.media_cleaned_at is null and
            """ + VIEWABLE_MEDIA, claim.id(), claim.attempt(), claim.leaseUntil()) == 1;
        if (reserved) publisher.publish();
    }

    public void failVideoPoster(PosterClaim claim, boolean originalMissing) {
        if (originalMissing || claim.attempt() >= POSTER_MAX_ATTEMPTS) {
            db.update("""
                update studio_generation_task set poster_attempts = ?, poster_retry_at = null
                where id = ? and poster_attempts = ? and poster_retry_at = ? and not poster_ready
                """, POSTER_MAX_ATTEMPTS, claim.id(), claim.attempt(), claim.leaseUntil());
        }
    }

    public void deferVideoPoster(PosterClaim claim) {
        db.update("""
            update studio_generation_task
            set poster_attempts = poster_attempts - 1, poster_retry_at = statement_timestamp() + interval '1 minute'
            where id = ? and poster_attempts = ? and poster_retry_at = ? and not poster_ready
            """, claim.id(), claim.attempt(), claim.leaseUntil());
    }

    private boolean finish(UUID id, UUID lease, String status, String error, List<String> urls) {
        Optional<Task> running = findTask("""
            where t.id = ? and t.status = 'RUNNING' and t.lease_id = ? and t.lease_until > clock_timestamp()
            for update of t
            """, id, lease);
        if (running.isEmpty()) return false;
        Task task = running.get();
        if (task.executionExpired()) {
            settle(task, "FAILED", "TASK_EXECUTION_EXPIRED", List.of());
            return !"SUCCEEDED".equals(status);
        }
        settle(task, status, error, urls);
        return true;
    }

    private void settle(Task task, String status, String error, List<String> results) {
        boolean captured = "SUCCEEDED".equals(status);
        String temporaryReason = null;
        UUID canvasProject = null;
        if (captured) {
            // Wallet updates serialize settlements across workers and membership changes.
            // Count from a fresh statement after taking that lock, before this task becomes successful.
            String currentPlan = db.queryForObject("""
                update studio_wallet set held = held - ?, credits = credits - ? where account_id = ?
                    returning studio_billing_plan(account_id, plan)
                """, String.class, task.points(), task.points(), task.account());
            if ((task.videoEdit() != null && !task.videoEdit().standalone()) || (task.regionEdit() != null && !task.regionEdit().standalone() && (!task.regionEdit().autoReplace()
                    || !canvasProjects.autoApplyRegion(task.account(), task.regionEdit(), task.id())))) {
                temporaryReason = "EDIT_CANDIDATE";
            } else if (task.autoSaveMedia() != null) {
                temporaryReason = temporaryReason(task.autoSaveMedia(), currentPlan, task.account(), results.size());
            }
            if (task.canvasRequested()) {
                String title = switch (String.valueOf(task.params().get("audioSkillOperation"))) {
                    case "MUSIC" -> "背景音乐";
                    case "VOICE" -> "商品口播";
                    default -> "电商增强";
                };
                canvasProject = canvasProjects.attachGeneration(task.account(), task.id(), task.canvasProjectId(),
                    task.canvasTargetItemId(), task.prompt(), results.size(), task.type(), task.commerceSource(), title);
            }
        } else {
            db.update("update studio_wallet set held = held - ? where account_id = ?", task.points(), task.account());
        }
        db.update("""
            update studio_generation_task set status = ?, completed_at = clock_timestamp(), lease_id = null, lease_until = null,
                error_code = ?, result_urls = cast(? as jsonb), processing_stage = null
            where id = ?
            """, status, error, json.encode(results), task.id());
        if (canvasProject != null && task.createCanvasProject()) {
            db.update("update studio_generation_task set canvas_project_id = ? where id = ?", canvasProject, task.id());
        }
        if (task.hasReferenceImage() || (task.regionEdit() != null && task.regionEdit().usesSnapshot())) {
            db.update("delete from studio_task_reference_image where task_id = ?", task.id());
        }
        if (ReleaseCommerce.logoId(task.params()) != null && (!captured || !"VIDEO".equals(task.type()))) {
            commerceLogos.detach(task.id());
        }
        if (captured && ((task.regionEdit() != null && task.regionEdit().standalone())
                || (task.videoEdit() != null && task.videoEdit().standalone()))) {
            db.update("update studio_generation_task set storage_state = 'SAVED', media_expires_at = null where id = ?", task.id());
        } else if (captured && task.autoSaveMedia() != null) {
            String storageState = temporaryReason == null ? "SAVED" : "TEMPORARY";
            Integer retention = Boolean.TRUE.equals(task.autoCleanupMedia()) ? task.retentionDays() : null;
            if (temporaryReason != null) retention = 1;
            db.update("""
                update studio_generation_task set storage_state = ?,
                    media_expires_at = completed_at + (cast(? as integer) * interval '24 hours')
                where id = ?
                """, storageState, retention, task.id());
        }
        db.update("insert into studio_wallet_ledger (account_id, task_id, operation, amount) values (?, ?, ?, ?)",
            task.account(), task.id(), captured ? "CAPTURE" : "RELEASE", task.points());
        if (captured || "FAILED".equals(status)) {
            ReleaseNotificationEvents.taskFinished(db, task.account(), task.id(), task.type(), captured);
        }
    }

    public List<UUID> claimMediaCleanup() {
        return db.query("""
            with due as (
                select original.id from studio_generation_task original
                where original.status = 'SUCCEEDED' and media_cleaned_at is null
                    and coalesce(media_deleted_at, media_expires_at) <= statement_timestamp()
                    and (media_cleanup_retry_at is null or media_cleanup_retry_at <= statement_timestamp())
                    and not public.studio_media_referenced(original.account_id, 'TASK', original.id)
                    and not exists (
                        select 1 from studio_generation_quote q join studio_generation_task editing on editing.quote_id = q.id
                        where (q.video_edit ->> 'sourceId' = original.id::text or
                               q.params #>> '{commerceSource,sourceId}' = original.id::text)
                          and editing.account_id = original.account_id
                          and editing.status in ('QUEUED', 'RUNNING'))
                order by coalesce(media_deleted_at, media_expires_at), original.id limit ? for update of original skip locked
            )
            update studio_generation_task t set media_cleanup_retry_at = statement_timestamp() + interval '1 minute'
            from due where t.id = due.id returning t.id
            """, (row, index) -> row.getObject(1, UUID.class), MEDIA_CLEANUP_BATCH);
    }

    public void completeMediaCleanup(UUID id) {
        db.update("""
            with cleaned as (
                update studio_generation_task set media_cleaned_at = statement_timestamp()
                where id = ? and status = 'SUCCEEDED' and media_cleaned_at is null
                    and coalesce(media_deleted_at, media_expires_at) <= statement_timestamp()
                returning id
            )
            delete from studio_task_commerce_logo where task_id in (select id from cleaned)
            """, id);
    }

    private Task requireTask(String condition, Object... args) {
        return findTask(condition, args).orElseThrow(ReleaseInput::missing);
    }

    private Optional<Task> findTask(String condition, Object... args) {
        return db.query(TASK_SELECT + condition, this::task, args).stream().findFirst();
    }

    private Task task(ResultSet row, int index) throws SQLException {
        return new Task(row.getObject("id", UUID.class), row.getObject("account_id", UUID.class),
            row.getObject("quote_id", UUID.class), row.getObject("model_id", UUID.class), row.getInt("model_version"),
            row.getString("name"), row.getString("type"), row.getString("mode"), row.getString("email"),
            row.getString("prompt"), row.getBigDecimal("points"), json.decode(row.getString("params"), PARAMS), row.getString("status"),
            row.getObject("created_at", OffsetDateTime.class), row.getInt("attempts"), row.getString("upstream_job_id"),
            row.getString("error_code"), json.decode(row.getString("result_urls"), URLS), row.getString("processing_stage"),
            row.getObject("delivery_started_at", OffsetDateTime.class) != null, row.getBoolean("execution_expired"),
            row.getObject("reference_image_id", UUID.class), assetReference(row), row.getObject("optimizer_model_id", UUID.class),
            row.getObject("optimizer_model_version", Integer.class), ReleaseTaskTimings.read(row),
            row.getObject("completed_at", OffsetDateTime.class), row.getObject("media_expires_at", OffsetDateTime.class),
            row.getString("visible_storage_state"), row.getObject("storage_auto_save", Boolean.class),
            row.getObject("storage_auto_cleanup", Boolean.class), row.getObject("storage_retention_days", Integer.class),
            row.getBoolean("poster_ready"), row.getBoolean("poster_pending"),
            row.getBoolean("create_canvas_project"), row.getObject("canvas_project_id", UUID.class),
            row.getObject("canvas_target_item_id", UUID.class), row.getObject("session_id", UUID.class),
            regionEdit(row.getString("image_edit")), videoEdit(row.getString("video_edit")), row.getObject("edit_sequence", Integer.class),
            row.getBoolean("video_edit_supported"),
            row.getBoolean("adapt_aspect_ratio"));
    }

    private RegionEdit regionEdit(String document) {
        return document == null ? null : json.decode(document, REGION_EDIT);
    }

    private VideoEdit videoEdit(String document) {
        return document == null ? null : json.decode(document, VIDEO_EDIT);
    }

    private static AssetReference assetReference(ResultSet row) throws SQLException {
        UUID asset = row.getObject("reference_asset_id", UUID.class);
        if (asset == null) return null;
        UUID project = row.getObject("reference_asset_project_id", UUID.class);
        return new AssetReference(project, asset, row.getObject("reference_task_media_index", Integer.class));
    }
}

/** Only the user API owns quote DELETE privileges; worker/admin processes do not run cleanup. */
@Component
@Profile("release & user-api")
final class QuoteExpiryCleanup {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(QuoteExpiryCleanup.class);
    private final ReleaseJobs jobs;

    QuoteExpiryCleanup(ReleaseJobs jobs) { this.jobs = jobs; }

    @Scheduled(fixedDelayString = "${studio.release.quote-cleanup-delay-ms:15000}")
    void cleanup() {
        try { jobs.deleteExpiredQuotes(); }
        catch (DataAccessException | TransactionException unavailable) {
            LOG.warn("Expired quote cleanup deferred; a later pass will retry");
        }
    }
}
