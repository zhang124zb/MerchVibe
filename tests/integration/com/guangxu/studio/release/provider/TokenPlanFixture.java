package com.guangxu.studio.release.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.guangxu.studio.release.ReferenceImageStore;
import com.guangxu.studio.release.ReferenceImageStore.TaskInput;
import com.guangxu.studio.release.core.ManagedProviders;
import com.guangxu.studio.release.core.ProviderHttp;
import com.guangxu.studio.release.core.ReleaseJobs.Rect;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;

/** Native Token Plan contracts. No private credentials, vendor requests, or downloaded media. */
public final class TokenPlanFixture {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static int checks;

    public static void main(String[] args) throws Exception {
        imageChecks();
        enlargedOutputChecks();
        videoChecks();
        deliveryRatioChecks();
        referenceChecks();
        meteredChecks();
        responseChecks();
        configurationChecks();
        System.out.println("Token Plan protocol checks passed: " + checks);
    }

    private static void deliveryRatioChecks() {
        var nativeImage = AspectRatioPolicy.nativeRatios("IMAGE", "TOKEN_PLAN", "qwen-image-3.0-pro");
        var nativeVideo = AspectRatioPolicy.nativeRatios("VIDEO", "TOKEN_PLAN", "wan3.0-video");
        verify(nativeImage.size() == 11 && nativeVideo.size() == 7, "native Qwen ratios match the platform catalog");
        verify("9:21".equals(AspectRatioPolicy.nearestNativeRatio("9:21", nativeImage)), "use native ratio when supported");
        verify("adaptive".equals(AspectRatioPolicy.nearestNativeRatio("adaptive", nativeVideo)), "preserve vendor adaptive input");
        var compatible = AspectRatioPolicy.nativeRatios("IMAGE", "OPENAI_COMPATIBLE", "compatible-image");
        verify("1:1".equals(AspectRatioPolicy.nearestNativeRatio("9:21", compatible)), "fixed-size provider gets its square request");
        verify("9:16".equals(AspectRatioPolicy.nearestNativeRatio("123:200", List.of("1:1", "16:9", "9:16"))),
                "reference aspect chooses closest provider framing");
        verify("10:1".equals(AspectRatioPolicy.boundedReferenceRatio("400:1"))
                && "1:10".equals(AspectRatioPolicy.boundedReferenceRatio("1:400")), "reference aspect bounds");
    }

