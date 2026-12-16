package com.guangxu.studio.release.core;

import static com.guangxu.studio.release.core.ReleaseInput.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.guangxu.studio.release.core.ReleaseCatalog.ImageSpec;
import com.guangxu.studio.release.core.ReleaseCatalog.VideoSpec;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("release & admin-api")
class ReleaseAdminOperations {
    private static final TypeReference<Map<String, Object>> DOCUMENT = new TypeReference<>() {};
    private static final BigDecimal MAX_MODEL_PRICE = BigDecimal.valueOf(10000);
    private static final String POLICIES = """
        select p.id, p.name, p.subject_type, coalesce(a.email, p.subject_selector) as subject, p.tier, p.effect, p.enabled
        from studio_model_access_policy p left join studio_account a on a.id = p.subject_account_id
        """;

    private record Provider(UUID id, String name, String alias, String vendor, String channel) {}
    private record Wallet(String plan, BigDecimal credits, BigDecimal held) {}
    private record Adjustment(UUID account, BigDecimal credits, String plan, String reason, String response) {}

    private final JdbcTemplate db;
    private final ReleaseCatalog catalog;
    private final ReleaseJobs jobs;
    private final ReleaseJson json;
    private final ReleaseAdminReferences refs;
    private final ManagedProviders managed;

    ReleaseAdminOperations(JdbcTemplate db, ReleaseCatalog catalog, ReleaseJobs jobs, ReleaseJson json,
                           ReleaseAdminReferences refs, ManagedProviders managed) {
        this.db = db;
        this.catalog = catalog;
        this.jobs = jobs;
        this.json = json;
        this.refs = refs;
        this.managed = managed;
    }

    List<Map<String, Object>> queue(boolean readOnly) {
        if (!readOnly) return jobs.adminTasks().stream().map(this::taskView).toList();
        return jobs.adminTasks().stream().map(task -> Map.<String, Object>of(
            "id", refs.encode("task", task.id()), "modelName", task.modelName(), "type", task.type(),
            "mode", task.mode(), "createdAt", task.createdAt(), "status", task.status(), "cancellable", false)).toList();
    }

    @Transactional
    public Map<String, Object> cancel(UUID actor, String reference, String action, String reason) {
        choice(action, Set.of("CANCEL"), "请选择取消任务");
        String note = reason(reason);
        UUID id = refs.decode("task", reference);
        ReleaseJobs.Cancellation result = jobs.cancelAdmin(id);
        if (result.changed()) audit(actor, "TASK_CANCEL", "task", id, note, Map.of());
        return taskView(result.task());
    }

    private Map<String, Object> taskView(ReleaseJobs.Task task) {
        return task.view(refs.encode("task", task.id()), true);
    }

    List<Map<String, Object>> models(boolean reviewOnly) {
        return catalog.adminModels().stream()
            .filter(model -> !reviewOnly || !model.published())
            .map(model -> modelView(model, reviewOnly)).toList();
    }

