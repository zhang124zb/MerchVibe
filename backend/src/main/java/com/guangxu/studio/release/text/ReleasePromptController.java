package com.guangxu.studio.release.text;

import com.fasterxml.jackson.databind.JsonNode;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseAmount;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/generation")
@Profile("release & user-api")
final class ReleasePromptController {
    private final ReleaseIdentity identity;
    private final ReleasePromptOptimizer optimizer;
    private final boolean referenceImageUpload;

    ReleasePromptController(ReleaseIdentity identity, ReleasePromptOptimizer optimizer,
            @Value("${studio.release.reference-image-upload:false}") boolean referenceImageUpload) {
        this.identity = identity;
        this.optimizer = optimizer;
        this.referenceImageUpload = referenceImageUpload;
    }

    record OptimizeRequest(String prompt, String type, JsonNode expectedPoints) {}

    @GetMapping("/capabilities")
    Map<String, Object> capabilities() {
        return Map.of("promptOptimization", Map.of("enabled", optimizer.enabled()),
                "referenceImageUpload", referenceImageUpload);
    }

    @GetMapping("/prompt-pricing")
    Map<String, Object> pricing(HttpServletRequest request) {
        return optimizer.pricing(identity.requireUser(request));
    }

    @PostMapping("/prompt-optimize")
    Map<String, String> optimize(HttpServletRequest request, @RequestBody OptimizeRequest input,
            @RequestHeader(value = "Idempotency-Key", required = false) String requestKey) {
        var account = identity.requireUser(request);
        JsonNode supplied = input.expectedPoints();
        BigDecimal expected = supplied == null || supplied.isNull() ? null
            : ReleaseAmount.input(supplied, BigDecimal.ZERO, PromptUsage.MAX_PRICE, "确认的费用无效，最多保留两位小数");
        return Map.of("prompt", optimizer.optimize(account, input.prompt(), input.type(), expected, requestKey));
    }
}
