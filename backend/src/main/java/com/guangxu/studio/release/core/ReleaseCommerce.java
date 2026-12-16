package com.guangxu.studio.release.core;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("release")
final class ReleaseCommerce {
    static final String PRICE_SNAPSHOT = "commercePricing";
    private static final Set<String> VIDEO_FIELDS =
        Set.of("captions", "captionStyle", "brandText", "logoImageId", "logoPosition", "logoSize", "musicTrack");
    private static final Set<String> IMAGE_FIELDS =
        Set.of("brandText", "brandStyle", "logoImageId", "logoPosition", "logoSize");
    private static final Set<String> CAPTION_STYLES = Set.of("OUTLINE", "CALLOUT", "BRAND");
    private static final Set<String> BRAND_STYLES = Set.of("BADGE", "LIGHT", "DARK");
    private static final Set<String> LOGO_POSITIONS = Set.of("TOP_LEFT", "TOP_RIGHT", "BOTTOM_LEFT", "BOTTOM_RIGHT");
    private static final Set<String> LOGO_SIZES = Set.of("SMALL", "MEDIUM", "LARGE");
    private static final List<Track> MUSIC_TRACKS = List.of(
        new Track("BRIGHT", "轻快促销"), new Track("TECH", "科技感"),
        new Track("PREMIUM", "高级质感"), new Track("WARM", "温暖生活"));

    static final BigDecimal MAX_PRICE = BigDecimal.valueOf(1000);

    record Prices(BigDecimal captions, BigDecimal advancedStyle, BigDecimal logo, BigDecimal music, BigDecimal voiceover) {
        Prices withVoiceoverDefault(BigDecimal fallback) {
            return voiceover != null && voiceover.signum() > 0 ? this : new Prices(captions, advancedStyle, logo, music, fallback);
        }
    }
    record Track(String id, String label, String previewUrl) {
        Track(String id, String label) {
            this(id, label, "/api/v1/generation/commerce/music/" + id.toLowerCase(Locale.ROOT));
        }
    }
    record Options(Prices prices, List<Track> musicTracks) {}
    record Charge(String code, String label, BigDecimal points) {}

    private final Prices defaultPrices;
    private final ReleaseSkillPricing skillPricing;
    private final ObjectProvider<ReleaseSpeechConfigurations> speechConfigurations;

    ReleaseCommerce(
            ReleaseSkillPricing skillPricing,
            ObjectProvider<ReleaseSpeechConfigurations> speechConfigurations,
            @Value("${STUDIO_COMMERCE_CAPTIONS_POINTS:1}") BigDecimal captions,
            @Value("${STUDIO_COMMERCE_ADVANCED_STYLE_POINTS:1}") BigDecimal style,
            @Value("${STUDIO_COMMERCE_LOGO_POINTS:1}") BigDecimal logo,
            @Value("${STUDIO_COMMERCE_MUSIC_POINTS:1}") BigDecimal music) {
        this.skillPricing = skillPricing;
        this.speechConfigurations = speechConfigurations;
        defaultPrices = new Prices(price(captions), price(style), price(logo), price(music), BigDecimal.ONE);
    }

    Prices defaultPrices() {
        return defaultPrices;
    }

    Options options() {
        return new Options(publishedPricing().prices(), MUSIC_TRACKS);
    }

    private ReleaseSkillPricing.Pricing publishedPricing() {
        return skillPricing.published(defaultPrices).orElseGet(() -> new ReleaseSkillPricing.Pricing(0, defaultPrices));
    }

    static boolean knownMusic(String track) {
        return MUSIC_TRACKS.stream().anyMatch(item -> item.id().equals(track));
    }

    static Map<String, Object> normalize(Object input, String type) {
        boolean image = "IMAGE".equals(type);
        Set<String> allowed = image ? IMAGE_FIELDS : VIDEO_FIELDS;
        if (!(input instanceof Map<?, ?> values) || !allowed.containsAll(values.keySet())) {
            throw ReleaseInput.invalid(image ? "请选择有效的图片品牌角标选项" : "请选择有效的电商增强选项");
        }
        List<String> captions = captions(values.get("captions"));
        String style = option(values.get("captionStyle"), CAPTION_STYLES, "字幕样式无效");
        String brand = text(values.get("brandText"), 18, "品牌名称最多 18 个字");
        String brandStyle = option(values.get("brandStyle"), BRAND_STYLES, "品牌角标样式无效");
        String logo = values.get("logoImageId") == null ? null
            : ReleaseInput.id(text(values.get("logoImageId"), 36, "品牌标志无效")).toString();
        String position = option(values.get("logoPosition"), LOGO_POSITIONS, "角标位置无效");
        String size = option(values.get("logoSize"), LOGO_SIZES, "角标大小无效");
        String track = text(values.get("musicTrack"), 16, "配乐无效");
        if (track != null && !knownMusic(track)) {
            throw ReleaseInput.invalid("请选择可用的配乐");
        }
        if (brand != null && logo != null) throw ReleaseInput.invalid("请选择品牌名称或上传标志");
        if (brandStyle != null && brand == null) throw ReleaseInput.invalid("请选择文字品牌角标后再设置样式");

        Map<String, Object> normalized = new LinkedHashMap<>();
        if (!captions.isEmpty()) {
            normalized.put("captions", captions);
            normalized.put("captionStyle", style == null ? "OUTLINE" : style);
        }
        if (brand != null || logo != null) {
            normalized.put(brand != null ? "brandText" : "logoImageId", brand != null ? brand : logo);
            normalized.put("logoPosition", position == null ? "TOP_RIGHT" : position);
            normalized.put("logoSize", size == null ? "MEDIUM" : size);
        }
        if (image && brand != null) normalized.put("brandStyle", brandStyle == null ? "BADGE" : brandStyle);
        if (track != null) normalized.put("musicTrack", track);
        if (normalized.isEmpty()) throw ReleaseInput.invalid(image ? "请输入品牌名称或上传标志" : "请至少启用一项电商增强");
        return normalized;
    }