    @Transactional
    public Map<String, Object> draft(UUID actor, String name, String tier, String requestedType, String requestedMode,
                                     JsonNode requestedCost, String providerReference, String providerModel,
                                     String ratio, String quality, Integer duration, String reason, Integer priority, Boolean imageInput,
                                     Boolean imageLocalEdit, JsonNode requestedVideoSpecs, JsonNode requestedImageSpecs, JsonNode requestedRatios,
                                     JsonNode requestedVideoDefaults, String replacesModelReference) {
        if (Boolean.TRUE.equals(imageLocalEdit)) throw invalid("局部修改已使用普通图片生成模型");
        String label = text(name, 100, "请输入模型名称");
        String level = tier(tier);
        String type = choice(requestedType, Set.of("IMAGE", "VIDEO", "PROMPT"), "请选择图片、视频或提示词优化");
        boolean prompt = "PROMPT".equals(type);
        String defaultMode = prompt || "FLAGSHIP".equals(level) ? HIGH_SPEED : ECONOMY;
        String mode = modelMode(requestedMode == null || requestedMode.isBlank() ? defaultMode : requestedMode, type, level);
        boolean video = "VIDEO".equals(type);
        String aspect = defaultModelRatio(prompt, video, ratio, requestedRatios);
        List<VideoSpec> videoSpecs = videoSpecs(video, requestedVideoSpecs);
        if (videoSpecs == null && requestedVideoDefaults != null && !requestedVideoDefaults.isNull()) {
            throw invalid("请先配置视频规格，再设置默认组合");
        }
        List<ImageSpec> imageSpecs = imageSpecs("IMAGE".equals(type), requestedImageSpecs);
        String format;
        BigDecimal cost;
        if (imageSpecs != null) {
            if (duration != null) throw invalid("图片无需填写时长");
            ImageSpec representative = imageSpecs.stream().filter(ImageSpec::available).findFirst()
                .orElseGet(() -> imageSpecs.stream().filter(ImageSpec::supported).findFirst().orElseThrow());
            format = representative.quality();
            cost = Objects.requireNonNullElse(representative.points(), BigDecimal.ONE);
        } else if (videoSpecs == null) {
            format = prompt ? "TEXT" : choice(quality, video ? VIDEO_QUALITIES : IMAGE_QUALITIES, "请选择支持的清晰度");
            if (video ? duration == null || duration < 4 || duration > 12 : duration != null) {
                throw invalid("旧版视频规格时长为 4 到 12 秒，图片无需填写时长");
            }
            cost = ReleaseAmount.input(requestedCost, prompt ? BigDecimal.ZERO : ReleaseAmount.MIN_PAID, MAX_MODEL_PRICE,
                "费用最多保留两位小数。提示词优化费用可设为 0.00，媒体模型费用最低为 0.01，最高为 10000.00");
        } else {
            VideoSpec representative = videoDefault(videoSpecs, requestedVideoDefaults);
            format = representative.quality();
            duration = representative.duration();
            cost = Objects.requireNonNullElse(representative.points(), BigDecimal.ONE);
        }
        int order = priority == null ? 100 : priority;
        if (order < 0 || order > 10000) throw invalid("优先级应为 0 到 10000 的整数，数值越小越优先");
        String upstream = text(providerModel, 120, "请输入供应商模型或推理接入点");
        if (!upstream.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,119}")) throw invalid("供应商模型标识无效");
        String note = reason(reason);
        UUID providerId = refs.decode("provider", providerReference);
        catalog.lockForWrite();
        Provider provider = provider(providerId);
        if (!catalog.configured(provider.alias())) throw invalid("供应商别名未配置");
        UUID replacesModel = null;
        if (replacesModelReference != null) {
            replacesModel = refs.decode("model", replacesModelReference);
            var previous = catalog.get(replacesModel);
            if (!video || !"VIDEO".equals(previous.type()) || !providerId.equals(previous.providerId())
                    || "DELETED".equals(previous.status())) {
                throw invalid("请在原供应商下编辑有效的视频模型修订");
            }
        }
        var connection = managed.find(providerId);
        String apiMode = connection.map(ManagedProviders.Connection::apiMode).orElse("ARK");
        boolean vision = Boolean.TRUE.equals(imageInput);
        if (vision && (!prompt || connection.filter(providerConnection -> "OPENAI_COMPATIBLE".equals(providerConnection.apiMode())).isEmpty())) {
            throw invalid("只有使用 OpenAI 兼容连接的提示词优化模型可以开启图片理解");
        }
        validateProviderModel(apiMode, type, upstream, format, duration, imageSpecs, videoSpecs);
        int providerVersion = connection.map(ManagedProviders.Connection::routeVersion).orElse(1);
        UUID id = UUID.randomUUID();
        db.update("""
            insert into studio_model_revision (id, created_by, provider_id, provider_model, name, tier, type, mode, cost,
                ratio, quality, duration, priority, provider_version, image_input, video_specs, image_specs, replaces_model_id)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, cast(? as jsonb), cast(? as jsonb), ?)
            """, id, actor, providerId, upstream, label, level, type, mode, cost, aspect, format, duration, order, providerVersion,
            vision, videoSpecs == null ? null : json.encode(videoSpecs), imageSpecs == null ? null : json.encode(imageSpecs), replacesModel);
        audit(actor, "MODEL_DRAFT", "model", id, note,
            Map.of("name", label, "cost", cost, "mode", mode, "providerAlias", provider.alias(), "imageInput", vision, "defaultRatio", aspect));
        return modelView(catalog.get(id), false);
    }

