package com.guangxu.studio.release.core;

import static com.guangxu.studio.release.core.ReleaseInput.*;

import com.guangxu.studio.ApiException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.guangxu.studio.release.provider.AspectRatioPolicy;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("release")
public class ReleaseCatalog {
    private static final String MODEL = """
        select m.*, p.alias, p.api_mode as provider_api_mode
        from studio_model_revision m join studio_provider_connection p on p.id = m.provider_id
        """;
    private static final List<String> STANDARD_MODES = List.of(ECONOMY);
    private static final List<String> ADVANCED_MODES = List.of(HIGH_SPEED, ECONOMY);
    private static final TypeReference<List<VideoSpec>> VIDEO_SPECS = new TypeReference<>() {};
    private static final TypeReference<List<ImageSpec>> IMAGE_SPECS = new TypeReference<>() {};
    private static final TypeReference<List<String>> RATIO_OPTIONS = new TypeReference<>() {};

    record GenerationAccess(String tier, String defaultMode, String preferredMode, List<String> allowedModes,
                            List<String> availableModes) {
        String selectedMode() {
            return preferredMode == null ? defaultMode : preferredMode;
        }
    }

    record VideoSpec(String quality, int duration, boolean supported, boolean enabled, BigDecimal points) {
        boolean available() {
            return supported && enabled && points != null;
        }
    }

    record ImageSpec(String quality, boolean supported, boolean enabled, BigDecimal points) {
        boolean available() {
            return supported && enabled && points != null;
        }
    }

    public record Model(UUID id, UUID createdBy, UUID providerId, String providerAlias, String providerModel, String name, String tier,
                 String type, String mode, BigDecimal cost, String ratio, String quality, Integer duration, String status,
                 int version, int priority, int providerVersion, boolean imageInput, boolean imageLocalEdit,
                 List<VideoSpec> videoSpecs, List<ImageSpec> imageSpecs, List<String> ratioOptions, String providerApiMode) {
        boolean published() {
            return "PUBLISHED".equals(status);
        }

        boolean hasOpenSpecs() {
            return (videoSpecs == null || videoSpecs.stream().anyMatch(VideoSpec::available))
                && (imageSpecs == null || imageSpecs.stream().anyMatch(ImageSpec::available));
        }

        List<String> ratios() {
            if ("PROMPT".equals(type)) return List.of(ratio);
            var defaultsFirst = new ArrayList<>(AspectRatioPolicy.standardRatios(type));
            if (defaultsFirst.remove(ratio)) defaultsFirst.addFirst(ratio);
            return List.copyOf(defaultsFirst);
        }

        boolean supportsRatio(Object value) {
            return value instanceof String requested && AspectRatioPolicy.standardRatios(type).contains(requested);
        }

        boolean supportsTaskRatio(Map<String, Object> params, boolean adaptAspectRatio) {
            Object requested = params.get("ratio");
            if (adaptAspectRatio) return supportsRatio(requested);
            return ratioOptions == null || (requested instanceof String legacy && ratioOptions.contains(legacy));
        }

        BigDecimal videoPoints(Object quality, Object duration) {
            if (videoSpecs == null) {
                return this.quality.equals(quality) && this.duration != null && this.duration.equals(duration) ? cost : null;
            }
            return videoSpecs.stream()
                .filter(spec -> spec.available() && spec.quality().equals(quality) && Integer.valueOf(spec.duration()).equals(duration))
                .map(VideoSpec::points).findFirst().orElse(null);
        }

        boolean supportsVideoSpec(Object quality, Object duration) {
            return videoPoints(quality, duration) != null;
        }

        List<MediaProviderRules.VideoCombination> videoCombinations() {
            if (videoSpecs == null) return List.of(new MediaProviderRules.VideoCombination(quality, duration));
            return videoSpecs.stream().filter(VideoSpec::available)
                .map(spec -> new MediaProviderRules.VideoCombination(spec.quality(), spec.duration())).toList();
        }

        BigDecimal imagePoints(Object quality) {
            return imageSpecs.stream()
                .filter(spec -> spec.available() && spec.quality().equals(quality))
                .map(ImageSpec::points).findFirst().orElse(null);
        }

        BigDecimal pointsFor(Map<String, Object> params) {
            if ("VIDEO".equals(type)) return videoPoints(params.get("quality"), params.get("duration"));
            if (imageSpecs != null) return imagePoints(params.get("quality"));
            return cost;
        }

        Map<String, Object> view() {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", id);
            view.put("modelId", id);
            view.put("name", name);
            view.put("tier", tier);
            view.put("type", type);
            view.put("mode", mode);
            view.put("cost", cost);
            view.put("pricing", cost);
            view.put("status", status);
            view.put("enabled", published());
            view.put("priority", priority);
            Map<String, Object> specs = new LinkedHashMap<>();
            specs.put("ratios", ratios());
            specs.put("quantities", List.of(1));
            if (!"PROMPT".equals(type)) {
                specs.put("nativeRatios", AspectRatioPolicy.nativeRatios(type, providerApiMode, providerModel));
            }
            if ("VIDEO".equals(type)) {
                var combinations = videoCombinations();
                specs.put("qualities", combinations.stream().map(MediaProviderRules.VideoCombination::quality).distinct().toList());
                specs.put("durations", combinations.stream().map(MediaProviderRules.VideoCombination::duration).distinct().sorted().toList());
                specs.put("combinations", combinations);
                if (supportsVideoSpec(quality, duration)) specs.put("defaults", new MediaProviderRules.VideoCombination(quality, duration));
                if (videoSpecs != null) {
                    specs.put("videoOptions", videoSpecs.stream().filter(VideoSpec::available).map(spec -> Map.of("quality", spec.quality(),
                        "duration", spec.duration(), "points", spec.points())).toList());
                }
            } else if (imageSpecs != null) {
                List<ImageSpec> available = imageSpecs.stream().filter(ImageSpec::available).toList();
                specs.put("qualities", available.stream().map(ImageSpec::quality).toList());
                specs.put("durations", List.of());
                specs.put("imageOptions", available.stream().map(spec -> Map.of("quality", spec.quality(), "points", spec.points())).toList());
            } else {
                specs.put("qualities", List.of(quality));
                specs.put("durations", duration == null ? List.of() : List.of(duration));
            }
            view.put("specs", specs);
            return view;
        }
    }

