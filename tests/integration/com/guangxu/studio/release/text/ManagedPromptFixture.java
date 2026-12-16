package com.guangxu.studio.release.text;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.core.ReleaseJobs.Rect;
import com.guangxu.studio.release.provider.VideoVoiceDraftMedia.Frame;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** No provider requests. Database mode is restricted to the disposable integration cluster. */
public final class ManagedPromptFixture {
    public static void main(String[] args) throws Exception {
        payloadChecks();
        voiceDraftChecks();
        if (args.length > 0 && "database".equals(args[0])) billingChecks();
        System.out.println("Managed prompt billing checks passed");
    }

    private static void voiceDraftChecks() {
        var json = new ObjectMapper();
        var fiveSeconds = VoiceDraftPromptClient.budget(5_000, BigDecimal.ONE);
        equal(true, VoiceDraftPromptClient.budget(5_000, new BigDecimal("0.85")).maximum() < fiveSeconds.maximum());
        equal(true, VoiceDraftPromptClient.budget(25_000, BigDecimal.ONE).target() > fiveSeconds.target());
        equal(180, VoiceDraftPromptClient.budget(120_000, BigDecimal.ONE).maximum());
        String image = "data:image/jpeg;base64,ZmFrZQ==";
        var frames = List.of(new Frame(150, image), new Frame(2_500, image), new Frame(4_600, image));
        var payload = json.valueToTree(VoiceDraftPromptClient.payload("deepseek-flash", "https://api.deepseek.com/v1",
            5_000, BigDecimal.ONE, fiveSeconds, "随行水杯", frames));
        equal("disabled", payload.at("/thinking/type").asText());
        var parts = payload.at("/messages/1/content");
        equal(true, parts.get(0).path("text").asText().contains("随行水杯"));
        equal(true, parts.get(0).path("text").asText().contains("5000"));
        equal(true, parts.get(1).path("text").asText().contains("150"));
        equal(true, parts.get(3).path("text").asText().contains("2500"));
        equal(true, parts.get(5).path("text").asText().contains("4600"));
        equal(image, parts.get(6).at("/image_url/url").asText());
        equal(true, payload.at("/messages/0/content").asText().contains("不得推测价格"));
        var cover = json.valueToTree(VoiceDraftPromptClient.payload("other-vision", "https://example.test/v1",
            5_000, BigDecimal.ONE, fiveSeconds, "", List.of(new Frame(-1, image))));
        equal(true, cover.path("thinking").isMissingNode());
        equal(true, cover.at("/messages/1/content/0/text").asText().contains("视频封面"));
        equal(2, cover.at("/messages/1/content").size());
        for (var badFrames : List.of(List.of(new Frame(40, "https://example.test/photo.jpg")),
                List.of(new Frame(3_000, image), new Frame(700, image)))) {
            try {
                VoiceDraftPromptClient.payload("other-vision", "https://example.test/v1",
                    5_000, BigDecimal.ONE, fiveSeconds, null, badFrames);
                throw new AssertionError("Invalid voice draft frames were accepted");
            } catch (IllegalArgumentException expected) {
                // Only bounded, ordered local JPEG frames can reach the configured provider.
            }
        }
        equal("随手一拎，轻松出门。", VoiceDraftPromptClient.script(voiceDraftReply(json, "stop", "随手一拎，轻松出门。"), fiveSeconds));
        for (var result : List.of(voiceDraftReply(json, "length", "随手一拎"), voiceDraftReply(json, "stop", " "),
                voiceDraftReply(json, "stop", "长".repeat(fiveSeconds.maximum() + 1)))) {
            try {
                VoiceDraftPromptClient.script(result, fiveSeconds);
                throw new AssertionError("Invalid voice draft was accepted");
            } catch (ApiException failure) {
                equal("VOICE_DRAFT_INVALID_RESPONSE", failure.code());
            }
        }
    }

