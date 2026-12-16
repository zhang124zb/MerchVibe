package com.guangxu.studio.release.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.release.core.ManagedProviders;
import com.guangxu.studio.release.core.MediaProviderRules;
import com.guangxu.studio.release.core.ProviderHttp;
import com.guangxu.studio.release.core.ProviderDownloadHosts;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Shared Qwen native media protocol. The metered and subscription routes use independent credentials and download policies. */
@Component
@Profile("release & worker")
final class TokenPlanClient {
    static final String IMAGE_REFERENCE_MODEL = "qwen-image-3.0-pro";
    static final String VIDEO_EDIT_MODEL = "wan3.0-video";
    private static final String Z_IMAGE_MODEL = "z-image-turbo";
    private static final String TOKEN_PLAN_BASE = "https://token-plan.maas.qianwenaiapi.com";
    private static final String METERED_BASE = "https://maas.qianwenaiapi.com";
    private static final String IMAGE_PATH = "/api/v1/services/aigc/multimodal-generation/generation";
    private static final String VIDEO_PATH = "/api/v1/services/aigc/video-generation/video-synthesis";
    private static final String TASK_PATH = "/api/v1/tasks/";
    private static final int MAX_JSON_BYTES = 256 * 1024;
    private static final Duration SUBMIT_TIMEOUT = Duration.ofSeconds(100);
    private static final Duration POLL_TIMEOUT = Duration.ofSeconds(12);
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofSeconds(50);
    private static final Set<String> VIDEO_RATIOS = Set.of("adaptive", "1:1", "16:9", "9:16", "4:3", "3:4", "21:9");
    private final ProviderHttp http;
    private final ObjectMapper json;
    private final Set<String> tokenPlanDownloadHosts;
    private final Set<String> meteredDownloadHosts;

    @Autowired
    TokenPlanClient(ProviderHttp http, ObjectMapper json, ProviderDownloadHosts hosts) {
        this(http, json, hosts.get("TOKEN_PLAN"), hosts.get("QWEN_METERED"));
    }

    TokenPlanClient(ProviderHttp http, ObjectMapper json, String tokenPlanDownloadHosts, String meteredDownloadHosts) {
        this(http, json, ProviderHttp.approvedHosts(tokenPlanDownloadHosts), ProviderHttp.approvedHosts(meteredDownloadHosts));
    }

    private TokenPlanClient(ProviderHttp http, ObjectMapper json, Set<String> tokenPlanDownloadHosts,
                            Set<String> meteredDownloadHosts) {
        this.http = http;
        this.json = json;
        this.tokenPlanDownloadHosts = tokenPlanDownloadHosts;
        this.meteredDownloadHosts = meteredDownloadHosts;
    }

    String requestImage(ManagedProviders.Connection connection, String key, String model, String prompt,
            Map<String, Object> parameters, String image) throws IOException {
        return requestImage(connection, key, model, prompt, parameters, image, false);
    }

    String requestImage(ManagedProviders.Connection connection, String key, String model, String prompt,
            Map<String, Object> parameters, String image, boolean promptOptimized) throws IOException {
        requireSubmission(connection);
        JsonNode reply = request(connection, key, "POST", IMAGE_PATH,
                imagePayload(model, prompt, parameters, image, promptOptimized), false, image != null, SUBMIT_TIMEOUT);
        return Z_IMAGE_MODEL.equals(model) ? zImageUrl(reply) : imageUrl(reply);
    }

    void downloadImage(ManagedProviders.Connection connection, String url, Path stage) throws IOException {
        download(connection, url, stage, 32L * 1024 * 1024);
    }

    String createVideo(ManagedProviders.Connection connection, String key, String model, String prompt,
            Map<String, Object> parameters, String image) throws IOException {
        requireSubmission(connection);
        JsonNode reply = request(connection, key, "POST", VIDEO_PATH,
                videoPayload(model, prompt, parameters, image), true, image != null, SUBMIT_TIMEOUT);
        return submittedTask(reply);
    }

    String createVideoEdit(ManagedProviders.Connection connection, String key, String model, String prompt,
            Map<String, Object> parameters, int duration, byte[] clip) throws IOException {
        requireSubmission(connection);
        JsonNode reply = request(connection, key, "POST", VIDEO_PATH,
                videoEditPayload(model, prompt, parameters, duration, clip), true, true, SUBMIT_TIMEOUT);
        return submittedTask(reply);
    }