    private final JdbcTemplate db;
    private final Set<String> aliases;
    private final ManagedProviders providers;
    private final ReleaseJson json;
    ReleaseCatalog(JdbcTemplate db, @Value("${studio.release.provider-aliases:}") String configuredAliases, ManagedProviders providers,
                   ReleaseJson json) {
        this.db = db;
        this.providers = providers;
        this.json = json;
        this.aliases = Arrays.stream(configuredAliases.split(",")).map(String::strip).filter(s -> !s.isEmpty())
            .collect(Collectors.toUnmodifiableSet());
        if (aliases.stream().anyMatch(alias -> !alias.matches("[a-z][a-z0-9-]{0,47}"))) {
            throw new IllegalStateException("STUDIO_PROVIDER_ALIASES contains an invalid alias");
        }
    }

    List<String> aliases() {
        TreeSet<String> result = new TreeSet<>(aliases);
        db.query("select alias from studio_provider_connection where api_mode is not null", (row, index) -> row.getString(1))
            .stream().filter(this::configured).forEach(result::add);
        return List.copyOf(result);
    }

    boolean configured(String alias) {
        var managed = providers.byAlias(alias);
        return managed.isPresent() ? providers.configured(managed.get().id()) : aliases.contains(alias);
    }

    public void lockForRead() {
        db.queryForObject("select singleton from studio_catalog_control where singleton for share", Boolean.class);
    }

    void lockForWrite() {
        db.queryForObject("select singleton from studio_catalog_control where singleton for update", Boolean.class);
    }

    @Transactional
    public List<Map<String, Object>> publicModels(String requestedType, String requestedMode, UUID user) {
        String type = type(requestedType);
        lockForRead();
        GenerationAccess access = generationAccess(user);
        String mode = requestedMode == null ? access.selectedMode() : mode(requestedMode);
        if (!access.allowedModes().contains(mode)) return List.of();
        return db.query(MODEL + "where m.type = ? and m.mode = ? and m.status = 'PUBLISHED' and not m.image_local_edit order by m.cost, m.id",
                this::model, type, mode)
            .stream().filter(model -> model.hasOpenSpecs() && available(model, user, access.tier()))
            .map(model -> {
                Map<String, Object> view = model.view();
                view.put("referenceImageSupported", referenceImageSupported(model));
                return view;
            }).toList();
    }

    record LocalEditModels(String mode, boolean modelLocked, List<Map<String, Object>> items) {}

