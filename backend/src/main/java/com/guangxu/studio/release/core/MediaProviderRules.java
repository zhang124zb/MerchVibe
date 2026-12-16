package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Advertised media capabilities reflect the upstream request handled by each adapter. */
public final class MediaProviderRules {
    private static final String IMAGE = "IMAGE";
    private static final String VIDEO = "VIDEO";
    private static final String PROMPT = "PROMPT";
    private static final List<String> QWEN_IMAGE_RATIOS = List.of("1:1", "3:2", "2:3", "4:3", "3:4", "5:4", "4:5", "16:9", "9:16", "21:9", "9:21");
    private static final List<String> ARK_VIDEO_RATIOS = List.of("adaptive", "1:1", "16:9", "9:16", "4:3", "3:4", "21:9");
    private static final List<String> FIXED_VIDEO_RATIOS = List.of("16:9", "9:16", "1:1", "4:3", "3:4", "21:9");
    private static final List<String> VIDEO_HD = List.of("480P", "720P", "1080P");
    private static final List<String> VIDEO_HD_SMALL = List.of("480P", "720P");
    private static final List<Integer> STANDARD_DURATIONS = List.of(5, 10, 15, 20, 25, 30);
    private static final List<Integer> SHORT_DURATIONS = List.of(5, 10, 15);
    private static final List<Integer> WAN_DURATIONS = IntStream.rangeClosed(2, 30).boxed().toList();
    private static final List<String> QWEN_BASIC_IMAGES = List.of("qwen-image-3.0-pro", "qwen-image-2.0-pro", "qwen-image-2.0",
            "wan2.7-image", "wan2.7-image-pro");
    private static final List<String> QWEN_METERED_IMAGES = List.of("qwen-image-3.0-pro", "qwen-image-3.0",
            "qwen-image-2.0-pro", "qwen-image-2.0-pro-2026-03-03", "qwen-image-2.0", "qwen-image-2.0-2026-03-03",
            "wan2.7-image", "wan2.7-image-pro", "z-image-turbo");

    private static final List<Mode> MODES = List.of(
            new Mode("OPENAI_COMPATIBLE", "OpenAI 兼容", "https://api.deepseek.com", false, true,
                    List.of(IMAGE, PROMPT), List.of(), List.of()),
            new Mode("ARK", "火山方舟按量", "https://ark.cn-beijing.volces.com/api/v3", false, true,
                    List.of(IMAGE, VIDEO, PROMPT), List.of("doubao-seedream-5-0-260128", "doubao-seedream-5-0-lite-260128",
                            "doubao-seedream-4-5-251128", "doubao-seedream-4-0-250828"),
                    List.of("doubao-seedance-2-0-260128", "doubao-seedance-2-0-fast-260128", "doubao-seedance-2-0-mini-260615")),
            new Mode("ARK_AGENT_PLAN", "火山方舟 Agent Plan", "https://ark.cn-beijing.volces.com/api/plan/v3", true, false,
                    List.of(IMAGE, VIDEO), List.of("doubao-seedream-5.0-pro"), List.of("doubao-seedance-2.0-mini", "doubao-seedance-2.0")),
            new Mode("QWEN_METERED", "千问按量", "https://maas.qianwenaiapi.com", true, true,
                    List.of(IMAGE, VIDEO), QWEN_METERED_IMAGES, List.of("wan3.0-video", "happyhorse-1.0-t2v", "happyhorse-1.1-t2v")),
            new Mode("TOKEN_PLAN", "千问 Token Plan", "https://token-plan.maas.qianwenaiapi.com", true, true,
                    List.of(IMAGE, VIDEO), QWEN_BASIC_IMAGES, List.of("wan3.0-video", "happyhorse-1.1-t2v")),
            new Mode("MINIMAX", "MiniMax / 海螺", "https://api.minimax.cn", true, true,
                    List.of(IMAGE, VIDEO), List.of("image-01", "image-01-live"),
                    List.of("MiniMax-Hailuo-2.3", "MiniMax-Hailuo-02", "T2V-01-Director", "T2V-01")),
            new Mode("KLING", "可灵", "https://api-beijing.klingai.com", true, false,
                    List.of(VIDEO), List.of(), List.of("kling-v2-6", "kling-v1-6")),
            new Mode("ZHIPU_IMAGE", "智谱图像", "https://open.bigmodel.cn/api/paas/v4", true, false,
                    List.of(IMAGE), List.of("glm-image", "cogview-4-250304", "cogview-4", "cogview-3-flash"), List.of()),
            new Mode("OPENROUTER_MEDIA", "OpenRouter 媒体", "https://openrouter.ai/api/v1", true, false,
                    List.of(IMAGE, VIDEO), List.of("bytedance-seed/seedream-5-0-pro"), List.of("bytedance/seedance-2.5")),
            new Mode("TOKENDANCE_ARK", "TokenDance 图像", "https://tokendance.space/gateway/ark/v3", true, false,
                    List.of(IMAGE), List.of("seedream-5.0-lite", "seedream-5.0-pro"), List.of()),
            new Mode("TOKENDANCE_MINIMAX", "TokenDance H3 视频", "https://tokendance.space/gateway/minimax", true, false,
                    List.of(VIDEO), List.of(), List.of("minimax-h3", "minimax-h3-max"))
    );