    static Map<String, Object> videoEditPayload(String model, String prompt, Map<String, Object> parameters,
            int duration, byte[] clip) throws IOException {
        if (!VIDEO_EDIT_MODEL.equals(model)) throw new ArkClient.Rejected("VIDEO_EDIT_MODEL_UNAVAILABLE");
        if (parameters == null || !Set.of("480P", "720P", "1080P").contains(String.valueOf(parameters.get("quality")))
                || duration < 2 || duration > 12 || clip == null || clip.length == 0 || clip.length > 5 * 1024 * 1024) {
            throw new ArkClient.Rejected("VIDEO_EDIT_SOURCE_INVALID");
        }
        String clipUrl = "data:video/mp4;base64," + Base64.getEncoder().encodeToString(clip);
        var input = Map.of("prompt", prompt, "media", List.of(Map.of("type", "reference_video", "url", clipUrl)));
        return Map.of("model", model, "input", input,
                "parameters", Map.of("resolution", parameters.get("quality"), "ratio", "adaptive", "duration", duration,
                        "audio", false, "watermark", false, "prompt_extend", false));
    }

    ArkClient.VideoStatus pollVideo(ManagedProviders.Connection connection, String key, String id) throws IOException {
        requireSubmission(connection);
        if (!validTaskId(id)) throw new ArkClient.Rejected("VIDEO_REFERENCE_INVALID");
        JsonNode reply = request(connection, key, "GET", TASK_PATH + id, null, false, false, POLL_TIMEOUT);
        return videoStatus(reply, id);
    }

    void downloadVideo(ManagedProviders.Connection connection, String url, Path stage) throws IOException {
        download(connection, url, stage, 128L * 1024 * 1024);
    }

    private void download(ManagedProviders.Connection connection, String url, Path stage, long limit) throws IOException {
        Set<String> hosts = downloadHosts(connection);
        try {
            String host = URI.create(url).getHost();
            if (host == null || !hosts.contains(host.toLowerCase(java.util.Locale.ROOT))) {
                throw new ArkClient.Rejected(ProviderDownloadHosts.rejectedCode(connection.apiMode()));
            }
        } catch (IllegalArgumentException invalid) {
            throw new ArkClient.Rejected(ProviderDownloadHosts.rejectedCode(connection.apiMode()));
        }
        http.download(url, stage, hosts, limit, DOWNLOAD_TIMEOUT);
    }

    static Map<String, Object> imagePayload(String model, String prompt, Map<String, Object> parameters) throws IOException {
        return imagePayload(model, prompt, parameters, null);
    }

    static Map<String, Object> imagePayload(String model, String prompt, Map<String, Object> parameters, String image) throws IOException {
        return imagePayload(model, prompt, parameters, image, false);
    }

    static Map<String, Object> imagePayload(String model, String prompt, Map<String, Object> parameters, String image,
            boolean promptOptimized) throws IOException {
        if (parameters == null) throw new ArkClient.Rejected("UNSUPPORTED_PARAMETERS");
        int factor = switch (String.valueOf(parameters.get("quality"))) {
            case "1K" -> 1;
            case "2K", "4K" -> 2;
            default -> throw new ArkClient.Rejected("UNSUPPORTED_PARAMETERS");
        };
        boolean zImage = Z_IMAGE_MODEL.equals(model);
        if (zImage && (factor != 1 || prompt.codePointCount(0, prompt.length()) > 800)) {
            throw new ArkClient.Rejected("UNSUPPORTED_PARAMETERS");
        }
        var size = ImageOutputSize.nativeSize(String.valueOf(parameters.get("ratio")), factor);
        if (size == null || parameters.get("duration") != null) throw new ArkClient.Rejected("UNSUPPORTED_PARAMETERS");
        String dimensions = size.format("*");
        if (image != null && !IMAGE_REFERENCE_MODEL.equals(model)) throw new ArkClient.Rejected("REFERENCE_MODEL_UNSUPPORTED");
        var content = image == null ? List.of(Map.of("text", prompt)) : List.of(Map.of("image", image), Map.of("text", prompt));
        boolean skipPromptExtension = image != null || (promptOptimized && model.startsWith("qwen-image-"));
        Map<String, Object> output = zImage ? Map.of("size", dimensions, "prompt_extend", false)
                : skipPromptExtension ? Map.of("size", dimensions, "n", 1, "watermark", false, "prompt_extend", false)
                : Map.of("size", dimensions, "n", 1, "watermark", false);
        return Map.of("model", model,
                "input", Map.of("messages", List.of(Map.of("role", "user", "content", content))),
                "parameters", output);
    }

