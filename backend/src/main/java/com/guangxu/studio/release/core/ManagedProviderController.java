package com.guangxu.studio.release.core;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/v1/ai/providers")
@Profile("release & admin-api")
final class ManagedProviderController {
    private final ReleaseIdentity identity;
    private final ManagedProviders providers;
    private final ReleaseAdminReferences refs;
    private final ProviderHttp http;

    ManagedProviderController(ReleaseIdentity identity, ManagedProviders providers, ReleaseAdminReferences refs, ProviderHttp http) {
        this.identity = identity; this.providers = providers; this.refs = refs; this.http = http;
    }

    record Credential(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String apiKey, Integer version, String reason) {
        @Override public String toString() { return "Credential[redacted]"; }
    }
    record Test(Integer version) {}
    record Delete(Integer version, String reason) {}

    @GetMapping
    List<Map<String, Object>> list(HttpServletRequest request) {
        identity.requireAdmin(request);
        return providers.list().stream().map(this::view).toList();
    }

    @GetMapping("/options")
    Map<String, Object> options(HttpServletRequest request) {
        identity.requireAdmin(request);
        return Map.of("allowedHosts", http.allowedHosts(), "secretStorageAvailable", providers.secretStorageAvailable(),
                "apiModes", MediaProviderRules.modeOptions());
    }

    @PostMapping
    Map<String, Object> create(HttpServletRequest request, @RequestBody ManagedProviders.Settings body) {
        return view(providers.create(identity.requireAdmin(request), body));
    }

    @PostMapping("/{id}/update")
    Map<String, Object> update(HttpServletRequest request, @PathVariable String id, @RequestBody ManagedProviders.Settings body) {
        var actor = identity.requireAdmin(request);
        return view(providers.update(actor, refs.decode("provider", id), body));
    }

    @PostMapping("/{id}/credential")
    Map<String, Object> credential(HttpServletRequest request, @PathVariable String id, @RequestBody Credential body) {
        var actor = identity.requireAdmin(request);
        return view(providers.rotate(actor, refs.decode("provider", id), body.apiKey(), body.version(), body.reason()));
    }

    @DeleteMapping("/{id}")
    Map<String, Object> delete(HttpServletRequest request, @PathVariable String id, @RequestBody Delete body) {
        var actor = identity.requireAdmin(request);
        providers.delete(actor, refs.decode("provider", id), body.version(), body.reason());
        return Map.of("ok", true);
    }

    @PostMapping("/{id}/test")
    Map<String, Object> test(HttpServletRequest request, @PathVariable String id, @RequestBody Test body) {
        var actor = identity.requireAdmin(request);
        return providers.test(actor, refs.decode("provider", id), body.version());
    }

    private Map<String, Object> view(ManagedProviders.Connection connection) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", refs.encode("provider", connection.id()));
        view.put("name", connection.name());
        view.put("alias", connection.alias());
        view.put("provider", connection.alias());
        view.put("apiMode", connection.apiMode());
        view.put("baseUrl", connection.baseUrl());
        view.put("chatPath", connection.chatPath());
        view.put("modelsPath", connection.modelsPath());
        view.put("enabled", connection.enabled());
        view.put("keyConfigured", connection.keyConfigured());
        view.put("version", connection.version());
        view.put("routeVersion", connection.routeVersion());
        view.put("channel", MediaProviderRules.channel(connection.apiMode()));
        view.put("supportedTypes", MediaProviderRules.mediaTypes(connection.apiMode()));
        view.put("connectionTestSupported", MediaProviderRules.connectionTestSupported(connection.apiMode()));
        return view;
    }
}