    List<Charge> quoteBreakdown(Map<String, Object> params) {
        if (!(params.get("commerce") instanceof Map<?, ?> values)) return List.of();
        var published = publishedPricing();
        List<Charge> charges = breakdown(values, published.prices());
        params.put(PRICE_SNAPSHOT, Map.of("revision", published.revision(), "points", total(charges)));
        return charges;
    }

    BigDecimal voicePoints(String modelId) {
        return voicePrice(modelId).map(ReleaseSpeechConfigurations.PublishedPrice::points)
            .orElseGet(() -> publishedPricing().prices().voiceover());
    }

    private Optional<ReleaseSpeechConfigurations.PublishedPrice> voicePrice(String modelId) {
        if (modelId == null) return Optional.empty();
        var configurations = speechConfigurations.getIfAvailable();
        return configurations == null ? Optional.empty() : configurations.publishedPrice(modelId);
    }

    List<Charge> quoteAudioBreakdown(Map<String, Object> params, String operation, String modelId, boolean musicRequested) {
        var published = publishedPricing();
        var snapshot = new LinkedHashMap<String, Object>();
        snapshot.put("revision", published.revision());
        var charges = new ArrayList<Charge>(2);
        if ("VOICE".equals(operation)) {
            var price = voicePrice(modelId).orElse(null);
            BigDecimal points = price == null ? published.prices().voiceover() : price.points();
            charges.add(new Charge("VOICEOVER", "商品口播（含同步字幕）", points));
            if (modelId != null) snapshot.put("voiceModelId", modelId);
            if (price != null) snapshot.put("voicePriceRevision", price.revision());
        }
        if (musicRequested) charges.add(new Charge("MUSIC", "背景音乐", published.prices().music()));
        snapshot.put("points", total(charges));
        params.put(PRICE_SNAPSHOT, snapshot);
        return List.copyOf(charges);
    }

    BigDecimal quotedPoints(Map<String, Object> params) {
        if (!(params.get("commerce") instanceof Map<?, ?> values)) return BigDecimal.ZERO;
        if (params.get(PRICE_SNAPSHOT) instanceof Map<?, ?> snapshot) {
            return ReleaseAmount.exact(snapshot.get("points"));
        }
        // Quotes issued before skill pricing was introduced used the deployment defaults.
        return total(breakdown(values, defaultPrices));
    }

    private static BigDecimal total(List<Charge> charges) {
        return charges.stream().map(Charge::points).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static List<Charge> breakdown(Map<?, ?> values, Prices prices) {
        List<Charge> charges = new ArrayList<>();
        if (values.containsKey("captions")) {
            charges.add(new Charge("CAPTIONS", "卖点字幕", prices.captions()));
            if (!"OUTLINE".equals(values.get("captionStyle"))) {
                charges.add(new Charge("CAPTION_STYLE", "字幕样式", prices.advancedStyle()));
            }
        }
        if (values.containsKey("brandText") || values.containsKey("logoImageId")) {
            charges.add(new Charge("BRAND_LOGO", "品牌角标", prices.logo()));
        }
        if (values.containsKey("musicTrack")) charges.add(new Charge("MUSIC", "背景音乐", prices.music()));
        return List.copyOf(charges);
    }

    static UUID logoId(Map<String, Object> params) {
        return params.get("commerce") instanceof Map<?, ?> values && values.get("logoImageId") instanceof String id
            ? UUID.fromString(id) : null;
    }

    private static List<String> captions(Object value) {
        if (value == null) return List.of();
        if (!(value instanceof List<?> lines) || lines.size() > 3) {
            throw ReleaseInput.invalid("最多添加 3 条卖点字幕");
        }
        return lines.stream().map(line -> {
            String caption = text(line, 24, "每条卖点字幕最多 24 个字");
            if (caption == null) throw ReleaseInput.invalid("请填写卖点字幕");
            return caption;
        }).toList();
    }

    private static String option(Object value, Set<String> values, String message) {
        String selected = text(value, 16, message);
        if (selected != null && !values.contains(selected)) throw ReleaseInput.invalid(message);
        return selected;
    }

    private static String text(Object value, int limit, String message) {
        if (value == null) return null;
        if (!(value instanceof String raw) || raw.isBlank() || raw.codePointCount(0, raw.length()) > limit
                || raw.codePoints().anyMatch(code -> Character.isISOControl(code)
                    || Character.getType(code) == Character.SURROGATE || Character.getType(code) == Character.FORMAT
                    || Character.getType(code) == Character.LINE_SEPARATOR || Character.getType(code) == Character.PARAGRAPH_SEPARATOR)) {
            throw ReleaseInput.invalid(message);
        }
        return raw.strip();
    }

    private static BigDecimal price(BigDecimal value) {
        if (value.scale() > 2 || value.compareTo(ReleaseAmount.MIN_PAID) < 0 || value.compareTo(MAX_PRICE) > 0) {
            throw new IllegalArgumentException("Commerce prices must be between 0.01 and 1000.00 with at most two decimal places");
        }
        return ReleaseAmount.exact(value);
    }
}