    private static String defaultModelRatio(boolean prompt, boolean video, String ratio, JsonNode input) {
        if (prompt) {
            if (input != null && !input.isNull()) throw invalid("提示词优化无需设置画面比例");
            return "1:1";
        }
        Set<String> accepted = video ? VIDEO_RATIOS : IMAGE_RATIOS;
        if (input == null || input.isNull()) {
            return ratio == null ? (video ? "16:9" : "1:1") : modelRatio(ratio, accepted);
        }
        // Accept old admin requests and use their preferred ratio as a default only.
        if (!input.isArray() || input.isEmpty() || input.size() > accepted.size()) {
            throw invalid("请至少选择一个支持的画面比例");
        }
        List<String> ratios = new ArrayList<>(input.size());
        for (JsonNode item : input) {
            if (!item.isTextual()) throw invalid("画面比例必须使用文本标识");
            String option = modelRatio(item.textValue(), accepted);
            if (ratios.contains(option)) throw invalid("画面比例不能重复");
            ratios.add(option);
        }
        String preferred = ratio == null ? ratios.getFirst() : modelRatio(ratio, accepted);
        if (!ratios.contains(preferred)) throw invalid("默认画面比例必须在所选比例中");
        return preferred;
    }

    private static String modelRatio(String ratio, Set<String> accepted) {
        String value = ratio == null ? "" : ratio.strip();
        if (!accepted.contains(value)) throw invalid("请选择支持的画面比例");
        return value;
    }

    private static List<VideoSpec> videoSpecs(boolean video, JsonNode input) {
        if (input == null || input.isNull() || (video && input.isArray() && input.isEmpty())) return null;
        int maxCombinations = VIDEO_QUALITIES.size() * (MAX_VIDEO_DURATION - MIN_VIDEO_DURATION + 1);
        if (!video || !input.isArray() || input.size() > maxCombinations) {
            throw invalid("请输入有效的视频时长价目表");
        }
        var result = new ArrayList<VideoSpec>(input.size());
        var combinations = new HashSet<Map.Entry<String, Integer>>();
        for (JsonNode spec : input) {
            if (!spec.isObject() || !spec.path("quality").isTextual() || !spec.path("duration").isIntegralNumber()
                    || !spec.path("duration").canConvertToInt() || !spec.path("supported").isBoolean()
                    || !spec.path("enabled").isBoolean()) {
                throw invalid("请选择有效的视频清晰度、时长、支持和开放状态");
            }
            String quality = choice(spec.path("quality").textValue(), VIDEO_QUALITIES, "视频清晰度无效");
            int duration = spec.path("duration").intValue();
            if (duration < MIN_VIDEO_DURATION || duration > MAX_VIDEO_DURATION) throw invalid("视频时长规格无效");
            if (!combinations.add(Map.entry(quality, duration))) throw invalid("视频时长和清晰度组合不能重复");
            boolean supported = spec.path("supported").booleanValue();
            boolean enabled = spec.path("enabled").booleanValue();
            BigDecimal points = specPoints(spec.get("points"), "视频费用须在 0.01 至 10000.00 之间，最多保留两位小数");
            if (enabled && (!supported || points == null)) throw invalid("开放的视频规格须已支持并设置费用");
            result.add(new VideoSpec(quality, duration, supported, enabled, points));
        }
        if (result.stream().noneMatch(VideoSpec::supported)) throw invalid("请选择至少一个模型支持的视频规格");
        result.sort(Comparator.comparingInt((VideoSpec spec) -> VIDEO_QUALITY_ORDER.indexOf(spec.quality()))
            .thenComparingInt(VideoSpec::duration));
        return List.copyOf(result);
    }

