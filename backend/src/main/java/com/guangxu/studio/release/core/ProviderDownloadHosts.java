package com.guangxu.studio.release.core;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** One exact-host allowlist per upstream channel, with independent legacy fallbacks. */
@Component
@Profile("release & worker")
public final class ProviderDownloadHosts {
    private static final Set<String> GROUPS = Set.of("ARK", "TOKENDANCE", "TOKEN_PLAN",
            "QWEN_METERED", "MINIMAX", "KLING", "ZHIPU");
    private static final String UNIFIED = "STUDIO_PROVIDER_DOWNLOAD_HOSTS";
    private final Map<String, Set<String>> hosts;

    public ProviderDownloadHosts(Environment environment) {
        Map<String, String> legacy = new HashMap<>();
        for (String group : GROUPS) legacy.put(group, environment.getProperty(legacyName(group), ""));
        if (legacy.get("ARK").isBlank()) legacy.put("ARK", environment.getProperty("studio.release.ark-download-hosts", ""));
        hosts = parse(environment.getProperty(UNIFIED, ""), legacy);
    }

    static Map<String, Set<String>> parse(String unified, Map<String, String> legacy) {
        Map<String, Set<String>> configured = new HashMap<>();
        for (String entry : unified.split(";")) {
            if (entry.isBlank()) continue;
            String[] parts = entry.split("=", 2);
            String group = parts[0].strip();
            if (parts.length != 2 || !GROUPS.contains(group) || configured.containsKey(group)) {
                throw new IllegalStateException("Invalid or duplicate provider group in " + UNIFIED);
            }
            try {
                configured.put(group, ProviderHttp.approvedHosts(parts[1]));
            } catch (IllegalStateException failure) {
                throw new IllegalStateException("Invalid " + group + " host in " + UNIFIED, failure);
            }
        }
        for (String group : GROUPS) {
            if (configured.containsKey(group)) continue;
            try {
                configured.put(group, ProviderHttp.approvedHosts(legacy.getOrDefault(group, "")));
            } catch (IllegalStateException failure) {
                throw new IllegalStateException("Invalid host in " + legacyName(group), failure);
            }
        }
        return Map.copyOf(configured);
    }

    public Set<String> get(String group) {
        return hosts.get(group);
    }

    public static String missingCode(String group) {
        return "DOWNLOAD_HOSTS_MISSING_" + group;
    }

    public static String rejectedCode(String group) {
        return "DOWNLOAD_HOST_REJECTED_" + group;
    }

    static String hint(String code) {
        if (code == null) return null;
        for (String group : GROUPS) {
            if (missingCode(group).equals(code) || rejectedCode(group).equals(code)) {
                return "请检查 " + UNIFIED + " 的 " + group + " 分组（或 " + legacyName(group) + "），配置供应商实际使用的下载主机。";
            }
        }
        return null;
    }

    private static String legacyName(String group) {
        return "STUDIO_" + group + "_DOWNLOAD_HOSTS";
    }
}