    private record Mode(String apiMode, String label, String defaultBaseUrl, boolean fixed, boolean connectionTestSupported,
                        List<String> supportedTypes, List<String> images, List<String> videos) {}

    public record ModeOption(String apiMode, String label, String defaultBaseUrl, boolean baseUrlFixed,
                             List<String> supportedTypes, boolean connectionTestSupported, List<ModelOption> models) {}
    public record ModelOption(String id, String type, List<String> imageQualities, List<VideoCombination> videoCombinations) {}
    public record VideoCombination(String quality, int duration) {}
    public record ModelCapabilities(List<String> imageQualities, List<VideoCombination> videoCombinations, List<String> nativeRatios) {}

    private MediaProviderRules() {}

    static Set<String> apiModes() {
        return MODES.stream().map(Mode::apiMode).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    static List<ModeOption> modeOptions() {
        return MODES.stream().map(mode -> new ModeOption(mode.apiMode, mode.label, mode.defaultBaseUrl, mode.fixed,
                mode.supportedTypes, mode.connectionTestSupported,
                java.util.stream.Stream.concat(
                    mode.images.stream().map(id -> modelOption(mode.apiMode, id, IMAGE)),
                    mode.videos.stream().map(id -> modelOption(mode.apiMode, id, VIDEO))).toList())).toList();
    }

    private static ModelOption modelOption(String apiMode, String id, String type) {
        var capabilities = modelCapabilities(apiMode, id, type);
        return new ModelOption(id, type, capabilities.imageQualities(), capabilities.videoCombinations());
    }

    public static List<String> mediaTypes(String apiMode) {
        return mode(apiMode).supportedTypes;
    }

    static boolean connectionTestSupported(String apiMode) {
        return mode(apiMode).connectionTestSupported;
    }

    static String connectionTestPath(String apiMode, String configuredPath) {
        return "MINIMAX".equals(apiMode) ? "/v1/models" : configuredPath;
    }

    static String channel(String apiMode) {
        return Set.of("OPENROUTER_MEDIA", "TOKENDANCE_ARK", "TOKENDANCE_MINIMAX").contains(apiMode) ? "AGGREGATOR" : "OFFICIAL";
    }

    public static String fixedBase(String apiMode) {
        Mode mode = mode(apiMode);
        return mode.fixed ? mode.defaultBaseUrl : null;
    }

    static String defaultBase(String apiMode) {
        return mode(apiMode).defaultBaseUrl;
    }

    private static Mode mode(String apiMode) {
        String key = apiMode == null ? "ARK" : apiMode;
        return MODES.stream().filter(item -> item.apiMode.equals(key)).findFirst().orElseThrow();
    }

    public static boolean isQwenMedia(String apiMode) {
        return "QWEN_METERED".equals(apiMode) || "TOKEN_PLAN".equals(apiMode);
    }

    public static boolean isArkMedia(String apiMode) {
        return apiMode == null || "ARK".equals(apiMode) || "ARK_AGENT_PLAN".equals(apiMode) || "TOKENDANCE_ARK".equals(apiMode);
    }

    public static boolean isMiniMaxMedia(String apiMode) {
        return "MINIMAX".equals(apiMode) || "TOKENDANCE_MINIMAX".equals(apiMode);
    }

    static boolean acceptsMediaModel(String apiMode, String model, String type) {
        Mode mode = mode(apiMode);
        if (!mode.supportedTypes.contains(type)) return false;
        if (PROMPT.equals(type) || "OPENAI_COMPATIBLE".equals(mode.apiMode)) return true;
        if ("ARK".equals(mode.apiMode)) {
            String prefix = VIDEO.equals(type) ? "doubao-seedance-" : "doubao-seedream-";
            return model.matches("(?:ep-|" + prefix + ")[a-z0-9][a-z0-9-]*");
        }
        return (VIDEO.equals(type) ? mode.videos : mode.images).contains(model);
    }

    public static boolean supportsReferenceImage(String apiMode, String model, String type) {
        return IMAGE.equals(type) ? supportsImageEdit(apiMode, model) : VIDEO.equals(type) && supportsVideoEdit(apiMode, model);
    }

    public static boolean supportsImageEdit(String apiMode, String model) {
        return isQwenMedia(apiMode) && "qwen-image-3.0-pro".equals(model);
    }

    public static boolean supportsVideoEdit(String apiMode, String model) {
        return isQwenMedia(apiMode) && "wan3.0-video".equals(model);
    }

    public static boolean validCredential(String apiMode, String apiKey) {
        if (apiKey == null || !apiKey.matches("[!-~]{8,8191}")) return false;
        if ("QWEN_METERED".equals(apiMode)) return apiKey.startsWith("sk-") && !apiKey.startsWith("sk-sp-");
        if ("TOKEN_PLAN".equals(apiMode)) return apiKey.startsWith("sk-sp-");
        if ("KLING".equals(apiMode)) return apiKey.matches("[A-Za-z0-9._-]{6,256}:[A-Za-z0-9._~+/#=*-]{8,256}");
        return true;
    }

    public static ModelCapabilities modelCapabilities(String apiMode, String model, String type) {
        return new ModelCapabilities(IMAGE.equals(type) ? imageQualities(apiMode, model) : List.of(),
                VIDEO.equals(type) ? videoCombinations(apiMode, model) : List.of(), nativeRatios(apiMode, model, type));
    }

    private static List<String> imageQualities(String apiMode, String model) {
        if ("z-image-turbo".equals(model)) return List.of("1K");
        if (isQwenMedia(apiMode)) return List.of("1K", "2K", "4K");
        if (isArkMedia(apiMode)) return List.of("2K");
        return "OPENROUTER_MEDIA".equals(apiMode) ? List.of("1K", "2K") : List.of("1K");
    }

    static List<VideoCombination> videoCombinations(String apiMode, String model) {
        if (isQwenMedia(apiMode)) {
            return "wan3.0-video".equals(model) ? combine(VIDEO_HD, WAN_DURATIONS)
                    : combine(List.of("720P", "1080P"), SHORT_DURATIONS);
        }
        if (isArkMedia(apiMode)) {
            if (model.startsWith("doubao-seedance-2-0-") || model.startsWith("doubao-seedance-2.0")) {
                return combine(model.contains("-fast") || model.contains("-mini") ? VIDEO_HD_SMALL : VIDEO_HD, SHORT_DURATIONS);
            }
            return combine(VIDEO_HD, STANDARD_DURATIONS);
        }
        return switch (apiMode) {
            case "MINIMAX" -> model.startsWith("MiniMax-Hailuo-") ? List.of(new VideoCombination("768P", 6),
                    new VideoCombination("768P", 10), new VideoCombination("1080P", 6)) : List.of(new VideoCombination("720P", 6));
            case "KLING" -> combine("kling-v2-6".equals(model) ? List.of("1080P") : List.of("720P", "1080P"), List.of(5, 10));
            case "OPENROUTER_MEDIA" -> combine(VIDEO_HD_SMALL, STANDARD_DURATIONS);
            case "TOKENDANCE_MINIMAX" -> List.of(new VideoCombination("768P", 6));
            default -> List.of();
        };
    }

    private static List<VideoCombination> combine(List<String> qualities, List<Integer> durations) {
        return qualities.stream().flatMap(quality -> durations.stream().map(duration -> new VideoCombination(quality, duration))).toList();
    }

    static boolean providerSupportsVideoSpec(String apiMode, String model, String quality, int duration, boolean legacy) {
        if (!legacy || (!isArkMedia(apiMode) && !(isQwenMedia(apiMode) && "wan3.0-video".equals(model)))) {
            return videoCombinations(apiMode, model).contains(new VideoCombination(quality, duration));
        }
        return duration >= 4 && duration <= 12 && videoCombinations(apiMode, model).stream().anyMatch(spec -> spec.quality().equals(quality));
    }

    static ApiException videoSpecNotSupported(String reason, List<VideoCombination> combinations) {
        var byQuality = combinations.stream().collect(Collectors.groupingBy(VideoCombination::quality,
            LinkedHashMap::new, Collectors.mapping(VideoCombination::duration, Collectors.toList())));
        String available = byQuality.entrySet().stream()
            .map(entry -> entry.getKey() + " / " + entry.getValue().stream().sorted().map(String::valueOf)
                .collect(Collectors.joining("、")) + " 秒")
            .collect(Collectors.joining("；"));
        return new ApiException(400, "MODEL_SPEC_NOT_SUPPORTED",
            reason + (available.isEmpty() ? "。暂无可用组合" : "。可用组合：" + available));
    }

    public static List<String> nativeRatios(String apiMode, String model, String type) {
        if (isQwenMedia(apiMode)) {
            return IMAGE.equals(type) ? QWEN_IMAGE_RATIOS : "wan3.0-video".equals(model) ? ARK_VIDEO_RATIOS : FIXED_VIDEO_RATIOS;
        }
        if (isArkMedia(apiMode)) return IMAGE.equals(type) ? QWEN_IMAGE_RATIOS : ARK_VIDEO_RATIOS;
        if (VIDEO.equals(type)) {
            return switch (apiMode) {
                case "KLING" -> List.of("16:9", "9:16", "1:1");
                case "OPENROUTER_MEDIA" -> FIXED_VIDEO_RATIOS;
                case "MINIMAX" -> List.of("16:9");
                case "TOKENDANCE_MINIMAX" -> List.of("16:9", "9:16", "4:3", "1:1");
                default -> List.of();
            };
        }
        return switch (apiMode) {
            case "OPENAI_COMPATIBLE" -> List.of("1:1");
            case "MINIMAX" -> "image-01-live".equals(model) ? List.of("1:1", "16:9", "9:16", "4:3", "3:4", "3:2", "2:3")
                    : List.of("1:1", "16:9", "9:16", "4:3", "3:4", "3:2", "2:3", "21:9");
            case "ZHIPU_IMAGE", "OPENROUTER_MEDIA" -> List.of("1:1", "3:2", "2:3", "4:3", "3:4", "16:9", "9:16");
            default -> List.of();
        };
    }
}