    private static JsonNode voiceDraftReply(ObjectMapper json, String finishReason, String content) {
        return json.valueToTree(Map.of("choices", List.of(Map.of("finish_reason", finishReason,
            "message", Map.of("content", content)))));
    }

    private static void payloadChecks() {
        var compatible = ManagedPromptClient.payload("a product draft", "IMAGE", "configured-text-model", false);
        equal("configured-text-model", compatible.get("model"));
        equal(false, compatible.get("stream"));
        if (compatible.containsKey("thinking") || compatible.containsKey("endpoint") || compatible.containsKey("apiKey")) {
            throw new AssertionError("Unsafe/incompatible prompt payload");
        }
        var deepSeek = ManagedPromptClient.payload("a video draft", "VIDEO", "configured-deepseek-model", true);
        equal(Map.of("type", "disabled"), deepSeek.get("thinking"));
        var image = "data:image/png;base64,fixture";
        var videoSpecs = Map.<String, Object>of("ratio", "9:16", "quality", "480P", "duration", 6);
        var vision = new ObjectMapper().valueToTree(ProductPromptClient.payload("configured-vision-model",
                "https://example.test/v1", "VIDEO", "用户的商品需求", videoSpecs, image));
        equal("configured-vision-model", vision.path("model").asText());
        equal("text", vision.at("/messages/1/content/0/type").asText());
        if (!vision.at("/messages/1/content/0/text").asText().contains("用户的商品需求")) {
            throw new AssertionError("The vision input did not receive the submitted brief");
        }
        equal("image_url", vision.at("/messages/1/content/1/type").asText());
        equal(image, vision.at("/messages/1/content/1/image_url/url").asText());
        equal(true, vision.path("thinking").isMissingNode());
        equal(Map.of("type", "disabled"), ProductPromptClient.payload("deepseek-flash",
                "https://api.deepseek.com/v1", "VIDEO", "用户的商品需求", videoSpecs, image).get("thinking"));
        equal(false, ProductPromptClient.payload("deepseek-flash", "https://api.deepseek.com.example.test/v1",
                "VIDEO", "用户的商品需求", videoSpecs, image).containsKey("thinking"));

        var region = new Rect(12, 24, 36, 48, 600, 800);
        String request = "把瓶盖改成蓝色";
        var specs = Map.<String, Object>of("ratio", "3:4", "quality", "1K");
        var edit = new ObjectMapper().valueToTree(ProductPromptClient.regionEditPayload("configured-vision-model",
                "https://example.test/v1", request, specs, region, image));
        equal(image, edit.at("/messages/1/content/1/image_url/url").asText());
        var editText = edit.at("/messages/1/content/0/text").asText();
        if (!editText.contains(request) || !editText.contains("600 × 800")
                || !editText.contains("x=12，y=24，宽=36，高=48")) {
            throw new AssertionError("The edit optimizer needs the original image, region and requested modification");
        }
        equal(true, edit.path("thinking").isMissingNode());
        equal(Map.of("type", "disabled"), ProductPromptClient.regionEditPayload("deepseek-flash",
                "https://api.deepseek.com/v1", request, specs, region, image).get("thinking"));
        equal(false, ProductPromptClient.regionEditPayload("deepseek-flash",
                "https://api.deepseek.com.example.test/v1", request, specs, region, image).containsKey("thinking"));
        equal(false, ProductPromptClient.regionEditPayload("configured-vision-model",
                "https://api.deepseek.com/v1", request, specs, region, image).containsKey("thinking"));
        String prompt = ProductPromptClient.regionGenerationPrompt(region, "将左上角的瓶盖改成蓝色。");
        if (!prompt.contains("局部替换片段") || !prompt.contains("x=12，y=24，宽=36，高=48")
                || !prompt.endsWith("将左上角的瓶盖改成蓝色。")) {
            throw new AssertionError("The generation prompt must retain the region and optimized instruction");
        }
    }