    static Map<String, Object> videoPayload(String model, String prompt, Map<String, Object> parameters) throws IOException {
        return videoPayload(model, prompt, parameters, null);
    }

    static Map<String, Object> videoPayload(String model, String prompt, Map<String, Object> parameters, String image) throws IOException {
        int minimumDuration = "wan3.0-video".equals(model) ? 2 : 4;
        if (parameters == null || !VIDEO_RATIOS.contains(String.valueOf(parameters.get("ratio")))
                || !Set.of("480P", "720P", "1080P").contains(String.valueOf(parameters.get("quality")))
                || !(parameters.get("duration") instanceof Number duration)
                || duration.doubleValue() != duration.intValue() || duration.intValue() < minimumDuration || duration.intValue() > 30) {
            throw new ArkClient.Rejected("UNSUPPORTED_PARAMETERS");
        }
        if (image != null && !"wan3.0-video".equals(model)) throw new ArkClient.Rejected("REFERENCE_MODEL_UNSUPPORTED");
        boolean happyHorse = "happyhorse-1.0-t2v".equals(model) || "happyhorse-1.1-t2v".equals(model);
        if (happyHorse && duration.intValue() > 15) throw new ArkClient.Rejected("UNSUPPORTED_PARAMETERS");
        Map<String, Object> input = image == null ? Map.of("prompt", prompt)
                : Map.of("prompt", prompt, "media", List.of(Map.of("type", "first_frame", "url", image)));
        if (happyHorse) {
            return Map.of("model", model, "input", input,
                    "parameters", Map.of("resolution", parameters.get("quality"), "ratio", parameters.get("ratio"),
                            "duration", duration.intValue(), "watermark", false));
        }
        return Map.of("model", model, "input", input,
                "parameters", Map.of("resolution", parameters.get("quality"), "ratio", parameters.get("ratio"),
                        "duration", duration.intValue(), "watermark", false, "prompt_extend", false));
    }

    static String imageUrl(JsonNode body) throws IOException {
        JsonNode choices = body.path("output").path("choices");
        if (!choices.isArray() || choices.size() != 1) throw new ArkClient.Rejected("IMAGE_OUTPUT_INVALID");
        JsonNode content = choices.get(0).path("message").path("content");
        if (!content.isArray() || content.size() != 1 || !validUrlValue(content.get(0).path("image"))) {
            throw new ArkClient.Rejected("IMAGE_OUTPUT_INVALID");
        }
        return content.get(0).path("image").textValue();
    }

    static String zImageUrl(JsonNode body) throws IOException {
        JsonNode choices = body.path("output").path("choices");
        if (!choices.isArray() || choices.size() != 1) throw new ArkClient.Rejected("IMAGE_OUTPUT_INVALID");
        JsonNode content = choices.get(0).path("message").path("content");
        if (!content.isArray() || content.isEmpty() || content.size() > 2) throw new ArkClient.Rejected("IMAGE_OUTPUT_INVALID");
        String result = null;
        for (JsonNode item : content) {
            if (item.has("image")) {
                if (result != null || !validUrlValue(item.get("image"))) throw new ArkClient.Rejected("IMAGE_OUTPUT_INVALID");
                result = item.get("image").textValue();
            } else if (!item.path("text").isTextual()) {
                throw new ArkClient.Rejected("IMAGE_OUTPUT_INVALID");
            }
        }
        if (result == null) throw new ArkClient.Rejected("IMAGE_OUTPUT_INVALID");
        return result;
    }

    static String submittedTask(JsonNode body) throws IOException {
        String id = body.path("output").path("task_id").asText("");
        if (!validTaskId(id)) throw new IOException("Provider returned an invalid task reference");
        return id;
    }