    private static VideoSpec videoDefault(List<VideoSpec> specs, JsonNode input) {
        if (input == null || input.isNull()) {
            return specs.stream().filter(VideoSpec::available).findFirst()
                .orElseGet(() -> specs.stream().filter(VideoSpec::supported).findFirst().orElseThrow());
        }
        var quality = input.path("quality");
        var duration = input.path("duration");
        if (!input.isObject() || !quality.isTextual() || !duration.isIntegralNumber() || !duration.canConvertToInt()) {
            throw invalid("请选择有效的默认视频清晰度与时长");
        }
        return specs.stream().filter(spec -> spec.available() && spec.quality().equals(quality.textValue())
            && spec.duration() == duration.intValue()).findFirst()
            .orElseThrow(() -> MediaProviderRules.videoSpecNotSupported("默认组合须已开放并设置费用",
                specs.stream().filter(VideoSpec::available)
                    .map(spec -> new MediaProviderRules.VideoCombination(spec.quality(), spec.duration())).toList()));
    }

    private static List<ImageSpec> imageSpecs(boolean image, JsonNode input) {
        if (input == null || input.isNull()) return null;
        if (!image || !input.isArray() || input.isEmpty() || input.size() > IMAGE_QUALITIES.size()) {
            throw invalid("请输入有效的图片清晰度价目表");
        }
        var result = new ArrayList<ImageSpec>(input.size());
        var qualities = new HashSet<String>();
        for (JsonNode spec : input) {
            if (!spec.isObject() || !spec.path("quality").isTextual()
                    || !spec.path("supported").isBoolean() || !spec.path("enabled").isBoolean()) {
                throw invalid("请选择有效的图片清晰度、支持和开放状态");
            }
            String quality = choice(spec.path("quality").textValue(), IMAGE_QUALITIES, "图片清晰度无效");
            if (!qualities.add(quality)) throw invalid("图片清晰度不能重复");
            boolean supported = spec.path("supported").booleanValue();
            boolean enabled = spec.path("enabled").booleanValue();
            BigDecimal points = specPoints(spec.get("points"), "图片费用须在 0.01 至 10000.00 之间，最多保留两位小数");
            if (enabled && (!supported || points == null)) throw invalid("开放的图片规格须已支持并设置费用");
            result.add(new ImageSpec(quality, supported, enabled, points));
        }
        if (result.stream().noneMatch(ImageSpec::supported)) throw invalid("请选择至少一个模型支持的图片清晰度");
        result.sort(Comparator.comparing(ImageSpec::quality));
        return List.copyOf(result);
    }

    private static BigDecimal specPoints(JsonNode input, String message) {
        if (input == null || input.isNull()) return null;
        return ReleaseAmount.input(input, ReleaseAmount.MIN_PAID, MAX_MODEL_PRICE, message);
    }

    private static void validateProviderModel(String apiMode, String type, String model, String quality, Integer duration,
            List<ImageSpec> imageSpecs, List<VideoSpec> videoSpecs) {
        if (!MediaProviderRules.acceptsMediaModel(apiMode, model, type)) {
            throw invalid("当前供应商通道未适配此类型或模型标识");
        }
        if ("IMAGE".equals(type)) {
            var qualities = MediaProviderRules.modelCapabilities(apiMode, model, type).imageQualities();
            boolean valid = imageSpecs == null ? qualities.contains(quality)
                    : imageSpecs.stream().filter(ImageSpec::supported).allMatch(spec -> qualities.contains(spec.quality()));
            if (!valid) throw invalid("该模型支持的图片清晰度为 " + String.join("、", qualities));
        } else if ("VIDEO".equals(type)) {
            boolean valid = videoSpecs == null ? duration != null && MediaProviderRules.providerSupportsVideoSpec(apiMode, model, quality, duration, true)
                    : videoSpecs.stream().filter(VideoSpec::supported)
                        .allMatch(spec -> MediaProviderRules.providerSupportsVideoSpec(apiMode, model, spec.quality(), spec.duration(), false));
            if (!valid) throw MediaProviderRules.videoSpecNotSupported("供应商不支持所选视频清晰度和时长",
                MediaProviderRules.videoCombinations(apiMode, model));
        }
    }

