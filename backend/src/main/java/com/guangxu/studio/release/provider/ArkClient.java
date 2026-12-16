package com.guangxu.studio.release.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.release.core.ManagedProviders;
import com.guangxu.studio.release.core.ProviderHttp;
import com.guangxu.studio.release.core.ProviderDownloadHosts;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("release & worker")
final class ArkClient {
    private static final URI IMAGE = URI.create("https://ark.cn-beijing.volces.com/api/v3/images/generations");
    private static final URI VIDEO = URI.create("https://ark.cn-beijing.volces.com/api/v3/contents/generations/tasks");
    private static final Duration SUBMIT_TIMEOUT = Duration.ofSeconds(100);
    private static final Duration POLL_TIMEOUT = Duration.ofSeconds(12);
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofSeconds(50);
    private static final long MAX_IMAGE_REPLY = 32L * 1024 * 1024;
    private static final long MAX_VIDEO_BYTES = 128L * 1024 * 1024;
    private final ObjectMapper json;
    private final Set<String> downloadHosts;
    private final Set<String> tokenDanceDownloadHosts;
    private final BoundedHttp http = new BoundedHttp();
    private final ProviderHttp managedHttp;

    ArkClient(ObjectMapper json, ProviderDownloadHosts hosts, ProviderHttp managedHttp) {
        this.json = json;
        this.managedHttp = managedHttp;
        this.downloadHosts = hosts.get("ARK");
        this.tokenDanceDownloadHosts = hosts.get("TOKENDANCE");
    }

    void createImage(ManagedProviders.Connection connection, String key, String model, String prompt,
                     Map<String, Object> params, Path stage) throws IOException, InterruptedException {
        boolean compatible = connection != null && "OPENAI_COMPATIBLE".equals(connection.apiMode());
        boolean tokenDance = connection != null && "TOKENDANCE_ARK".equals(connection.apiMode());
        Set<String> imageHosts = tokenDance ? tokenDanceDownloadHosts : downloadHosts;
        if (tokenDance && imageHosts.isEmpty()) throw new Rejected(ProviderDownloadHosts.missingCode("TOKENDANCE"));
        String ratio = String.valueOf(params.get("ratio"));
        String size = compatible ? "1024x1024" : imageSize(ratio);
        if (size == null || !(compatible ? "1K" : "2K").equals(params.get("quality"))
                || (compatible && !"1:1".equals(params.get("ratio")))) throw new Rejected("UNSUPPORTED_PARAMETERS");
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("model", model); body.put("prompt", prompt); body.put("size", size);
        body.put("response_format", tokenDance ? "url" : "b64_json");
        if (compatible) body.put("n", 1); else body.put("watermark", false);
        JsonNode data = request(connection, "POST", "/images/generations", key, body, MAX_IMAGE_REPLY, SUBMIT_TIMEOUT).path("data");
        if (!data.isArray() || data.size() != 1) {
            throw new Rejected("IMAGE_OUTPUT_INVALID");
        }
        JsonNode output = data.get(0);
        if (!compatible && output.path("url").isTextual() && !output.path("b64_json").isTextual()) {
            download(output.path("url").textValue(), stage, imageHosts, tokenDance ? "TOKENDANCE" : "ARK", MAX_IMAGE_REPLY);
            return;
        }
        if (!output.path("b64_json").isTextual()) throw new Rejected("IMAGE_OUTPUT_INVALID");
        try {
            Files.write(stage, Base64.getDecoder().decode(output.path("b64_json").textValue()));
        } catch (IllegalArgumentException malformedImage) {
            throw new Rejected("IMAGE_OUTPUT_INVALID");
        }
    }

    static String imageSize(String ratio) {
        if ("16:9".equals(ratio)) return "2848x1600";
        if ("9:16".equals(ratio)) return "1600x2848";
        var size = ImageOutputSize.nativeSize(ratio, 2);
        return size == null ? null : size.format("x");
    }

    String createVideo(ManagedProviders.Connection connection, String key, String model, String prompt, Map<String, Object> params, UUID account)
            throws IOException, InterruptedException {
        requireVideoStorage();
        if (connection != null && !Set.of("ARK", "ARK_AGENT_PLAN").contains(connection.apiMode())) {
            throw new Rejected("PROVIDER_TYPE_UNSUPPORTED");
        }
        var body = Map.of("model", model, "content", List.of(Map.of("type", "text", "text", prompt)),
            "duration", params.get("duration"), "ratio", params.get("ratio"),
            "resolution", String.valueOf(params.get("quality")).toLowerCase(Locale.ROOT), "watermark", false,
            "safety_identifier", account.toString());
        String id = request(connection, "POST", "/contents/generations/tasks", key, body, 256 * 1024, SUBMIT_TIMEOUT).path("id").asText();
        if (!validTaskId(id)) throw new IOException("Provider returned an invalid task reference");
        return id;
    }