    private static void imageChecks() throws Exception {
        for (String quality : new String[] {"1K", "2K", "4K"}) {
            for (String ratio : new String[] {"1:1", "3:2", "2:3", "4:3", "3:4", "5:4", "4:5",
                    "16:9", "9:16", "21:9", "9:21"}) {
                JsonNode body = JSON.valueToTree(TokenPlanClient.imagePayload("qwen-image-3.0-pro", "fixture product image",
                        Map.of("quality", quality, "ratio", ratio)));
                verify(body.path("model").asText().equals("qwen-image-3.0-pro"), "configured image model used");
                verify(body.path("input").path("messages").size() == 1
                        && body.at("/input/messages/0/role").asText().equals("user")
                        && body.at("/input/messages/0/content/0/text").asText().equals("fixture product image"), "native multimodal prompt");
                verify(body.at("/parameters/n").asInt() == 1, "one image requested");
                verify(BooleanNode.FALSE.equals(body.at("/parameters/watermark")), "watermark disabled for text-to-image");
                String[] size = body.at("/parameters/size").asText().split("\\*");
                int width = Integer.parseInt(size[0]), height = Integer.parseInt(size[1]);
                String[] aspect = ratio.split(":");
                verify(width * Integer.parseInt(aspect[1]) == height * Integer.parseInt(aspect[0]), "exact requested aspect ratio");
                long pixels = (long) width * height;
                verify(pixels >= 512L * 512 && pixels <= 2048L * 2048, "image total pixel cap");
                verify("1K".equals(quality) ? pixels <= 2_250_000 : pixels > 2_250_000, "requested resolution billing class");
                if ("4K".equals(quality)) {
                    var target = ImageOutputSize.fourK(ratio);
                    verify(Math.max(target.width(), target.height()) >= 4090
                        && target.width() * Integer.parseInt(aspect[1]) == target.height() * Integer.parseInt(aspect[0]),
                        "4K export bounds and exact aspect ratio");
                }
                verify(!body.has("apiKey") && !body.has("endpoint") && !body.has("response_format"), "no incompatible or secret payload fields");
            }
        }
        JsonNode square = JSON.valueToTree(TokenPlanClient.imagePayload("qwen-image-3.0-pro", "fixture", Map.of("ratio", "1:1", "quality", "1K")));
        verify(square.at("/parameters/size").asText().equals("1024*1024"), "1K square size");
        verify(square.at("/parameters/prompt_extend").isMissingNode(), "unoptimized input retains the vendor default");
        var imageSpecs = Map.<String, Object>of("ratio", "1:1", "quality", "1K");
        JsonNode optimized = JSON.valueToTree(TokenPlanClient.imagePayload("qwen-image-3.0-pro", "prepared prompt", imageSpecs, null, true));
        verify("prepared prompt".equals(optimized.at("/input/messages/0/content/0/text").asText())
                && BooleanNode.FALSE.equals(optimized.at("/parameters/prompt_extend"))
                && BooleanNode.FALSE.equals(optimized.at("/parameters/watermark")), "optimized Qwen text is used directly without watermark");
        JsonNode wanImage = JSON.valueToTree(TokenPlanClient.imagePayload("wan2.7-image-pro", "prepared prompt", imageSpecs, null, true));
        verify(wanImage.at("/parameters/prompt_extend").isMissingNode(), "Wan image omits the unsupported prompt extension option");
        rejects(() -> TokenPlanClient.imagePayload("qwen-image-3.0-pro", "fixture", Map.of("ratio", "1:1", "quality", "8K")));
        rejects(() -> TokenPlanClient.imagePayload("qwen-image-3.0-pro", "fixture", Map.of("ratio", "adaptive", "quality", "1K")));
        rejects(() -> TokenPlanClient.imagePayload("qwen-image-3.0-pro", "fixture", Map.of("ratio", "1:1", "quality", "1K", "duration", 4)));
        rejects(() -> TokenPlanClient.imagePayload("qwen-image-3.0-pro", "fixture", null));
        String signed = "https://approved-cdn.example.test/image.png?Expires=123&Signature=a%2Fb";
        JsonNode reply = JSON.valueToTree(Map.of("output", Map.of("choices", java.util.List.of(Map.of("message",
                Map.of("content", java.util.List.of(Map.of("image", signed))))))));
        verify(TokenPlanClient.imageUrl(reply).equals(signed), "signed image URL preserved");
        for (String malformed : new String[] {"{}", "{\"output\":{\"choices\":[]}}",
                "{\"output\":{\"choices\":[{\"message\":{\"content\":[{\"image\":3}]}}]}}",
                "{\"output\":{\"choices\":[{\"message\":{\"content\":[{\"image\":\"\"}]}}]}}"}) {
            rejects(() -> TokenPlanClient.imageUrl(JSON.readTree(malformed)));
        }
    }

    private static void enlargedOutputChecks() throws IOException {
        var original = Files.createTempFile("image-spec-source-", ".png");
        var output = Files.createTempFile("image-spec-output-", ".png");
        try {
            var image = new BufferedImage(1024, 1024, BufferedImage.TYPE_INT_ARGB);
            image.setRGB(512, 512, 0xff4fa7cc);
            verify(ImageIO.write(image, "PNG", original.toFile()), "synthetic source encoded");
            RegionImageTools.enlargeForDelivery(original, output, "1:1");
            var enlarged = ImageIO.read(output.toFile());
            verify(enlarged.getWidth() == 4096 && enlarged.getHeight() == 4096, "4K square file dimensions");
            verify((enlarged.getRGB(2049, 2049) >>> 24) != 0, "upsampled image contains original content");
            var selected = new Rect(1600, 1600, 1000, 1000, 4096, 4096);
            RegionImageTools.validateInput(output, selected);
            var region = RegionImageTools.prepareReference(RegionImageTools.readSource(output), selected);
            verify(region.region().imageWidth() == 1024 && region.region().width() == 250,
                "4K result remains usable as a bounded edit source");
            byte[] firstFrame = RegionImageTools.videoFirstFrameFromStoredImage(output);
            ReferenceImageStore.requireVideoFirstFrame(new TaskInput("image/png", firstFrame));
            var frame = ImageIO.read(new ByteArrayInputStream(firstFrame));
            verify(frame.getWidth() == 1024 && frame.getHeight() == 1024 && !frame.getColorModel().hasAlpha(),
                "4K result produces an opaque compatible video first frame");
        } finally {
            Files.deleteIfExists(original);
            Files.deleteIfExists(output);
        }
    }

