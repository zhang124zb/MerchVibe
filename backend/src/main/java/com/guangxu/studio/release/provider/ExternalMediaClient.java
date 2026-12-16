package com.guangxu.studio.release.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.release.core.ManagedProviders.Connection;
import com.guangxu.studio.release.core.MediaProviderRules;
import com.guangxu.studio.release.core.ProviderHttp;
import com.guangxu.studio.release.core.ProviderDownloadHosts;
import com.guangxu.studio.release.provider.ArkClient.Rejected;
import com.guangxu.studio.release.provider.ArkClient.VideoStatus;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("release & worker")
final class ExternalMediaClient {
    private static final String MINIMAX = "MINIMAX";
    private static final String KLING = "KLING";
    private static final String ZHIPU = "ZHIPU_IMAGE";
    private static final String OPENROUTER = "OPENROUTER_MEDIA";
    private static final String TOKENDANCE = "TOKENDANCE_MINIMAX";
    private static final Set<String> MODES = Set.of(MINIMAX, KLING, ZHIPU, OPENROUTER, TOKENDANCE);
    private static final String KLING_VIDEO = "/v1/videos/text2video";
    private static final Pattern TASK_ID = Pattern.compile("[A-Za-z0-9_-]{1,160}");
    private static final int JSON_LIMIT = 256 * 1024;
    private static final int IMAGE_LIMIT = 16 * 1024 * 1024;
    private static final int VIDEO_LIMIT = 128 * 1024 * 1024;
    private static final Duration SUBMIT_TIMEOUT = Duration.ofSeconds(100);
    private static final Duration POLL_TIMEOUT = Duration.ofSeconds(12);
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofSeconds(50);

    private final ProviderHttp http;
    private final ObjectMapper json;
    private final Map<String, Set<String>> downloadHosts;

    @Autowired
    ExternalMediaClient(ProviderHttp http, ObjectMapper json, ProviderDownloadHosts hosts) {
        this(http, json, Map.of(MINIMAX, hosts.get("MINIMAX"), KLING, hosts.get("KLING"),
                ZHIPU, hosts.get("ZHIPU"), TOKENDANCE, hosts.get("TOKENDANCE")));
    }

    ExternalMediaClient(ProviderHttp http, ObjectMapper json, String minimaxHosts, String klingHosts,
                        String zhipuHosts, String tokenDanceHosts) {
        this(http, json, Map.of(MINIMAX, ProviderHttp.approvedHosts(minimaxHosts),
                KLING, ProviderHttp.approvedHosts(klingHosts), ZHIPU, ProviderHttp.approvedHosts(zhipuHosts),
                TOKENDANCE, ProviderHttp.approvedHosts(tokenDanceHosts)));
    }

    private ExternalMediaClient(ProviderHttp http, ObjectMapper json, Map<String, Set<String>> downloadHosts) {
        this.http = http;
        this.json = json;
        this.downloadHosts = downloadHosts;
    }

    static boolean supports(Connection connection) {
        return connection != null && connection.apiMode() != null && MODES.contains(connection.apiMode());
    }

    void requireArtifactStorage(Connection connection) throws IOException {
        String mode = mode(connection);
        if (!OPENROUTER.equals(mode) && downloadHosts.get(mode).isEmpty()) {
            throw new Rejected(ProviderDownloadHosts.missingCode(downloadGroup(mode)));
        }
    }

    private static String downloadGroup(String mode) {
        return switch (mode) {
            case ZHIPU -> "ZHIPU";
            case TOKENDANCE -> "TOKENDANCE";
            default -> mode;
        };
    }

