package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/v1")
@Profile("release & admin-api")
class ReleaseOperationsController {
    private final ReleaseIdentity identity;
    private final ReleaseAdminOperations admin;
    private final ReleaseCatalog catalog;

    ReleaseOperationsController(ReleaseIdentity identity, ReleaseAdminOperations admin, ReleaseCatalog catalog) {
        this.identity = identity;
        this.admin = admin;
        this.catalog = catalog;
    }

    record Reason(String reason) {}
    record Action(String action, String reason) {}
    record Provider(String name, String provider, String channel, String reason) {}
    record Revision(String name, String tier, String type, String mode, JsonNode cost, String providerConnectionId,
                    String providerModel, String ratio, String quality, Integer duration, String reason, Integer priority,
                    Boolean imageInput, Boolean imageLocalEdit, JsonNode videoSpecs, JsonNode imageSpecs, JsonNode ratios,
                    JsonNode videoDefaults, String replacesModelId) {}
    record Policy(String name, String subjectType, String subject, String tier, String effect, String reason) {}
    record Adjustment(String email, JsonNode credits, String plan, String reason) {}

    @GetMapping("/scheduler/queue")
    List<Map<String, Object>> queue(HttpServletRequest request) {
        return admin.queue(identity.queueReadOnly(request));
    }

    @PostMapping("/tasks/{id}/actions")
    Map<String, Object> taskAction(HttpServletRequest request, @PathVariable String id, @RequestBody Action body) {
        return admin.cancel(identity.requireAdmin(request), id, body.action(), body.reason());
    }

    @GetMapping("/model-catalog")
    List<Map<String, Object>> models(HttpServletRequest request) {
        return admin.models(identity.modelReviewOnly(request));
    }

    @PostMapping("/model-revisions")
    Map<String, Object> draft(HttpServletRequest request, @RequestBody Revision body) {
        return admin.draft(identity.requireAdmin(request), body.name(), body.tier(), body.type(), body.mode(), body.cost(),
            body.providerConnectionId(), body.providerModel(), body.ratio(), body.quality(), body.duration(), body.reason(),
            body.priority(), body.imageInput(), body.imageLocalEdit(), body.videoSpecs(), body.imageSpecs(), body.ratios(),
            body.videoDefaults(), body.replacesModelId());
    }

    @PostMapping("/model-revisions/{id}/publish")
    Map<String, Object> publish(HttpServletRequest request, @PathVariable String id, @RequestBody Reason body) {
        return admin.changeModel(identity.requirePublisher(request), id, "PUBLISHED", body.reason());
    }

    @PostMapping("/model-revisions/{id}/suspend")
    Map<String, Object> suspend(HttpServletRequest request, @PathVariable String id, @RequestBody Reason body) {
        return admin.changeModel(identity.requireAdmin(request), id, "SUSPENDED", body.reason());
    }

    @DeleteMapping("/model-revisions/{id}")
    Map<String, Boolean> deleteModel(HttpServletRequest request, @PathVariable String id, @RequestBody Reason body) {
        admin.deleteModel(identity.requireAdmin(request), id, body.reason());
        return Map.of("ok", true);
    }

    @GetMapping("/provider-aliases")
    List<String> aliases(HttpServletRequest request) {
        identity.requireAdmin(request);
        return catalog.aliases();
    }

    @GetMapping("/provider-connections")
    List<Map<String, Object>> providers(HttpServletRequest request) {
        identity.requireAdmin(request);
        return admin.providers();
    }

    @PostMapping("/provider-connections")
    Map<String, Object> createProvider(HttpServletRequest request, @RequestBody Provider body) {
        return admin.createProvider(identity.requireAdmin(request), body.name(), body.provider(), body.channel(), body.reason());
    }

    @GetMapping("/model-access-policies")
    List<Map<String, Object>> policies(HttpServletRequest request) {
        identity.requireAdmin(request);
        return admin.policies();
    }

    @PostMapping("/model-access-policies")
    Map<String, Object> createPolicy(HttpServletRequest request, @RequestBody Policy body) {
        return admin.createPolicy(identity.requireAdmin(request), body.name(), body.subjectType(), body.subject(), body.tier(),
            body.effect(), body.reason());
    }

    @PostMapping("/model-access-policies/{id}/suspend")
    Map<String, Object> suspendPolicy(HttpServletRequest request, @PathVariable String id, @RequestBody Reason body) {
        return admin.suspendPolicy(identity.requireAdmin(request), id, body.reason());
    }

    @PostMapping("/wallet-adjustments")
    Map<String, Object> adjustWallet(HttpServletRequest request, @RequestBody Adjustment body,
                                     @RequestHeader("Idempotency-Key") String key) {
        return admin.adjustWallet(identity.requireAdmin(request), body.email(), body.credits(), body.plan(), body.reason(), key);
    }

    @GetMapping("/audit-logs")
    List<Map<String, Object>> audit(HttpServletRequest request) {
        identity.requireAdmin(request);
        return admin.auditLog();
    }
}