    private static void videoChecks() throws Exception {
        for (String quality : new String[] {"480P", "720P", "1080P"}) {
            for (String ratio : new String[] {"adaptive", "1:1", "16:9", "9:16", "4:3", "3:4", "21:9"}) {
                for (int duration : new int[] {2, 3, 4, 5, 8, 10, 12, 15, 20, 25, 30}) {
                    JsonNode body = JSON.valueToTree(TokenPlanClient.videoPayload("wan3.0-video", "fixture product video",
                            Map.of("quality", quality, "ratio", ratio, "duration", duration)));
                    verify(body.path("model").asText().equals("wan3.0-video")
                            && body.at("/input/prompt").asText().equals("fixture product video"), "native video prompt");
                    verify(body.at("/parameters/resolution").asText().equals(quality)
                            && body.at("/parameters/ratio").asText().equals(ratio)
                            && body.at("/parameters/duration").asInt() == duration, "video parameters preserved");
                    verify(BooleanNode.FALSE.equals(body.at("/parameters/watermark"))
                            && BooleanNode.FALSE.equals(body.at("/parameters/prompt_extend")), "watermark and prompt rewrite disabled");
                }
            }
        }
        for (Object duration : new Object[] {0, 1, 31, 60, 4.5, Double.NaN, Double.POSITIVE_INFINITY, "4", 4_294_967_300L}) {
            rejects(() -> TokenPlanClient.videoPayload("wan3.0-video", "fixture", Map.of("quality", "480P", "ratio", "16:9", "duration", duration)));
        }
        rejects(() -> TokenPlanClient.videoPayload("wan3.0-video", "fixture", Map.of("quality", "4K", "ratio", "16:9", "duration", 4)));
        rejects(() -> TokenPlanClient.videoPayload("wan3.0-video", "fixture", Map.of("quality", "480P", "ratio", "9:21", "duration", 4)));
        rejects(() -> TokenPlanClient.videoPayload("wan3.0-video", "fixture", null));
        String id = "b9e12345-12ab-49cd-a123-abcdef123456";
        verify(TokenPlanClient.submittedTask(JSON.readTree("{\"output\":{\"task_id\":\"" + id + "\"}}" )).equals(id), "submitted video ID");
        for (String invalid : new String[] {"", "../secret", "id?x=y", "id/next", "x"}) {
            rejects(() -> TokenPlanClient.submittedTask(JSON.valueToTree(Map.of("output", Map.of("task_id", invalid)))));
        }
        for (String status : new String[] {"PENDING", "RUNNING"}) {
            ArkClient.VideoStatus result = TokenPlanClient.videoStatus(videoReply(id, status, null), id);
            verify(!result.finished() && result.url() == null, "pending video has no result URL");
        }
        String signed = "https://approved-cdn.example.test/video.mp4?Signature=a%2Fb";
        ArkClient.VideoStatus completed = TokenPlanClient.videoStatus(videoReply(id, "SUCCEEDED", signed), id);
        verify(completed.finished() && completed.url().equals(signed), "completed video URL preserved");
        for (String status : new String[] {"FAILED", "CANCELED", "UNKNOWN", "OTHER"}) {
            rejects(() -> TokenPlanClient.videoStatus(videoReply(id, status, null), id));
        }
        rejects(() -> TokenPlanClient.videoStatus(videoReply(id, "SUCCEEDED", null), id));
        rejects(() -> TokenPlanClient.videoStatus(videoReply("different-valid-id", "SUCCEEDED", signed), id));
        rejects(() -> TokenPlanClient.videoStatus(videoReply(id, "SUCCEEDED", signed), "../secret"));
    }