    static ArkClient.VideoStatus videoStatus(JsonNode body, String expectedId) throws IOException {
        JsonNode output = body.path("output");
        if (!validTaskId(expectedId) || !expectedId.equals(output.path("task_id").asText(""))) {
            throw new IOException("Provider returned a different task reference");
        }
        return switch (output.path("task_status").asText("")) {
            case "PENDING", "RUNNING" -> new ArkClient.VideoStatus(false, null);
            case "SUCCEEDED" -> {
                if (!validUrlValue(output.path("video_url"))) throw new IOException("Provider video URL is unavailable");
                yield new ArkClient.VideoStatus(true, output.path("video_url").textValue());
            }
            case "FAILED", "CANCELED", "UNKNOWN" -> throw new ArkClient.Rejected("VIDEO_PROVIDER_FAILED");
            default -> throw new IOException("Provider task status is unavailable");
        };
    }

    private JsonNode request(ManagedProviders.Connection connection, String key, String method, String path,
            Map<String, Object> body, boolean asynchronous, boolean hasInlineMedia, Duration timeout) throws IOException {
        if (!MediaProviderRules.validCredential(connection.apiMode(), key)) {
            throw new ArkClient.Rejected("PROVIDER_AUTH_FAILED");
        }
        byte[] payload = body == null ? null : json.writeValueAsBytes(body);
        Map<String, String> headers = asynchronous ? Map.of("X-DashScope-Async", "enable") : Map.of();
        ProviderHttp.Response response = hasInlineMedia
                ? http.requestWithProductImage(connection, path, payload, key, MAX_JSON_BYTES, timeout, headers)
                : http.request(connection, method, path, payload, key, MAX_JSON_BYTES, timeout, headers);
        return decode(json, response.status(), response.body(), "POST".equals(method));
    }

    static JsonNode decode(ObjectMapper json, int status, byte[] body, boolean submission) throws IOException {
        if (status == 400 || status == 422) throw new ArkClient.Rejected("PROVIDER_REQUEST_REJECTED");
        if (status == 401 || status == 403) throw new ArkClient.Rejected("PROVIDER_AUTH_FAILED");
        if (status == 402) throw new ArkClient.Rejected("PROVIDER_BALANCE_UNAVAILABLE");
        if (status == 404) throw new ArkClient.Rejected("PROVIDER_RESOURCE_UNAVAILABLE");
        if (status == 429 && submission) throw new ArkClient.Rejected("PROVIDER_RATE_LIMITED");
        if (status != 200 && status != 201 && status != 202) throw new IOException("Provider request did not complete");
        try {
            JsonNode parsed = json.readTree(body);
            if (parsed == null || !parsed.isObject()) throw new IOException("Invalid provider response");
            if (parsed.hasNonNull("code") && !parsed.path("code").asText("").isEmpty()) {
                throw new ArkClient.Rejected("PROVIDER_REQUEST_REJECTED");
            }
            return parsed;
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalidJson) {
            throw new IOException("Invalid provider response");
        }
    }

    private static boolean validTaskId(String id) {
        return id != null && id.matches("[A-Za-z0-9][A-Za-z0-9-]{1,127}");
    }

    private static boolean validUrlValue(JsonNode value) {
        return value.isTextual() && !value.textValue().isBlank() && value.textValue().length() <= 16 * 1024;
    }

    private static void requireConnection(ManagedProviders.Connection connection) throws IOException {
        if (connection == null || !matches(connection.apiMode(), connection.baseUrl())) {
            throw new ArkClient.Rejected("PROVIDER_TYPE_UNSUPPORTED");
        }
    }

    static boolean matches(String apiMode, String baseUrl) {
        return ("TOKEN_PLAN".equals(apiMode) && TOKEN_PLAN_BASE.equals(baseUrl))
                || ("QWEN_METERED".equals(apiMode) && METERED_BASE.equals(baseUrl));
    }

    void requireSubmission(ManagedProviders.Connection connection) throws IOException {
        downloadHosts(connection);
    }

    private Set<String> downloadHosts(ManagedProviders.Connection connection) throws IOException {
        requireConnection(connection);
        Set<String> hosts = "TOKEN_PLAN".equals(connection.apiMode()) ? tokenPlanDownloadHosts : meteredDownloadHosts;
        if (hosts.isEmpty()) throw new ArkClient.Rejected(ProviderDownloadHosts.missingCode(connection.apiMode()));
        return hosts;
    }
}
