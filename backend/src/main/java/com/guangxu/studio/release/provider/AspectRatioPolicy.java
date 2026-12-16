package com.guangxu.studio.release.provider;

import com.guangxu.studio.release.core.MediaProviderRules;
import java.util.Comparator;
import java.util.List;

/** Requested delivery proportions and capabilities of the available provider adapters. */
public final class AspectRatioPolicy {
    public static final String ADAPTIVE = "adaptive";
    static final String DEFAULT_VIDEO_RATIO = "16:9";

    private static final List<String> IMAGE_RATIOS = List.of(
            "1:1", "3:2", "2:3", "4:3", "3:4", "5:4", "4:5", "16:9", "9:16", "21:9", "9:21");
    private static final List<String> VIDEO_RATIOS = List.of(ADAPTIVE, "1:1", "16:9", "9:16", "4:3", "3:4", "21:9");

    private AspectRatioPolicy() {}

    public static List<String> standardRatios(String mediaType) {
        return switch (mediaType) {
            case "IMAGE" -> IMAGE_RATIOS;
            case "VIDEO" -> VIDEO_RATIOS;
            default -> List.of();
        };
    }

    public static List<String> nativeRatios(String mediaType, String apiMode, String providerModel) {
        return MediaProviderRules.nativeRatios(apiMode, providerModel, mediaType);
    }

    static String nearestNativeRatio(String target, List<String> nativeRatios) {
        if (nativeRatios.contains(target)) return target;
        double desired = Math.log(proportion(target));
        return nativeRatios.stream().filter(ratio -> !ADAPTIVE.equals(ratio))
                .min(Comparator.comparingDouble(ratio -> Math.abs(Math.log(proportion(ratio)) - desired)))
                .orElse(null);
    }

    static String boundedReferenceRatio(String ratio) {
        double value = proportion(ratio);
        if (value > 10) return "10:1";
        if (value < 0.1) return "1:10";
        return ratio;
    }

    private static double proportion(String ratio) {
        int separator = ratio.indexOf(':');
        return (double) Integer.parseInt(ratio, 0, separator, 10)
                / Integer.parseInt(ratio, separator + 1, ratio.length(), 10);
    }
}