    @Transactional
    public Map<String, Object> changeModel(UUID actor, String reference, String status, String reason) {
        String note = reason(reason);
        UUID id = refs.decode("model", reference);
        catalog.lockForWrite();
        ReleaseCatalog.Model model = catalog.get(id);
        if ("DELETED".equals(model.status())) throw missing();
        boolean publishing = "PUBLISHED".equals(status);
        if (status.equals(model.status())) return modelView(model, publishing);
        if (publishing) {
            if (actor.equals(model.createdBy())) {
                throw conflict("SECOND_ADMIN_REQUIRED", "创建这份模型草稿的账号不能发布，请由另一位发布员复核");
            }
            var connection = managed.find(model.providerId());
            if (connection.isPresent() && actor.equals(connection.get().updatedBy())) {
                throw conflict("SECOND_ADMIN_REQUIRED", "最后修改此供应商连接路由的账号不能发布，请由另一位发布员复核");
            }
            if (!catalog.configured(model.providerAlias())) throw invalid("供应商别名未配置");
            String apiMode = connection.map(ManagedProviders.Connection::apiMode).orElse("ARK");
            validateProviderModel(apiMode, model.type(), model.providerModel(), model.quality(), model.duration(), model.imageSpecs(), model.videoSpecs());
            if (model.imageInput() && connection.filter(provider -> "OPENAI_COMPATIBLE".equals(provider.apiMode())).isEmpty()) {
                throw invalid("图片理解需要使用 OpenAI 兼容连接，请核对供应商协议");
            }
            supersedeVideoRevision(actor, model, note);
        }
        int providerVersion = managed.find(model.providerId()).map(ManagedProviders.Connection::routeVersion).orElse(1);
        db.update("update studio_model_revision set status = ?, version = version + 1, provider_version = ? where id = ?", status, providerVersion, id);
        audit(actor, "MODEL_" + status, "model", id, note, Map.of("previousStatus", model.status()));
        return modelView(catalog.get(id), publishing);
    }

    private void supersedeVideoRevision(UUID actor, ReleaseCatalog.Model model, String reason) {
        if (!"VIDEO".equals(model.type())) return;
        UUID predecessor = db.queryForObject("select replaces_model_id from studio_model_revision where id = ?", UUID.class, model.id());
        boolean anotherPublished = Boolean.TRUE.equals(db.queryForObject("""
            select exists (select 1 from studio_model_revision
                where status = 'PUBLISHED' and id <> ? and replaces_model_id in (?, ?))
            """, Boolean.class, model.id(), model.id(), predecessor));
        if (anotherPublished) throw conflict("MODEL_REVISION_REPLACED", "已有更新的视频规格发布，请从已发布版本继续编辑");
        if (predecessor != null && db.update("""
            update studio_model_revision set status = 'SUSPENDED', version = version + 1
            where id = ? and status = 'PUBLISHED'
            """, predecessor) == 1) {
            audit(actor, "MODEL_SUSPENDED", "model", predecessor, reason, Map.of("previousStatus", "PUBLISHED"));
        }
    }

    @Transactional
    public void deleteModel(UUID actor, String reference, String reason) {
        String note = reason(reason);
        UUID id = refs.decode("model", reference);
        catalog.lockForWrite();
        ReleaseCatalog.Model model = catalog.get(id);
        if ("DELETED".equals(model.status())) return;
        if (model.published()) {
            throw conflict("MODEL_MUST_BE_SUSPENDED", "请先停用已发布的模型，再删除");
        }
        db.update("update studio_model_revision set status = 'DELETED', version = version + 1 where id = ?", id);
        audit(actor, "MODEL_DELETED", "model", id, note,
            Map.of("name", model.name(), "previousStatus", model.status()));
    }

