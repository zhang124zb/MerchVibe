package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.provider.AspectRatioPolicy;
import java.util.Locale;
import java.util.List;
import java.util.Set;
import java.util.UUID;

final class ReleaseInput {
    static final Set<String> IMAGE_RATIOS = Set.copyOf(AspectRatioPolicy.standardRatios("IMAGE"));
    static final Set<String> VIDEO_RATIOS = Set.copyOf(AspectRatioPolicy.standardRatios("VIDEO"));
    static final Set<String> IMAGE_QUALITIES = Set.of("1K", "2K", "4K");
    static final List<String> VIDEO_QUALITY_ORDER = List.of("480P", "720P", "768P", "1080P");
    static final Set<String> VIDEO_QUALITIES = Set.copyOf(VIDEO_QUALITY_ORDER);
    static final int MIN_VIDEO_DURATION = 2;
    static final int MAX_VIDEO_DURATION = 60;
    private static final Set<String> TIERS = Set.of("BASIC", "PRO", "FLAGSHIP");
    private static final Set<String> PLANS = Set.of("FREE", "BASIC", "PRO", "FLAGSHIP");
    static final String HIGH_SPEED = "HIGH_SPEED";
    static final String ECONOMY = "ECONOMY";

    private ReleaseInput() {}

    static String text(String value, int max, String message) {
        if (value == null || value.isBlank() || value.length() > max || value.indexOf(0) >= 0) {
            throw invalid(message);
        }
        return value.strip();
    }

    static String reason(String value) {
        return text(value, 200, "请输入 200 字以内的操作原因");
    }

    static String type(String value) {
        return choice(value, Set.of("IMAGE", "VIDEO"), "请选择图片或视频类型");
    }

    static String tier(String value) {
        return choice(value, TIERS, "模型档位无效");
    }

    static String plan(String value) {
        return choice(value, PLANS, "账户等级无效");
    }

    static String mode(String value) {
        return choice(value, Set.of(HIGH_SPEED, ECONOMY), "生成模式无效");
    }

    static String modelMode(String value, String type, String tier) {
        String mode = mode(value);
        if ("PROMPT".equals(type)) {
            if (!HIGH_SPEED.equals(mode)) throw invalid("提示词优化使用内部模式");
        } else if ((HIGH_SPEED.equals(mode) && "BASIC".equals(tier))
                || (ECONOMY.equals(mode) && "FLAGSHIP".equals(tier))) {
            throw invalid("高速模式可配置专业、旗舰模型，特价模式可配置基础、专业模型");
        }
        return mode;
    }

    static String choice(String value, Set<String> allowed, String message) {
        String canonical = clean(value);
        if (!allowed.contains(canonical)) throw invalid(message);
        return canonical;
    }

    static String clean(String value) {
        return value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
    }

    static String email(String value) {
        String email = text(value, 254, "请输入账户邮箱").toLowerCase(Locale.ROOT);
        if (!email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) throw invalid("账户邮箱格式无效");
        return email;
    }

    static UUID id(String value) {
        if (value == null || value.length() != 36) throw missing();
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equalsIgnoreCase(value)) throw missing();
            return id;
        } catch (IllegalArgumentException exception) {
            throw missing();
        }
    }

    static ApiException invalid(String message) {
        return new ApiException(400, "INVALID_REQUEST", message);
    }

    static ApiException missing() {
        return new ApiException(404, "NOT_FOUND", "未找到这条记录");
    }

    static ApiException conflict(String code, String message) {
        return new ApiException(409, code, message);
    }
}