    void createImage(Connection connection, String key, String model, String prompt, Map<String, Object> parameters,
            Path stage) throws IOException {
        String mode = mode(connection);
        requireArtifactStorage(connection);
        var request = imageRequest(mode, model, prompt, parameters);
        int limit = OPENROUTER.equals(mode) ? IMAGE_LIMIT * 2 : JSON_LIMIT;
        JsonNode reply = post(connection, request, key, limit);
        if (MINIMAX.equals(mode)) {
            requireBusinessSuccess(reply.at("/base_resp/status_code"));
            String url = onlyItem(reply.at("/data/image_urls")).asText();
            downloadArtifact(mode, url, stage, false);
        } else if (ZHIPU.equals(mode)) {
            String url = onlyItem(reply.path("data")).path("url").asText();
            downloadArtifact(mode, url, stage, false);
        } else {
            byte[] bytes = imageBytes(reply);
            try (var output = Files.newOutputStream(stage, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                output.write(bytes);
            }
        }
    }

    static Submission imageRequest(String mode, String model, String prompt, Map<String, Object> params) throws IOException {
        String ratio = option(params, "ratio");
        String quality = option(params, "quality");
        int length = prompt.codePointCount(0, prompt.length());
        return switch (mode) {
            case MINIMAX -> {
                if (length > 1500 || !"1K".equals(quality)) throw new Rejected("UNSUPPORTED_PARAMETERS");
                yield new Submission("/v1/image_generation", Map.of("model", model, "prompt", prompt,
                        "aspect_ratio", ratio, "response_format", "url", "n", 1, "prompt_optimizer", false,
                        "aigc_watermark", false));
            }
            case ZHIPU -> {
                if (("glm-image".equals(model) && length > 1000) || !"1K".equals(quality)) {
                    throw new Rejected("UNSUPPORTED_PARAMETERS");
                }
                String size = zhipuSize(model, ratio);
                yield new Submission("/images/generations", Map.of("model", model, "prompt", prompt, "size", size,
                        "watermark_enabled", false));
            }
            case OPENROUTER -> new Submission("/images", Map.of("model", model, "prompt", prompt, "n", 1,
                    "aspect_ratio", ratio, "resolution", quality, "response_format", "b64_json"));
            default -> throw new Rejected("PROVIDER_TYPE_UNSUPPORTED");
        };
    }

    String createVideo(Connection connection, String key, String model, String prompt, Map<String, Object> parameters)
            throws IOException {
        String mode = mode(connection);
        requireArtifactStorage(connection);
        var request = videoRequest(mode, model, prompt, parameters);
        JsonNode reply = post(connection, request, authorization(mode, key), JSON_LIMIT);
        if (MINIMAX.equals(mode)) requireBusinessSuccess(reply.at("/base_resp/status_code"));
        if (KLING.equals(mode)) requireBusinessSuccess(reply.path("code"));
        return submissionId(mode, reply);
    }

    static Submission videoRequest(String mode, String model, String prompt, Map<String, Object> params) throws IOException {
        String quality = option(params, "quality");
        String ratio = option(params, "ratio");
        if (!(params.get("duration") instanceof Integer duration) || duration < 1 || duration > 30) {
            throw new Rejected("UNSUPPORTED_PARAMETERS");
        }
        return switch (mode) {
            case MINIMAX -> new Submission("/v1/video_generation", Map.of("model", model, "prompt", prompt,
                    "duration", duration, "resolution", quality, "prompt_optimizer", false, "aigc_watermark", false));
            case TOKENDANCE -> new Submission("/v2/video_generation", Map.of("model", model,
                    "content", List.of(Map.of("type", "text", "text", prompt)), "duration", duration,
                    "resolution", quality, "ratio", ratio, "aigc_watermark", false));
            case KLING -> {
                if (prompt.codePointCount(0, prompt.length()) > 2500) throw new Rejected("UNSUPPORTED_PARAMETERS");
                String klingMode = "1080P".equals(quality) ? "pro" : "std";
                yield new Submission(KLING_VIDEO, Map.of("model_name", model, "prompt", prompt,
                        "duration", Integer.toString(duration), "aspect_ratio", ratio, "mode", klingMode,
                        "watermark_info", Map.of("enabled", false)));
            }
            case OPENROUTER -> new Submission("/videos", Map.of("model", model, "prompt", prompt,
                    "duration", duration, "resolution", quality.toLowerCase(Locale.ROOT), "aspect_ratio", ratio,
                    "generate_audio", false, "provider", Map.of("options", Map.of("seed", Map.of("watermark", false)))));
            default -> throw new Rejected("PROVIDER_TYPE_UNSUPPORTED");
        };
    }

    VideoStatus pollVideo(Connection connection, String key, String taskId) throws IOException {
        String mode = mode(connection);
        requireArtifactStorage(connection);
        String id = requireTaskId(taskId);
        String token = authorization(mode, key);
        String path = switch (mode) {
            case MINIMAX -> "/v1/query/video_generation";
            case TOKENDANCE -> "/v2/query/video_generation/" + id;
            case KLING -> KLING_VIDEO + "/" + id;
            case OPENROUTER -> "/videos/" + id;
            default -> throw new Rejected("PROVIDER_TYPE_UNSUPPORTED");
        };
        var query = MINIMAX.equals(mode) ? Map.of("task_id", id) : Map.<String, String>of();
        return videoStatus(mode, get(connection, path, query, token), id);
    }

    void downloadVideo(Connection connection, String key, String taskId, VideoStatus status, Path stage) throws IOException {
        String mode = mode(connection);
        requireArtifactStorage(connection);
        if (!status.finished()) throw new Rejected("VIDEO_OUTPUT_INVALID");
        if (OPENROUTER.equals(mode)) {
            http.downloadProviderResult(connection, "/videos/" + requireTaskId(taskId) + "/content", Map.of("index", "0"),
                    key, stage, VIDEO_LIMIT, DOWNLOAD_TIMEOUT);
            return;
        }
        String url = status.url();
        if (MINIMAX.equals(mode)) {
            String fileId = requireTaskId(url);
            JsonNode reply = get(connection, "/v1/files/retrieve", Map.of("file_id", fileId), key);
            requireBusinessSuccess(reply.at("/base_resp/status_code"));
            if (!fileId.equals(reply.at("/file/file_id").asText())) throw new Rejected("VIDEO_OUTPUT_INVALID");
            url = reply.at("/file/download_url").asText();
        }
        downloadArtifact(mode, url, stage, true);
    }

    private void downloadArtifact(String mode, String url, Path stage, boolean video) throws IOException {
        if (url.isBlank() || !url.startsWith("https://")) {
            throw new Rejected(video ? "VIDEO_OUTPUT_INVALID" : "IMAGE_OUTPUT_INVALID");
        }
        var hosts = downloadHosts.get(mode);
        try {
            String host = URI.create(url).getHost();
            if (host == null || !hosts.contains(host.toLowerCase(Locale.ROOT))) {
                throw new Rejected(ProviderDownloadHosts.rejectedCode(downloadGroup(mode)));
            }
        } catch (IllegalArgumentException invalid) {
            throw new Rejected(ProviderDownloadHosts.rejectedCode(downloadGroup(mode)));
        }
        http.download(url, stage, hosts, video ? VIDEO_LIMIT : IMAGE_LIMIT, DOWNLOAD_TIMEOUT);
    }

    static String submissionId(String mode, JsonNode reply) throws IOException {
        String id = switch (mode) {
            case MINIMAX -> reply.path("task_id").asText();
            case TOKENDANCE -> tokenDanceId(reply);
            case KLING -> reply.at("/data/task_id").asText();
            case OPENROUTER -> reply.path("id").asText();
            default -> "";
        };
        if (!TASK_ID.matcher(id).matches()) throw new IOException("Media provider returned an invalid task reference");
        return id;
    }

    static VideoStatus videoStatus(String mode, JsonNode reply, String id) throws IOException {
        if (MINIMAX.equals(mode)) requireBusinessSuccess(reply.at("/base_resp/status_code"));
        if (KLING.equals(mode)) requireBusinessSuccess(reply.path("code"));
        // TokenDance v2 may omit the ID from an individual task response. The poll path itself carries the ID.
        if (!(TOKENDANCE.equals(mode) && tokenDanceId(reply).isEmpty()) && !id.equals(submissionId(mode, reply))) {
            throw new IOException("Media result references a different task");
        }
        JsonNode task = switch (mode) {
            case KLING -> reply.path("data");
            case TOKENDANCE -> reply.path("task").isObject() ? reply.path("task") : reply;
            default -> reply;
        };
        String status = task.path(KLING.equals(mode) ? "task_status" : "status").asText().toLowerCase(Locale.ROOT);
        return switch (status) {
            case "preparing", "queueing", "processing", "queued", "running", "submitted", "pending", "in_progress" ->
                new VideoStatus(false, null);
            case "success", "succeed", "succeeded", "completed" -> {
                String result = switch (mode) {
                    case MINIMAX -> requireTaskId(task.path("file_id").asText());
                    case KLING -> task.at("/task_result/videos/0/url").asText();
                    case TOKENDANCE -> task.at("/content/url").asText();
                    case OPENROUTER -> id;
                    default -> "";
                };
                if (result.isBlank()) throw new Rejected("VIDEO_OUTPUT_INVALID");
                yield new VideoStatus(true, result);
            }
            case "fail", "failed", "cancelled", "canceled", "expired" -> throw new Rejected("VIDEO_PROVIDER_FAILED");
            default -> throw new IOException("Media provider task status is unavailable");
        };
    }

    private static String tokenDanceId(JsonNode reply) {
        for (var candidate : List.of(reply.path("task_id"), reply.path("id"), reply.at("/task/task_id"), reply.at("/task/id"))) {
            if (!candidate.asText().isBlank()) return candidate.asText();
        }
        return "";
    }

    private JsonNode post(Connection connection, Submission request, String key, int limit) throws IOException {
        return decode(http.request(connection, "POST", request.path(), json.writeValueAsBytes(request.body()), key,
                limit, SUBMIT_TIMEOUT), true);
    }

    private JsonNode get(Connection connection, String path, Map<String, String> query, String key) throws IOException {
        return decode(http.request(connection, "GET", path, query, null, key, JSON_LIMIT, POLL_TIMEOUT), false);
    }

    private JsonNode decode(ProviderHttp.Response response, boolean submission) throws IOException {
        switch (response.status()) {
            case 400, 422 -> throw new Rejected("PROVIDER_REQUEST_REJECTED");
            case 401, 403 -> throw new Rejected("PROVIDER_AUTH_FAILED");
            case 402 -> throw new Rejected("PROVIDER_BALANCE_UNAVAILABLE");
            case 404 -> throw new Rejected("PROVIDER_RESOURCE_UNAVAILABLE");
            case 429 -> {
                if (submission) throw new Rejected("PROVIDER_RATE_LIMITED");
                throw new IOException("Media provider is rate limited");
            }
            case 200, 201, 202 -> { }
            default -> throw new IOException("Media provider request did not complete");
        }
        JsonNode result;
        try {
            result = json.readTree(response.body());
        } catch (IOException invalid) {
            throw new IOException("Media provider returned invalid JSON");
        }
        if (result == null || !result.isObject()) throw new IOException("Media provider returned invalid JSON");
        if (result.hasNonNull("error")) throw new Rejected("PROVIDER_REQUEST_REJECTED");
        return result;
    }

    private static void requireBusinessSuccess(JsonNode status) throws IOException {
        if (!status.isIntegralNumber()) throw new IOException("Media provider response has no business status");
        if (status.intValue() != 0) throw new Rejected("PROVIDER_REQUEST_REJECTED");
    }

    private String authorization(String mode, String key) throws IOException {
        return KLING.equals(mode) ? klingToken(json, key, Instant.now()) : key;
    }

    static String klingToken(ObjectMapper json, String key, Instant now) throws IOException {
        if (!MediaProviderRules.validCredential(KLING, key)) throw new Rejected("PROVIDER_AUTH_FAILED");
        int separator = key.indexOf(':');
        String encodedHeader = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.writeValueAsBytes(Map.of("alg", "HS256", "typ", "JWT")));
        long timestamp = now.getEpochSecond();
        String encodedClaims = Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsBytes(Map.of(
                "iss", key.substring(0, separator), "iat", timestamp, "nbf", timestamp - 5, "exp", timestamp + 120)));
        String message = encodedHeader + "." + encodedClaims;
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(key.substring(separator + 1).getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            return message + "." + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(hmac.doFinal(message.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException unavailable) {
            throw new IOException("Media provider signing is unavailable");
        }
    }

    static byte[] imageBytes(JsonNode reply) throws IOException {
        String body = onlyItem(reply.path("data")).path("b64_json").asText();
        if (body.isBlank() || body.length() > ((IMAGE_LIMIT + 2) / 3) * 4) throw new Rejected("IMAGE_OUTPUT_INVALID");
        try {
            byte[] bytes = Base64.getDecoder().decode(body);
            if (bytes.length > IMAGE_LIMIT || bytes.length == 0) throw new Rejected("IMAGE_OUTPUT_INVALID");
            return bytes;
        } catch (IllegalArgumentException invalid) {
            throw new Rejected("IMAGE_OUTPUT_INVALID");
        }
    }

    private static JsonNode onlyItem(JsonNode array) throws Rejected {
        if (!array.isArray() || array.size() != 1) throw new Rejected("IMAGE_OUTPUT_INVALID");
        return array.get(0);
    }

    private static String zhipuSize(String model, String ratio) throws Rejected {
        var size = ImageOutputSize.nativeSize(ratio, 1);
        if (size == null) throw new Rejected("UNSUPPORTED_PARAMETERS");
        int common = size.width();
        int remainder = size.height();
        while (remainder != 0) {
            int next = common % remainder;
            common = remainder;
            remainder = next;
        }
        int alignment = "glm-image".equals(model) ? 32 : 16;
        int scale = Math.round((float) common / alignment) * alignment;
        return (size.width() / common * scale) + "x" + (size.height() / common * scale);
    }

    private static String option(Map<String, Object> params, String name) throws Rejected {
        if (!(params.get(name) instanceof String value) || value.isBlank()) throw new Rejected("UNSUPPORTED_PARAMETERS");
        return value;
    }

    private static String requireTaskId(String value) throws Rejected {
        if (value == null || !TASK_ID.matcher(value).matches()) throw new Rejected("VIDEO_REFERENCE_INVALID");
        return value;
    }

    private static String mode(Connection connection) throws Rejected {
        if (!supports(connection) || !MediaProviderRules.fixedBase(connection.apiMode()).equals(connection.baseUrl())) {
            throw new Rejected("PROVIDER_UNCONFIGURED");
        }
        return connection.apiMode();
    }

    record Submission(String path, Map<String, Object> body) {
        @Override public String toString() { return "Submission[redacted]"; }
    }
}