    private Map<String, Object> modelView(ReleaseCatalog.Model model, boolean reviewOnly) {
        Map<String, Object> view = new LinkedHashMap<>(model.view());
        view.put("id", refs.encode("model", model.id()));
        view.remove("modelId");
        if (!reviewOnly) {
            view.put("createdBy", refs.encode("admin", model.createdBy()));
            view.put("providerConnectionId", refs.encode("provider", model.providerId()));
        }
        view.put("providerAlias", model.providerAlias());
        view.put("providerModel", model.providerModel());
        view.put("ratio", model.ratio());
        if (model.videoSpecs() != null) view.put("videoSpecs", model.videoSpecs());
        if (model.imageSpecs() != null) view.put("imageSpecs", model.imageSpecs());
        if ("PROMPT".equals(model.type())) view.put("imageInput", model.imageInput());
        else view.put("referenceImageSupported", catalog.referenceImageSupported(model));
        return view;
    }

    List<Map<String, Object>> providers() {
        return db.query("""
            select id, name, alias, vendor, channel from studio_provider_connection order by created_at desc, id
            """, this::providerRow).stream().map(this::providerView).toList();
    }

    @Transactional
    public Map<String, Object> createProvider(UUID actor, String name, String requestedAlias, String requestedChannel,
                                              String reason) {
        String label = text(name, 100, "请输入连接名称");
        String alias = text(requestedAlias, 48, "请选择已配置的供应商别名");
        String channel = choice(requestedChannel, Set.of("OFFICIAL"), "请选择官方渠道");
        String note = reason(reason);
        if (!catalog.configured(alias)) throw invalid("供应商别名未配置");
        catalog.lockForWrite();
        UUID id = UUID.randomUUID();
        int changed = db.update("""
            insert into studio_provider_connection (id, name, alias, channel) values (?, ?, ?, ?)
            on conflict (alias) do nothing
            """, id, label, alias, channel);
        if (changed == 0) throw conflict("PROVIDER_EXISTS", "该供应商别名已登记");
        audit(actor, "PROVIDER_CREATE", "provider", id, note, Map.of("alias", alias));
        return providerView(provider(id));
    }