    @Transactional
    public LocalEditModels localEditModels(UUID user, String requestedMode, UUID originModel, String originQuality) {
        lockForRead();
        GenerationAccess access = generationAccess(user);
        String selected = requestedMode == null ? access.selectedMode() : mode(requestedMode);
        boolean locked = originModel != null;
        if (!access.allowedModes().contains(selected)) return new LocalEditModels(selected, locked, List.of());
        List<Map<String, Object>> items = db.query(MODEL + """
            where m.type = 'IMAGE' and not m.image_local_edit and m.mode = ? and m.status = 'PUBLISHED'
              and (cast(? as uuid) is null or m.id = ?) order by m.cost, m.id
            """, this::model, selected, originModel, originModel).stream()
            .filter(model -> model.hasOpenSpecs() && available(model, user, access.tier()) && referenceImageSupported(model))
            .<Map<String, Object>>mapMulti((model, views) -> {
                BigDecimal points = model.imageSpecs() == null ? model.cost()
                    : model.imagePoints(originQuality == null ? model.quality() : originQuality);
                if (points != null) views.accept(Map.of("id", model.id(), "name", model.name(), "tier", model.tier(),
                    "mode", model.mode(), "points", points));
            }).toList();
        return new LocalEditModels(selected, locked, items);
    }

    @Transactional
    public LocalEditModels videoEditModels(UUID user, String sourceMode, ReleaseJobs.Task source) {
        lockForRead();
        GenerationAccess access = generationAccess(user);
        String selected = access.allowedModes().contains(sourceMode) ? sourceMode : access.selectedMode();
        List<Model> candidates = db.query(MODEL + """
            where m.type = 'VIDEO' and m.status = 'PUBLISHED' and not m.image_local_edit order by m.cost, m.id
            """, this::model).stream()
            .filter(model -> access.allowedModes().contains(model.mode()) && model.hasOpenSpecs()
                && available(model, user, access.tier())
                && referenceImageSupported(model))
            .filter(model -> model.pointsFor(ReleaseJobs.standaloneVideoEditParams(model, source)) != null).toList();
        String preferred = selected;
        if (candidates.stream().noneMatch(model -> model.mode().equals(preferred))) {
            selected = candidates.stream().map(Model::mode).findFirst().orElse(selected);
        }
        List<Map<String, Object>> items = candidates.stream().map(model -> {
            Map<String, Object> item = model.view();
            item.put("mode", model.mode());
            return item;
        }).toList();
        return new LocalEditModels(selected, false, items);
    }

    GenerationAccess generationAccess(UUID user) {
        if (user == null) return generationAccess("FREE", null);
        return db.query("""
                select studio_billing_plan(w.account_id, w.plan) as plan, w.preferred_generation_mode
                from studio_wallet w join studio_account a on a.id = w.account_id
                where a.enabled and w.account_id = ?
                """, (row, index) -> generationAccess(row.getString(1), row.getString(2)), user)
            .stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    @Transactional
    public GenerationAccess setGenerationMode(UUID user, String requestedMode) {
        String mode = mode(requestedMode);
        String plan = db.query("""
                select studio_billing_plan(w.account_id, w.plan) from studio_wallet w join studio_account a on a.id = w.account_id
                where a.enabled and w.account_id = ? for update of w
                """, (row, index) -> row.getString(1), user)
            .stream().findFirst().orElseThrow(ReleaseInput::missing);
        requireMode(plan, mode);
        db.update("update studio_wallet set preferred_generation_mode = ? where account_id = ?", mode, user);
        return generationAccess(plan, mode);
    }

    private static GenerationAccess generationAccess(String plan, String preferredMode) {
        List<String> modes = allowedModes(plan);
        String permittedPreference = preferredMode != null && modes.contains(preferredMode) ? preferredMode : null;
        return new GenerationAccess(plan, ECONOMY, permittedPreference, modes, modes);
    }

    private static List<String> allowedModes(String plan) {
        return rank(plan) >= rank("PRO") ? ADVANCED_MODES : STANDARD_MODES;
    }

    static void requireMode(String plan, String mode) {
        if (allowedModes(plan).contains(mode)) return;
        throw new ApiException(403, "MODE_NOT_ALLOWED", "高速模式仅对专业和旗舰账户开放");
    }

    List<Model> adminModels() {
        return db.query(MODEL + "where m.status <> 'DELETED' order by m.created_at desc, m.id", this::model);
    }

    Model get(UUID id) {
        return db.query(MODEL + "where m.id = ?", this::model, id).stream().findFirst().orElseThrow(ReleaseInput::missing);
    }

    boolean available(Model model, UUID user, String plan) {
        var connection = providers.find(model.providerId());
        return model.published() && configured(model.providerAlias()) && allowed(model, user, plan)
            && (connection.isEmpty() || model.providerVersion() == connection.get().routeVersion());
    }

    public boolean referenceImageSupported(Model model) {
        String apiMode = model.providerApiMode();
        if (!MediaProviderRules.supportsReferenceImage(apiMode, model.providerModel(), model.type())) return false;
        return providers.find(model.providerId()).filter(connection ->
            MediaProviderRules.fixedBase(apiMode).equals(connection.baseUrl())).isPresent();
    }

    @Transactional(readOnly = true)
    public List<Model> promptCandidates(UUID account) {
        return promptCandidates(account, false);
    }

    @Transactional(readOnly = true)
    public List<Model> visionPromptCandidates(UUID account) {
        return promptCandidates(account, true);
    }

    private List<Model> promptCandidates(UUID account, boolean needsImage) {
        String plan = plan(account);
        if (account == null || plan == null) return List.of();
        return db.query(MODEL + """
            where m.type = 'PROMPT' and m.status = 'PUBLISHED'
              and (not ? or (m.image_input and p.api_mode = 'OPENAI_COMPATIBLE'))
            order by case m.tier when 'FLAGSHIP' then 3 when 'PRO' then 2 else 1 end desc, m.priority, m.id
            """, this::model, needsImage).stream().filter(model -> available(model, account, plan)).toList();
    }

    public boolean hasPromptConfiguration() {
        return Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from studio_model_revision where type = 'PROMPT')", Boolean.class));
    }

