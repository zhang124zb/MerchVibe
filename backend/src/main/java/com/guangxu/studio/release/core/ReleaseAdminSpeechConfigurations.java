package com.guangxu.studio.release.core;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseSpeechConfigurations.Catalog;
import com.guangxu.studio.release.core.ReleaseSpeechConfigurations.PublishedPrice;
import com.guangxu.studio.release.core.ReleaseSpeechConfigurations.Saved;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.invalid;
import static com.guangxu.studio.release.core.ReleaseInput.reason;

@RestController
@Profile("release & admin-api")
@RequestMapping("/api/admin/v1/voice-providers")
class ReleaseAdminSpeechConfigurations {
    private final ReleaseIdentity identity;
    private final ReleaseAdminOperations operations;
    private final ReleaseSpeechConfigurations speech;

    ReleaseAdminSpeechConfigurations(ReleaseIdentity identity, ReleaseAdminOperations operations,
                                     ReleaseSpeechConfigurations speech) {
        this.identity = identity;
        this.operations = operations;
        this.speech = speech;
    }

    record SaveRequest(JsonNode version, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) JsonNode apiKey,
                       JsonNode workspaceId, String reason) {
        @Override
        public String toString() {
            return "SaveRequest[version=" + version + "]";
        }
    }
    record ActivateRequest(JsonNode version, String reason) {}
    record AvailabilityRequest(JsonNode version, JsonNode enabled, String reason) {}
    record PriceDraftRequest(JsonNode expectedPublishedRevision, JsonNode expectedDraftRevision, JsonNode points) {}
    record PricePublishRequest(JsonNode expectedPublishedRevision, JsonNode expectedDraftRevision, String reason) {}

    @GetMapping
    public Catalog catalog(HttpServletRequest request) {
        identity.requireAdmin(request);
        return speech.catalog();
    }

    @PutMapping("/{id}")
    @Transactional(timeout = 5)
    public Catalog save(HttpServletRequest request, @PathVariable String id, @RequestBody SaveRequest input) {
        UUID actor = identity.requireAdmin(request);
        String note = reason(input.reason());
        Saved saved = speech.save(id, version(input.version()), optionalText(input.apiKey(), "API Key 格式无效"),
            optionalText(input.workspaceId(), "工作空间 ID 格式无效"));
        operations.audit(actor, "VOICE_PROVIDER_UPDATED", "voice-provider", ReleaseSpeechConfigurations.auditTarget(id),
            note, Map.of("provider", id, "version", saved.version(), "credentialChanged", saved.credentialChanged()));
        return speech.catalog();
    }

    @PostMapping("/{id}/activate")
    @Transactional(timeout = 5)
    public Catalog activate(HttpServletRequest request, @PathVariable String id, @RequestBody ActivateRequest input) {
        UUID actor = identity.requireAdmin(request);
        String note = reason(input.reason());
        int version = speech.activate(id, version(input.version()));
        operations.audit(actor, "VOICE_PROVIDER_ACTIVATED", "voice-provider", ReleaseSpeechConfigurations.auditTarget(id),
            note, Map.of("provider", id, "version", version));
        return speech.catalog();
    }

    @PutMapping("/{id}/availability")
    @Transactional(timeout = 5)
    public Catalog availability(HttpServletRequest request, @PathVariable String id, @RequestBody AvailabilityRequest input) {
        UUID actor = identity.requireAdmin(request);
        String note = reason(input.reason());
        if (input.enabled() == null || !input.enabled().isBoolean()) throw invalid("请选择语音模型是否开放");
        boolean enabled = input.enabled().booleanValue();
        int version = speech.availability(id, version(input.version()), enabled);
        operations.audit(actor, "VOICE_PROVIDER_AVAILABILITY_CHANGED", "voice-provider", ReleaseSpeechConfigurations.auditTarget(id),
            note, Map.of("provider", id, "version", version, "enabled", enabled));
        return speech.catalog();
    }

    @PutMapping("/{id}/price-draft")
    @Transactional(timeout = 5)
    public Catalog savePriceDraft(HttpServletRequest request, @PathVariable String id, @RequestBody PriceDraftRequest input) {
        UUID actor = identity.requireAdmin(request);
        PublishedPrice draft = speech.savePriceDraft(id, priceRevision(input.expectedPublishedRevision(), 0),
            priceRevision(input.expectedDraftRevision(), 1), points(input.points()));
        operations.audit(actor, "VOICE_PROVIDER_PRICE_DRAFT_SAVED", "voice-provider", ReleaseSpeechConfigurations.auditTarget(id),
            "保存语音模型费用草稿", Map.of("provider", id, "revision", draft.revision(), "points", draft.points()));
        return speech.catalog();
    }

    @PostMapping("/{id}/price-publish")
    @Transactional(timeout = 5)
    public Catalog publishPrice(HttpServletRequest request, @PathVariable String id, @RequestBody PricePublishRequest input) {
        UUID actor = identity.requireAdmin(request);
        String note = reason(input.reason());
        PublishedPrice price = speech.publishPrice(id, priceRevision(input.expectedPublishedRevision(), 0),
            priceRevision(input.expectedDraftRevision(), 1));
        operations.audit(actor, "VOICE_PROVIDER_PRICE_PUBLISHED", "voice-provider", ReleaseSpeechConfigurations.auditTarget(id),
            note, Map.of("provider", id, "revision", price.revision(), "points", price.points()));
        return speech.catalog();
    }

    private static Integer priceRevision(JsonNode input, int minimum) {
        if (input == null || input.isNull()) return null;
        if (!input.isIntegralNumber() || !input.canConvertToInt() || input.intValue() < minimum) {
            throw invalid("语音模型费用版本无效");
        }
        return input.intValue();
    }

    private static BigDecimal points(JsonNode input) {
        return ReleaseAmount.input(input, ReleaseAmount.MIN_PAID, ReleaseCommerce.MAX_PRICE,
            "口播费用须在 0.01 至 1000.00 之间，最多保留两位小数");
    }

    private static int version(JsonNode input) {
        if (input == null || !input.isIntegralNumber() || !input.canConvertToInt() || input.intValue() < 0) {
            throw invalid("语音供应商配置版本无效");
        }
        return input.intValue();
    }

    private static String optionalText(JsonNode input, String message) {
        if (input == null || input.isNull()) return null;
        if (!input.isTextual()) throw invalid(message);
        String value = input.asText().strip();
        return value.isEmpty() ? null : value;
    }
}