    private Provider provider(UUID id) {
        return db.query("select id, name, alias, vendor, channel from studio_provider_connection where id = ?",
            this::providerRow, id).stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    private Provider providerRow(ResultSet row, int index) throws SQLException {
        return new Provider(row.getObject("id", UUID.class), row.getString("name"), row.getString("alias"),
            row.getString("vendor"), row.getString("channel"));
    }

    private Map<String, Object> providerView(Provider provider) {
        boolean enabled = catalog.configured(provider.alias());
        var connection = managed.find(provider.id());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", refs.encode("provider", provider.id())); view.put("name", provider.name());
        view.put("provider", provider.alias()); view.put("alias", provider.alias());
        view.put("vendor", provider.vendor()); view.put("channel", provider.channel());
        view.put("enabled", enabled); view.put("status", enabled ? "ACTIVE" : "SUSPENDED");
        String apiMode = connection.map(ManagedProviders.Connection::apiMode).orElse("ARK");
        view.put("apiMode", apiMode);
        view.put("supportedTypes", MediaProviderRules.mediaTypes(apiMode));
        return view;
    }

    List<Map<String, Object>> policies() {
        return db.query(POLICIES + "order by p.created_at desc, p.id", this::policyView);
    }

    @Transactional
    public Map<String, Object> createPolicy(UUID actor, String name, String requestedSubjectType, String subject,
                                            String requestedTier, String requestedEffect, String reason) {
        String label = text(name, 100, "请输入权限规则名称");
        String type = choice(requestedSubjectType, Set.of("USER", "TASK", "GROUP"), "请选择权限对象类型");
        String level = tier(requestedTier);
        String effect = choice(requestedEffect, Set.of("ALLOW", "DENY"), "请选择允许或拒绝");
        String note = reason(reason);
        catalog.lockForWrite();
        UUID account = "USER".equals(type) ? account(email(subject)) : null;
        String selector = switch (type) {
            case "USER" -> "";
            case "TASK" -> choice(subject, Set.of("IMAGE", "VIDEO", "PROMPT"), "任务类型无效");
            default -> "ALL_USERS".equals(clean(subject)) ? "ALL_USERS" : plan(subject);
        };
        UUID id = UUID.randomUUID();
        db.update("""
            insert into studio_model_access_policy (id, name, subject_type, subject_account_id, subject_selector, tier, effect)
            values (?, ?, ?, ?, ?, ?, ?)
            """, id, label, type, account, selector, level, effect);
        audit(actor, "POLICY_CREATE", "policy", id, note, Map.of("subjectType", type, "tier", level, "effect", effect));
        return policy(id);
    }

    @Transactional
    public Map<String, Object> suspendPolicy(UUID actor, String reference, String reason) {
        String note = reason(reason);
        UUID id = refs.decode("policy", reference);
        catalog.lockForWrite();
        int changed = db.update("update studio_model_access_policy set enabled = false where id = ? and enabled", id);
        if (changed == 1) audit(actor, "POLICY_SUSPEND", "policy", id, note, Map.of());
        return policy(id);
    }

    private Map<String, Object> policy(UUID id) {
        return db.query(POLICIES + "where p.id = ?", this::policyView, id).stream().findFirst()
            .orElseThrow(ReleaseInput::missing);
    }

    private Map<String, Object> policyView(ResultSet row, int index) throws SQLException {
        boolean enabled = row.getBoolean("enabled");
        return Map.of("id", refs.encode("policy", row.getObject("id", UUID.class)), "name", row.getString("name"),
            "subjectType", row.getString("subject_type"), "subject", row.getString("subject"), "tier", row.getString("tier"),
            "effect", row.getString("effect"), "status", enabled ? "ACTIVE" : "SUSPENDED", "enabled", enabled);
    }

    @Transactional
    public Map<String, Object> adjustWallet(UUID actor, String requestedEmail, JsonNode requestedCredits, String requestedPlan,
                                            String reason, String requestKey) {
        String canonical = email(requestedEmail);
        String plan = requestedPlan == null || requestedPlan.isBlank() ? null : ReleaseInput.plan(requestedPlan);
        String note = reason(reason);
        BigDecimal credits = requestedCredits == null || requestedCredits.isNull() ? null
            : ReleaseAmount.input(requestedCredits, ReleaseAmount.MIN_PAID, ReleaseAmount.MAX_BALANCE,
                "增加余额须为正数，最多保留两位小数");
        if (credits == null && plan == null) throw invalid("请输入增加的余额或选择账户等级");
        UUID key = id(requestKey);
        UUID account = account(canonical);
        UUID adjustment = UUID.randomUUID();
        int created = db.update("""
            insert into studio_wallet_adjustment (id, account_id, actor_id, idempotency_key, credits, plan, reason, response)
            values (?, ?, ?, ?, ?, ?, ?, '{}'::jsonb) on conflict (actor_id, idempotency_key) do nothing
            """, adjustment, account, actor, key, credits, plan, note);
        if (created == 0) return adjustmentReplay(actor, key, account, credits, plan, note);
        Wallet previous = db.queryForObject("select plan, credits, held from studio_wallet where account_id = ? for update",
            (row, index) -> new Wallet(row.getString(1), row.getBigDecimal(2), row.getBigDecimal(3)), account);
        BigDecimal granted = credits == null ? BigDecimal.ZERO : credits;
        if (granted.signum() > 0 && Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from studio_billing_order
                where account_id=? and kind='ENTERPRISE_OPEN' and status='PENDING')
            """,Boolean.class,account))) {
            throw conflict("BILLING_ORDER_PENDING","企业开通订单处理期间暂不能增加旧账户积分");
        }
        BigDecimal balance = previous.credits().add(granted);
        if (balance.compareTo(ReleaseAmount.MAX_BALANCE) > 0) {
            throw invalid("充值后余额超出账户限额");
        }
        String nextPlan = plan == null ? previous.plan() : plan;
        db.update("update studio_wallet set plan = ?, credits = ? where account_id = ?", nextPlan, balance, account);
        if (!nextPlan.equals(previous.plan())) {
            ReleaseNotificationEvents.membershipChanged(db, account, adjustment, previous.plan(), nextPlan);
        }
        if (granted.signum() > 0) {
            db.update("""
                insert into studio_wallet_ledger (account_id, adjustment_id, operation, amount) values (?, ?, 'GRANT', ?)
                """, account, adjustment, granted);
            ReleaseNotificationEvents.pointsGranted(db, account, adjustment, granted);
        }
        BigDecimal available = balance.subtract(previous.held());
        Map<String, Object> response = Map.of("accountId", refs.encode("account", account), "plan", nextPlan,
            "credits", balance, "held", previous.held(), "available", available, "availableBalance", ReleaseAmount.text(available));
        db.update("update studio_wallet_adjustment set response = cast(? as jsonb) where id = ?", json.encode(response), adjustment);
        audit(actor, "WALLET_ADJUST", "account", account, note,
            Map.of("previousPlan", previous.plan(), "plan", nextPlan, "grantedCredits", granted));
        return response;
    }

    private Map<String, Object> adjustmentReplay(UUID actor, UUID key, UUID account, BigDecimal credits, String plan, String reason) {
        Adjustment prior = db.queryForObject("""
            select account_id, credits, plan, reason, response from studio_wallet_adjustment
            where actor_id = ? and idempotency_key = ?
            """, (row, index) -> new Adjustment(row.getObject("account_id", UUID.class), row.getBigDecimal("credits"),
                row.getString("plan"), row.getString("reason"), row.getString("response")), actor, key);
        boolean sameAmount = credits == null ? prior.credits() == null : prior.credits() != null && credits.compareTo(prior.credits()) == 0;
        if (!prior.account().equals(account) || !sameAmount
                || !Objects.equals(prior.plan(), plan) || !prior.reason().equals(reason)) {
            throw conflict("IDEMPOTENCY_CONFLICT", "此调整标识已使用");
        }
        Map<String, Object> response = json.decode(prior.response(), DOCUMENT);
        response.computeIfAbsent("availableBalance",
            ignored -> ReleaseAmount.text(ReleaseAmount.exact(response.get("available"))));
        return response;
    }

    private UUID account(String email) {
        return db.query("select id from studio_account where email = ? and enabled",
            (row, index) -> row.getObject(1, UUID.class), email).stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    List<Map<String, Object>> auditLog() {
        return db.query("""
            select l.id, a.email, l.action, l.target_id, l.target_kind, l.reason, l.details, l.created_at
            from studio_admin_audit l join studio_admin_account a on a.id = l.actor_id
            order by l.created_at desc, l.id limit 100
            """, (row, index) -> Map.<String, Object>of("id", refs.encode("audit", row.getObject("id", UUID.class)),
                "actor", row.getString("email"), "action", row.getString("action"),
                "target", refs.encode(row.getString("target_kind"), row.getObject("target_id", UUID.class)),
                "reason", row.getString("reason"), "details", json.decode(row.getString("details"), DOCUMENT),
                "createdAt", row.getObject("created_at", OffsetDateTime.class)));
    }

    void audit(UUID actor, String action, String targetKind, UUID target, String reason, Map<String, Object> details) {
        db.update("""
            insert into studio_admin_audit (id, actor_id, action, target_id, target_kind, reason, details)
            values (?, ?, ?, ?, ?, ?, cast(? as jsonb))
            """, UUID.randomUUID(), actor, action, target, targetKind, reason, json.encode(details));
    }
}