    private static void responseChecks() throws Exception {
        for (int success : new int[] {200, 201, 202}) {
            verify(TokenPlanClient.decode(JSON, success, "{\"output\":{}}".getBytes(StandardCharsets.UTF_8), true).isObject(), "successful response JSON");
        }
        for (int failure : new int[] {400, 401, 402, 403, 404, 422, 429, 500, 302}) {
            try {
                TokenPlanClient.decode(JSON, failure, "fixture-sensitive-supplier-message".getBytes(StandardCharsets.UTF_8), true);
                throw new AssertionError("Expected rejected provider status");
            } catch (IOException rejected) {
                verify(rejected.getMessage() == null || !rejected.getMessage().contains("sensitive"), "provider error detail is not propagated");
            }
        }
        rejects(() -> TokenPlanClient.decode(JSON, 200, "{\"code\":\"InvalidApiKey\",\"message\":\"fixture-sensitive\"}".getBytes(StandardCharsets.UTF_8), true));
        for (String malformed : new String[] {"", "[]", "null", "{fixture-sensitive"}) {
            rejects(() -> TokenPlanClient.decode(JSON, 200, malformed.getBytes(StandardCharsets.UTF_8), true));
        }
    }

    private static void configurationChecks() throws Exception {
        ProviderHttp http = new ProviderHttp("token-plan.maas.qianwenaiapi.com");
        TokenPlanClient emptyDownloads = new TokenPlanClient(http, JSON, "", "");
        ManagedProviders.Connection connection = new ManagedProviders.Connection(UUID.randomUUID(), "fixture", "fixture", "TOKEN_PLAN",
                "https://token-plan.maas.qianwenaiapi.com", "/v1/chat/completions", "/v1/models", true, true, 1, 1, UUID.randomUUID());
        // A missing download policy must stop before a billable POST can be attempted.
        rejects(() -> emptyDownloads.requestImage(connection, "fixture-only-not-a-real-key", "qwen-image-3.0-pro", "fixture",
                Map.of("quality", "1K", "ratio", "1:1"), null));
        rejects(() -> emptyDownloads.createVideo(connection, "fixture-only-not-a-real-key", "wan3.0-video", "fixture",
                Map.of("quality", "480P", "ratio", "16:9", "duration", 4), null));
        rejects(() -> emptyDownloads.createVideo(null, "fixture-only-not-a-real-key", "wan3.0-video", "fixture", Map.of(), null));
    }

