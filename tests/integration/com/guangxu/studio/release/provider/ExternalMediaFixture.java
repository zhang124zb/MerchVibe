package com.guangxu.studio.release.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.release.core.ManagedProviders.Connection;
import com.guangxu.studio.release.core.ProviderHttp;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Offline media contracts. No vendor API or CDN is contacted. */
public final class ExternalMediaFixture {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        requests();
        responses();
        authentication();
        System.out.println("PASS MiniMax, Zhipu, Kling, TokenDance and OpenRouter offline media contracts");
    }

    private static void requests() throws Exception {
        var minimaxImage = ExternalMediaClient.imageRequest("MINIMAX", "image-01-live", "fixture",
                Map.of("ratio", "3:2", "quality", "1K"));
        equal("/v1/image_generation", minimaxImage.path());
        equal(Map.of("model", "image-01-live", "prompt", "fixture", "aspect_ratio", "3:2",
                "response_format", "url", "n", 1, "prompt_optimizer", false, "aigc_watermark", false), minimaxImage.body());
        for (String mode : List.of("glm-image", "cogview-3-flash")) {
            for (String ratio : List.of("1:1", "3:2", "2:3", "4:3", "3:4", "5:4", "4:5", "16:9", "9:16", "21:9", "9:21")) {
                var image = ExternalMediaClient.imageRequest("ZHIPU_IMAGE", mode, "fixture",
                        Map.of("ratio", ratio, "quality", "1K"));
                equal("/images/generations", image.path());
                equal(false, image.body().get("watermark_enabled"));
                var units = ratio.split(":");
                var dimensions = ((String) image.body().get("size")).split("x");
                int width = Integer.parseInt(dimensions[0]);
                int height = Integer.parseInt(dimensions[1]);
                int alignment = mode.equals("glm-image") ? 32 : 16;
                if (width % alignment != 0 || height % alignment != 0 || width < 512 || height < 512
                        || width > 2048 || height > 2048) throw new AssertionError("Zhipu dimensions are outside the contract");
                equal(width * Integer.parseInt(units[1]), height * Integer.parseInt(units[0]));
            }
        }
        var routerImage = ExternalMediaClient.imageRequest("OPENROUTER_MEDIA", "bytedance-seed/seedream-5-0-pro", "fixture",
                Map.of("ratio", "9:21", "quality", "2K"));
        equal("/images", routerImage.path());
        equal(Map.of("model", "bytedance-seed/seedream-5-0-pro", "prompt", "fixture", "n", 1,
                "aspect_ratio", "9:21", "resolution", "2K", "response_format", "b64_json"), routerImage.body());

        var params = Map.<String, Object>of("ratio", "16:9", "quality", "768P", "duration", 6);
        var minimax = ExternalMediaClient.videoRequest("MINIMAX", "MiniMax-Hailuo-2.3", "fixture", params);
        equal("/v1/video_generation", minimax.path());
        equal(Map.of("model", "MiniMax-Hailuo-2.3", "prompt", "fixture", "duration", 6,
                "resolution", "768P", "prompt_optimizer", false, "aigc_watermark", false), minimax.body());
        var h3 = ExternalMediaClient.videoRequest("TOKENDANCE_MINIMAX", "minimax-h3", "fixture", params);
        equal("/v2/video_generation", h3.path());
        equal(Map.of("model", "minimax-h3", "duration", 6, "resolution", "768P", "ratio", "16:9",
                "content", List.of(Map.of("type", "text", "text", "fixture")), "aigc_watermark", false), h3.body());
        var kling = ExternalMediaClient.videoRequest("KLING", "kling-v2-6", "fixture",
                Map.of("ratio", "9:16", "quality", "1080P", "duration", 10));
        equal("/v1/videos/text2video", kling.path());
        equal(Map.of("model_name", "kling-v2-6", "prompt", "fixture", "duration", "10", "aspect_ratio", "9:16",
                "mode", "pro", "watermark_info", Map.of("enabled", false)), kling.body());
        var routerVideo = ExternalMediaClient.videoRequest("OPENROUTER_MEDIA", "bytedance/seedance-2.5", "fixture",
                Map.of("ratio", "21:9", "quality", "720P", "duration", 25));
        equal("/videos", routerVideo.path());
        equal(Map.of("model", "bytedance/seedance-2.5", "prompt", "fixture", "duration", 25,
                "resolution", "720p", "aspect_ratio", "21:9", "generate_audio", false,
                "provider", Map.of("options", Map.of("seed", Map.of("watermark", false)))), routerVideo.body());
    }

    private static void responses() throws Exception {
        var mini = JSON.readTree("""
                {"task_id":"101","status":"Success","file_id":"202","base_resp":{"status_code":0}}
                """);
        equal("101", ExternalMediaClient.submissionId("MINIMAX", mini));
        equal(new ArkClient.VideoStatus(true, "202"), ExternalMediaClient.videoStatus("MINIMAX", mini, "101"));
        reject(() -> ExternalMediaClient.videoStatus("MINIMAX", mini, "303"));
        equal(new ArkClient.VideoStatus(false, null), ExternalMediaClient.videoStatus("TOKENDANCE_MINIMAX",
                JSON.readTree("""
                    {"task":{"status":"queued"}}
                    """), "h3-task"));
        equal(new ArkClient.VideoStatus(true, "https://cdn.example.test/one.mp4"), ExternalMediaClient.videoStatus("TOKENDANCE_MINIMAX",
                JSON.readTree("""
                    {"id":"h3-task","task":{"status":"succeeded","content":{"url":"https://cdn.example.test/one.mp4"}}}
                    """), "h3-task"));
        var kling = JSON.readTree("""
                {"code":0,"data":{"task_id":"k1","task_status":"succeed","task_result":{"videos":[{"url":"https://cdn.example.test/two.mp4"}]}}}
                """);
        equal(new ArkClient.VideoStatus(true, "https://cdn.example.test/two.mp4"), ExternalMediaClient.videoStatus("KLING", kling, "k1"));
        reject(() -> ExternalMediaClient.videoStatus("KLING", JSON.readTree("""
                {"code":1002,"data":{"task_id":"k1","task_status":"processing"}}
                """), "k1"));
        var router = JSON.readTree("""
                {"id":"video_example_1","status":"completed","unsigned_urls":["https://example.test/ignore-me"]}
                """);
        equal(new ArkClient.VideoStatus(true, "video_example_1"),
                ExternalMediaClient.videoStatus("OPENROUTER_MEDIA", router, "video_example_1"));
        reject(() -> ExternalMediaClient.submissionId("OPENROUTER_MEDIA", JSON.readTree("""
                {"id":"../../escape"}
                """)));
        equal("fixture", new String(ExternalMediaClient.imageBytes(JSON.readTree("""
                {"data":[{"b64_json":"Zml4dHVyZQ=="}]}
                """)), StandardCharsets.UTF_8));
        reject(() -> ExternalMediaClient.imageBytes(JSON.readTree("""
                {"data":[{"b64_json":"Zml4dHVyZQ=="},{"b64_json":"Zml4dHVyZQ=="}]}
                """)));
    }

    private static void authentication() throws Exception {
        Instant issued = Instant.parse("2026-12-02T00:00:00Z");
        String token = ExternalMediaClient.klingToken(JSON, "fixture-ak:fixture-secret", issued);
        String[] parts = token.split("\\.");
        var claims = JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
        equal("fixture-ak", claims.path("iss").asText());
        equal(issued.getEpochSecond() - 5, claims.path("nbf").asLong());
        equal(issued.getEpochSecond() + 120, claims.path("exp").asLong());
        Mac hmac = Mac.getInstance("HmacSHA256");
        hmac.init(new SecretKeySpec("fixture-secret".getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
        equal(parts[2], Base64.getUrlEncoder().withoutPadding().encodeToString(hmac.doFinal(
                (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII))));
        reject(() -> ExternalMediaClient.klingToken(JSON, """
                fake:key
                bogus:password""", issued));

        var http = new ProviderHttp("api.minimax.cn,openrouter.ai");
        var client = new ExternalMediaClient(http, JSON, "", "", "", "");
        reject(() -> client.requireArtifactStorage(connection("MINIMAX", "https://api.minimax.cn")));
        client.requireArtifactStorage(connection("OPENROUTER_MEDIA", "https://openrouter.ai/api/v1"));
    }

    private static Connection connection(String mode, String base) {
        return new Connection(UUID.randomUUID(), "fixture", "fixture", mode, base, "/chat/completions",
                "/models", true, true, 1, 1, null);
    }

    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("Unexpected media protocol value. Expected " + expected + " but was " + actual);
    }

    private static void reject(Checked call) throws Exception {
        try {
            call.execute();
            throw new AssertionError("Expected nonconforming media request to be rejected");
        } catch (java.io.IOException expected) { }
    }

    @FunctionalInterface
    private interface Checked { void execute() throws Exception; }
}