    void requireVideoStorage() throws Rejected {
        if (downloadHosts.isEmpty()) throw new Rejected(ProviderDownloadHosts.missingCode("ARK"));
    }

    VideoStatus pollVideo(ManagedProviders.Connection connection, String key, String id) throws IOException, InterruptedException {
        requireVideoStorage();
        if (!validTaskId(id)) throw new Rejected("VIDEO_REFERENCE_INVALID");
        JsonNode body = request(connection, "GET", "/contents/generations/tasks/" + id, key, null, 256 * 1024, POLL_TIMEOUT);
        if (!id.equals(body.path("id").asText())) throw new IOException("Provider returned a different task reference");
        return switch (body.path("status").asText()) {
            case "queued", "running" -> new VideoStatus(false, null);
            case "succeeded" -> new VideoStatus(true, body.path("content").path("video_url").asText());
            case "failed", "cancelled", "expired" -> throw new Rejected("VIDEO_PROVIDER_FAILED");
            default -> throw new IOException("Provider task status is unavailable");
        };
    }

    void downloadVideo(String url, Path file) throws IOException, InterruptedException {
        requireVideoStorage();
        download(url, file, downloadHosts, "ARK", MAX_VIDEO_BYTES);
    }

    private void download(String url, Path file, Set<String> hosts, String group, long limit) throws IOException {
        if (hosts.isEmpty()) throw new Rejected(ProviderDownloadHosts.missingCode(group));
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException malformedUrl) {
            throw new Rejected(ProviderDownloadHosts.rejectedCode(group));
        }
        String host = uri.getHost();
        if (!"https".equals(uri.getScheme()) || host == null || !hosts.contains(host.toLowerCase(Locale.ROOT))
                || uri.getUserInfo() != null || uri.getFragment() != null || (uri.getPort() != -1 && uri.getPort() != 443)) {
            throw new Rejected(ProviderDownloadHosts.rejectedCode(group));
        }
        managedHttp.download(url, file, hosts, limit, DOWNLOAD_TIMEOUT);
    }

    private HttpRequest post(URI uri, String key, Map<String, ?> body) throws IOException {
        return HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
    }

    private JsonNode request(ManagedProviders.Connection connection, String method, String path, String key,
            Map<String, ?> body, long limit, Duration timeout) throws IOException, InterruptedException {
        if (connection == null) {
            URI uri = URI.create("https://ark.cn-beijing.volces.com/api/v3" + path);
            var request = "POST".equals(method) ? post(uri, key, body)
                : HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + key).GET().build();
            return sendJson(request, limit, timeout);
        }
        var response = managedHttp.request(connection, method, path, body == null ? null : json.writeValueAsBytes(body), key, (int) limit, timeout);
        return decode(response.status(), response.body(), method);
    }

    private JsonNode sendJson(HttpRequest request, long limit, Duration timeout) throws IOException, InterruptedException {
        var response = http.send(request, HttpResponse.BodySubscribers.ofByteArray(), new byte[0], limit, timeout);
        return decode(response.statusCode(), response.body(), request.method());
    }

    private JsonNode decode(int status, byte[] body, String method) throws IOException {
        if (status == 400 || status == 422) throw new Rejected("PROVIDER_REQUEST_REJECTED");
        if (status == 401 || status == 403) throw new Rejected("PROVIDER_AUTH_FAILED");
        if (status == 402) throw new Rejected("PROVIDER_BALANCE_UNAVAILABLE");
        if (status == 404) throw new Rejected("PROVIDER_RESOURCE_UNAVAILABLE");
        if (status == 429 && "POST".equals(method)) throw new Rejected("PROVIDER_RATE_LIMITED");
        if (status != 200 && status != 201 && status != 202) throw new IOException("Provider request did not complete");
        try {
            JsonNode parsed = json.readTree(body);
            if (parsed == null || !parsed.isObject()) throw new IOException("Invalid provider response");
            return parsed;
        } catch (IOException invalidJson) {
            throw new IOException("Invalid provider response");
        }
    }

    private static boolean validTaskId(String id) {
        return id != null && id.matches("[A-Za-z0-9][A-Za-z0-9-]{1,127}");
    }

    record VideoStatus(boolean finished, String url) {}

    static final class Rejected extends IOException {
        final String code;
        Rejected(String code) { this.code = code; }
    }
}