    private static void meteredChecks() throws Exception {
        String metered = "https://maas.qianwenaiapi.com";
        String subscription = "https://token-plan.maas.qianwenaiapi.com";
        verify(TokenPlanClient.matches("QWEN_METERED", metered) && TokenPlanClient.matches("TOKEN_PLAN", subscription),
                "native protocol accepts the corresponding official route");
        verify(!TokenPlanClient.matches("QWEN_METERED", subscription) && !TokenPlanClient.matches("TOKEN_PLAN", metered),
                "metered and subscription roots cannot be exchanged");
        var http = new ProviderHttp("maas.qianwenaiapi.com,token-plan.maas.qianwenaiapi.com");
        var usageOnly = new TokenPlanClient(http, JSON, "", "fixture-storage.example.test");
        var authorized = new ManagedProviders.Connection(UUID.randomUUID(), "fixture", "fixture", "QWEN_METERED",
                metered, "/compatible-mode/v1/chat/completions", "/compatible-mode/v1/models", true, true, 1, 1, UUID.randomUUID());
        var planned = new ManagedProviders.Connection(UUID.randomUUID(), "fixture", "fixture", "TOKEN_PLAN",
                subscription, "/compatible-mode/v1/chat/completions", "/compatible-mode/v1/models", true, true, 1, 1, UUID.randomUUID());
        usageOnly.requireSubmission(authorized);
        rejects(() -> usageOnly.requireSubmission(planned));
        rejects(() -> usageOnly.requestImage(authorized, "sk-sp-fixture-subscription", "qwen-image-3.0-pro", "fixture",
                Map.of("quality", "1K", "ratio", "1:1"), null));
        JsonNode image = JSON.valueToTree(TokenPlanClient.imagePayload("wan2.7-image-pro", "fixture", Map.of("quality", "2K", "ratio", "16:9")));
        verify(image.at("/model").asText().equals("wan2.7-image-pro") && image.at("/parameters/size").asText().equals("2560*1440"),
                "new Wan image model uses native synchronous geometry");
        JsonNode zImage = JSON.valueToTree(TokenPlanClient.imagePayload("z-image-turbo", "fixture", Map.of("quality", "1K", "ratio", "9:21")));
        verify(zImage.at("/parameters/prompt_extend").equals(BooleanNode.FALSE) && !zImage.path("parameters").has("n"),
                "Z-Image uses the fixed single-output request");
        String zUrl = "https://fixture-storage.example.test/z-image.png";
        JsonNode zReply = JSON.valueToTree(Map.of("output", Map.of("choices", List.of(Map.of("message", Map.of(
                "content", List.of(Map.of("image", zUrl), Map.of("text", "original prompt"))))))));
        verify(zUrl.equals(TokenPlanClient.zImageUrl(zReply)), "Z-Image accepts the documented image and prompt echo");
        JsonNode video = JSON.valueToTree(TokenPlanClient.videoPayload("happyhorse-1.1-t2v", "fixture", Map.of("quality", "720P", "ratio", "16:9", "duration", 5)));
        verify(video.at("/input/prompt").asText().equals("fixture") && video.at("/parameters/duration").asInt() == 5
                && BooleanNode.FALSE.equals(video.at("/parameters/watermark"))
                && !video.path("parameters").has("prompt_extend"), "HappyHorse direct task disables the watermark");
        rejects(() -> TokenPlanClient.videoPayload("happyhorse-1.1-t2v", "fixture", Map.of("quality", "720P", "ratio", "16:9", "duration", 30)));
    }

    private static void referenceChecks() throws Exception {
        String reference = "data:image/png;base64,fixture";
        String prepared = "fixture internal commercial prompt";
        var imageSpecs = Map.<String, Object>of("quality", "1K", "ratio", "1:1");
        var videoSpecs = Map.<String, Object>of("quality", "480P", "ratio", "16:9", "duration", 4);
        JsonNode image = JSON.valueToTree(TokenPlanClient.imagePayload("qwen-image-3.0-pro", prepared, imageSpecs, reference));
        verify(reference.equals(image.at("/input/messages/0/content/0/image").asText()), "reference image reaches image model");
        verify(prepared.equals(image.at("/input/messages/0/content/1/text").asText()), "prepared prompt reaches image model");
        verify(BooleanNode.FALSE.equals(image.at("/parameters/watermark")), "watermark disabled for reference image generation");
        JsonNode video = JSON.valueToTree(TokenPlanClient.videoPayload("wan3.0-video", prepared, videoSpecs, reference));
        verify("first_frame".equals(video.at("/input/media/0/type").asText()), "product image used as first frame");
        verify(reference.equals(video.at("/input/media/0/url").asText()), "reference image reaches video model");
        verify(prepared.equals(video.at("/input/prompt").asText()), "prepared prompt reaches video model");
        verify(BooleanNode.FALSE.equals(video.at("/parameters/watermark")), "watermark disabled for first-frame video generation");
        rejects(() -> TokenPlanClient.imagePayload("different-image-model", prepared, imageSpecs, reference));
        rejects(() -> TokenPlanClient.videoPayload("different-video-model", prepared, videoSpecs, reference));
    }

    private static JsonNode videoReply(String id, String status, String url) {
        Map<String, Object> output = new HashMap<>();
        output.put("task_id", id);
        output.put("task_status", status);
        if (url != null) output.put("video_url", url);
        return JSON.valueToTree(Map.of("output", output));
    }

    private static void verify(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
        checks++;
    }

    private static void rejects(Checked action) throws Exception {
        try { action.run(); }
        catch (IOException expected) { checks++; return; }
        throw new AssertionError("Expected invalid protocol data to fail");
    }

    @FunctionalInterface interface Checked { void run() throws Exception; }
}
