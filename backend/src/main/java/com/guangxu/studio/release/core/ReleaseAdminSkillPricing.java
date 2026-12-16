package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseCommerce.Prices;
import com.guangxu.studio.release.core.ReleaseSkillPricing.State;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.invalid;
import static com.guangxu.studio.release.core.ReleaseInput.reason;

@RestController
@Profile("release & admin-api")
@RequestMapping("/api/admin/v1/skills/commerce")
class ReleaseAdminSkillPricing {
    private static final String SCOPE = "skill-pricing";
    private static final UUID COMMERCE = UUID.nameUUIDFromBytes("merchvibe:skill:commerce".getBytes(StandardCharsets.UTF_8));

    private final ReleaseIdentity identity;
    private final ReleaseAdminOperations admin;
    private final ReleaseCommerce commerce;
    private final ReleaseSkillPricing pricing;

    ReleaseAdminSkillPricing(ReleaseIdentity identity, ReleaseAdminOperations admin, ReleaseCommerce commerce,
                             ReleaseSkillPricing pricing) {
        this.identity = identity;
        this.admin = admin;
        this.commerce = commerce;
        this.pricing = pricing;
    }

    record DraftRequest(JsonNode expectedPublishedRevision, JsonNode expectedDraftRevision, JsonNode prices) {}
    record PublishRequest(JsonNode expectedPublishedRevision, JsonNode expectedDraftRevision, String reason) {}

    @GetMapping
    public State current(HttpServletRequest request) {
        identity.requireAdmin(request);
        return pricing.current(commerce.defaultPrices());
    }

    @PutMapping("/draft")
    @Transactional(timeout = 5)
    public State saveDraft(HttpServletRequest request, @RequestBody DraftRequest input) {
        UUID actor = identity.requireAdmin(request);
        State previous = pricing.lockCurrent(commerce.defaultPrices(), revision(input.expectedPublishedRevision(), 0),
            optionalDraftRevision(input.expectedDraftRevision()));
        BigDecimal defaultVoiceover = (previous.draft() == null ? previous.published() : previous.draft()).prices().voiceover();
        Prices prices = prices(input.prices(), defaultVoiceover);
        State saved = pricing.saveDraft(previous, prices);
        admin.audit(actor, "SKILL_PRICE_DRAFT_SAVED", SCOPE, COMMERCE, "保存电商增强费用草稿", Map.of(
            "publishedRevision", saved.published().revision(), "revision", saved.draft().revision(), "prices", prices));
        return saved;
    }

    @PostMapping("/publish")
    @Transactional(timeout = 5)
    public State publish(HttpServletRequest request, @RequestBody PublishRequest input) {
        UUID actor = identity.requireAdmin(request);
        String publicationReason = reason(input.reason());
        State previous = pricing.lockCurrent(commerce.defaultPrices(), revision(input.expectedPublishedRevision(), 0),
            revision(input.expectedDraftRevision(), 1));
        State saved = pricing.publish(previous);
        admin.audit(actor, "SKILL_PRICE_PUBLISHED", SCOPE, COMMERCE, publicationReason, Map.of(
            "previousRevision", previous.published().revision(), "previousPrices", previous.published().prices(),
            "revision", saved.published().revision(), "prices", saved.published().prices()));
        return saved;
    }

    private static Integer optionalDraftRevision(JsonNode value) {
        return value == null || value.isNull() ? null : revision(value, 1);
    }

    private static int revision(JsonNode value, int min) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < min) {
            throw invalid("技能费用版本无效");
        }
        return value.intValue();
    }

    private static Prices prices(JsonNode values, BigDecimal defaultVoiceover) {
        if (values == null || !values.isObject() || values.size() != (values.has("voiceover") ? 5 : 4)) {
            throw invalid("请填写所有技能的费用");
        }
        return new Prices(points(values.get("captions")), points(values.get("advancedStyle")), points(values.get("logo")),
            points(values.get("music")), values.has("voiceover") ? points(values.get("voiceover")) : defaultVoiceover);
    }

    private static BigDecimal points(JsonNode value) {
        return ReleaseAmount.input(value, ReleaseAmount.MIN_PAID, ReleaseCommerce.MAX_PRICE,
            "每项技能费用须在 0.01 至 1000.00 之间，最多保留两位小数");
    }
}