    String plan(UUID account) {
        if (account == null) return "FREE";
        return db.query("""
                select studio_billing_plan(w.account_id, w.plan) from studio_wallet w join studio_account a on a.id = w.account_id
                where a.enabled and w.account_id = ?
                """, (row, index) -> row.getString(1), account)
            .stream().findFirst().orElse(null);
    }

    private boolean allowed(Model model, UUID user, String plan) {
        if (user == null || plan == null) return false;
        int modelTier = rank(model.tier());
        if (modelTier == 0 || modelTier > Math.max(rank(plan), rank("BASIC"))) return false;
        if (!"PROMPT".equals(model.type()) && !allowedModes(plan).contains(model.mode())) return false;
        List<String> decisions = db.query("""
            select effect from studio_model_access_policy
            where enabled and tier = ?
              and ((subject_type = 'GROUP' and subject_selector in ('ALL_USERS', ?))
                or (subject_type = 'TASK' and subject_selector = ?)
                or (subject_type = 'USER' and subject_account_id = ?))
            """, (row, index) -> row.getString(1), model.tier(), plan, model.type(), user);
        return decisions.contains("ALLOW") && !decisions.contains("DENY");
    }

    public static int rank(String tier) {
        return switch (tier == null ? "" : tier) { case "BASIC" -> 1; case "PRO" -> 2; case "FLAGSHIP" -> 3; default -> 0; };
    }

    private Model model(ResultSet row, int index) throws SQLException {
        String videoSpecs = row.getString("video_specs");
        String imageSpecs = row.getString("image_specs");
        String ratioOptions = row.getString("ratio_options");
        return new Model(row.getObject("id", UUID.class), row.getObject("created_by", UUID.class),
            row.getObject("provider_id", UUID.class), row.getString("alias"),
            row.getString("provider_model"), row.getString("name"), row.getString("tier"), row.getString("type"),
            row.getString("mode"), row.getBigDecimal("cost"), row.getString("ratio"), row.getString("quality"),
            row.getObject("duration", Integer.class), row.getString("status"), row.getInt("version"),
            row.getInt("priority"), row.getInt("provider_version"), row.getBoolean("image_input"), row.getBoolean("image_local_edit"),
            videoSpecs == null ? null : json.decode(videoSpecs, VIDEO_SPECS),
            imageSpecs == null ? null : json.decode(imageSpecs, IMAGE_SPECS),
            ratioOptions == null ? null : List.copyOf(json.decode(ratioOptions, RATIO_OPTIONS)), row.getString("provider_api_mode"));
    }
}