    private static void billingChecks() throws Exception {
        String url = System.getenv("STUDIO_JDBC_URL");
        if (!"true".equals(System.getenv("STUDIO_TEST_ALLOW_DATABASE_CREATE")) || url == null
                || !url.matches("jdbc:postgresql://(127[.]0[.]0[.]1|localhost):[0-9]+/guangxu_test_[a-z0-9]+")) {
            throw new IllegalArgumentException("Only a marked disposable loopback test database is permitted");
        }
        var source = new DriverManagerDataSource(url, System.getenv("STUDIO_DB_USER"), System.getenv("STUDIO_DB_PASSWORD"));
        var jdbc = new JdbcTemplate(source);
        var adminSource = new DriverManagerDataSource(url, System.getenv("STUDIO_TEST_DB_USER"), System.getenv("STUDIO_TEST_DB_PASSWORD"));
        var admin = new JdbcTemplate(adminSource);
        var first = new PromptUsage(jdbc, new DataSourceTransactionManager(source));
        var second = new PromptUsage(jdbc, new DataSourceTransactionManager(source));
        var accounts = new ArrayList<UUID>();
        try {
            UUID user = account(admin, accounts, 100);
            UUID success = first.reserve(user, null, new BigDecimal("25.25"));
            wallet(jdbc, user, "100.00", "25.25");
            equal(true, second.settle(success, true));
            equal(true, first.settle(success, true));
            equal(true, second.settle(success, false));
            wallet(jdbc, user, "74.75", "0.00");
            ledger(admin, success, "HOLD", 1);
            ledger(admin, success, "CAPTURE", 1);
            ledger(admin, success, "RELEASE", 0);

            UUID failure = second.reserve(user, null, new BigDecimal("40.10"));
            wallet(jdbc, user, "74.75", "40.10");
            equal(false, first.settle(failure, false));
            equal(false, second.settle(failure, false));
            equal(false, first.settle(failure, true));
            wallet(jdbc, user, "74.75", "0.00");
            ledger(admin, failure, "HOLD", 1);
            ledger(admin, failure, "CAPTURE", 0);
            ledger(admin, failure, "RELEASE", 1);

            UUID zero = first.reserve(user, null, BigDecimal.ZERO);
            equal(true, first.settle(zero, true));
            wallet(jdbc, user, "74.75", "0.00");
            equal(0, admin.queryForObject("select count(*) from studio_wallet_ledger where prompt_usage_id = ?", Integer.class, zero));
            int before = jdbc.queryForObject("select count(*) from studio_prompt_usage where account_id = ?", Integer.class, user);
            fails(409, () -> second.reserve(user, null, new BigDecimal("74.76")));
            equal(before, jdbc.queryForObject("select count(*) from studio_prompt_usage where account_id = ?", Integer.class, user));
            wallet(jdbc, user, "74.75", "0.00");

            UUID expired = first.reserve(user, null, BigDecimal.TEN);
            admin.update("update studio_prompt_usage set expires_at = clock_timestamp() - interval '1 second' where id = ?", expired);
            equal(false, second.settle(expired, true));
            first.recoverExpired();
            ledger(admin, expired, "RELEASE", 1);
            ledger(admin, expired, "CAPTURE", 0);
            wallet(jdbc, user, "74.75", "0.00");

            UUID recovery = second.reserve(user, null, BigDecimal.valueOf(12));
            admin.update("update studio_prompt_usage set expires_at = clock_timestamp() - interval '1 second' where id = ?", recovery);
            runConcurrent(Collections.nCopies(8, (Callable<Boolean>) () -> { first.recoverExpired(); return true; }));
            ledger(admin, recovery, "RELEASE", 1);
            wallet(jdbc, user, "74.75", "0.00");

            UUID competitor = account(admin, accounts, 30);
            List<Callable<UUID>> reservations = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                PromptUsage billing = i % 2 == 0 ? first : second;
                reservations.add(() -> {
                    try { return billing.reserve(competitor, null, BigDecimal.TEN); }
                    catch (ApiException failureToReserve) { equal(409, failureToReserve.status()); return null; }
                });
            }
            List<UUID> reserved = runConcurrent(reservations).stream().filter(java.util.Objects::nonNull).toList();
            equal(3, reserved.size());
            wallet(jdbc, competitor, "30.00", "30.00");
            runConcurrent(Collections.nCopies(8, (Callable<Boolean>) () -> second.settle(reserved.getFirst(), true)));
            first.settle(reserved.get(1), true);
            second.settle(reserved.get(2), false);
            wallet(jdbc, competitor, "10.00", "0.00");
            ledger(admin, reserved.getFirst(), "CAPTURE", 1);

            // A mismatched expected price must fail before creating usage or reaching a provider.
            var environment = new StandardEnvironment();
            environment.getPropertySources().addFirst(new MapPropertySource("no-network-fixture", Map.of(
                    "DEEPSEEK_API_KEY", "fixture-placeholder-not-a-live-credential", "STUDIO_PROMPT_OPTIMIZATION_ENABLED", true)));
            var optimizer = new ReleasePromptOptimizer(jdbc, new DataSourceTransactionManager(source), environment, new ObjectMapper());
            int count = jdbc.queryForObject("select count(*) from studio_prompt_usage where account_id = ?", Integer.class, user);
            fails(409, () -> optimizer.optimize(user, "test draft", "IMAGE", new BigDecimal("0.50")));
            equal(count, jdbc.queryForObject("select count(*) from studio_prompt_usage where account_id = ?", Integer.class, user));
            wallet(jdbc, user, "74.75", "0.00");

            admin.update("update studio_account set enabled = false where id = ?", user);
            fails(403, () -> first.reserve(user, null, new BigDecimal("0.50")));
        } finally {
            // All rows are owned by UUIDs created above, and only the validated disposable database is used.
            for (UUID id : accounts) {
                admin.update("delete from studio_wallet_ledger where account_id = ?", id);
                admin.update("delete from studio_prompt_usage where account_id = ?", id);
                admin.update("delete from studio_wallet where account_id = ?", id);
                admin.update("delete from studio_account where id = ?", id);
                jdbc.update("delete from studio_auth_rate_limit where bucket_hash = ?", digest("prompt-optimize:v1:user:" + id));
            }
            jdbc.update("delete from studio_auth_rate_limit where bucket_hash = ?", digest("prompt-optimize:v1:global"));
        }
    }

    private static UUID account(JdbcTemplate jdbc, List<UUID> owned, long credits) {
        UUID id = UUID.randomUUID();
        owned.add(id);
        jdbc.update("insert into studio_account (id, email, name, password_hash) values (?, ?, 'Prompt fixture', 'unused')",
                id, id + "@prompt.example.test");
        jdbc.update("insert into studio_wallet (account_id, credits) values (?, ?)", id, credits);
        return id;
    }

    private static void wallet(JdbcTemplate jdbc, UUID id, String credits, String held) {
        var actual = jdbc.queryForMap("select credits, held from studio_wallet where account_id = ?", id);
        equal(0, new BigDecimal(credits).compareTo((BigDecimal) actual.get("credits")));
        equal(0, new BigDecimal(held).compareTo((BigDecimal) actual.get("held")));
    }

    private static void ledger(JdbcTemplate jdbc, UUID id, String operation, int count) {
        equal(count, jdbc.queryForObject("select count(*) from studio_wallet_ledger where prompt_usage_id = ? and operation = ?",
                Integer.class, id, operation));
    }

    private static <T> List<T> runConcurrent(List<Callable<T>> work) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<T> results = new ArrayList<>();
            for (var future : executor.invokeAll(work)) results.add(future.get());
            return results;
        }
    }

    private static byte[] digest(String text) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void fails(int expected, Runnable action) {
        try { action.run(); throw new AssertionError("Expected failure " + expected); }
        catch (ApiException failure) { equal(expected, failure.status()); }
    }

    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + "; got " + actual);
    }
}

