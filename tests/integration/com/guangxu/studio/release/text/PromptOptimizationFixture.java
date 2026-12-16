package com.guangxu.studio.release.text;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.ApiException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** No vendor requests: parser/transport bounds and optional disposable-PostgreSQL concurrency checks. */
public final class PromptOptimizationFixture {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        inputAndResponseChecks();
        bodySizeChecks();
        if (args.length > 0 && "database".equals(args[0])) databaseChecks();
        System.out.println("Prompt optimization checks passed");
    }

    private static void inputAndResponseChecks() throws Exception {
        equal("雨中的城市", ReleasePromptOptimizer.validate(" 雨中的城市 ", "IMAGE"));
        equal(2000, ReleasePromptOptimizer.validate("字".repeat(2000), "VIDEO").length());
        fails(400, () -> ReleasePromptOptimizer.validate(null, "VIDEO"));
        fails(400, () -> ReleasePromptOptimizer.validate(" \n\t", "VIDEO"));
        fails(400, () -> ReleasePromptOptimizer.validate("字".repeat(2001), "VIDEO"));
        fails(400, () -> ReleasePromptOptimizer.validate("draft", "AUDIO"));
        fails(400, () -> ReleasePromptOptimizer.validate("draft", null));
        fails(400, () -> ReleasePromptOptimizer.validate("draft\u0000", "IMAGE"));
        fails(400, () -> ReleasePromptOptimizer.validate("\ud800", "IMAGE"));
        Map<String, Object> payload = DeepSeekPromptClient.payload("my draft", "VIDEO");
        equal("deepseek-flash", payload.get("model"));
        equal(false, payload.get("stream"));
        equal(Map.of("type", "disabled"), payload.get("thinking"));
        if (payload.containsKey("tools") || payload.containsKey("endpoint")) throw new AssertionError("Unexpected vendor feature");
        equal("一座城市", DeepSeekPromptClient.readPrompt(JSON.readTree("""
                {"choices":[{"finish_reason":"stop","message":{"content":" 一座城市 "}}]}
                """)));
        for (String result : List.of("{}", "null", "{\"choices\":[]}",
                "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"incomplete\"}}]}",
                "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\" \"}}]}",
                "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":[\"unexpected\"]}}]}")) {
            var tree = JSON.readTree(result);
            fails(502, () -> DeepSeekPromptClient.readPrompt(tree));
        }
        var oversized = JSON.valueToTree(Map.of("choices", List.of(Map.of("finish_reason", "stop", "message",
                Map.of("content", "x".repeat(2001))))));
        fails(502, () -> DeepSeekPromptClient.readPrompt(oversized));
        equal(503, DeepSeekPromptClient.upstreamError(401).status());
        equal(503, DeepSeekPromptClient.upstreamError(402).status());
        equal(429, DeepSeekPromptClient.upstreamError(429).status());
        equal(502, DeepSeekPromptClient.upstreamError(500).status());
        for (int status : List.of(401, 402, 429, 500)) {
            ApiException failure = DeepSeekPromptClient.upstreamError(status);
            if (failure.getCause() != null || failure.getMessage().contains("Bearer")) throw new AssertionError("Unsafe error");
        }
    }

    private static void bodySizeChecks() {
        AtomicBoolean canceled = new AtomicBoolean();
        DeepSeekPromptClient.LimitedBody exact = new DeepSeekPromptClient.LimitedBody(128 * 1024);
        exact.onSubscribe(subscription(canceled));
        exact.onNext(List.of(ByteBuffer.wrap(new byte[64 * 1024])));
        exact.onNext(List.of(ByteBuffer.wrap(new byte[64 * 1024])));
        exact.onComplete();
        equal(128 * 1024, exact.getBody().toCompletableFuture().join().length);
        equal(false, canceled.get());
        DeepSeekPromptClient.LimitedBody overflow = new DeepSeekPromptClient.LimitedBody(128 * 1024);
        overflow.onSubscribe(subscription(canceled));
        overflow.onNext(List.of(ByteBuffer.wrap(new byte[128 * 1024]), ByteBuffer.wrap(new byte[1])));
        equal(true, canceled.get());
        try {
            overflow.getBody().toCompletableFuture().join();
            throw new AssertionError("Oversized upstream response was accepted");
        } catch (CompletionException expected) { /* Size cancellation is surfaced, without a provider body. */ }
        overflow.onComplete();
    }

    private static Flow.Subscription subscription(AtomicBoolean canceled) {
        return new Flow.Subscription() {
            @Override public void request(long count) {}
            @Override public void cancel() { canceled.set(true); }
        };
    }

    private static void databaseChecks() throws Exception {
        String url = System.getenv("STUDIO_JDBC_URL");
        if (!"true".equals(System.getenv("STUDIO_TEST_ALLOW_DATABASE_CREATE")) || url == null
                || !url.matches("jdbc:postgresql://(127[.]0[.]0[.]1|localhost):[0-9]+/guangxu_test_[a-z0-9]+")) {
            throw new IllegalArgumentException("Only a marked disposable loopback test database is permitted");
        }
        var source = new DriverManagerDataSource(url, System.getenv("STUDIO_DB_USER"), System.getenv("STUDIO_DB_PASSWORD"));
        var jdbc = new JdbcTemplate(source);
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("no-vendor-calls",
                Map.of("DEEPSEEK_API_KEY", "", "STUDIO_PROMPT_OPTIMIZATION_ENABLED", false)));
        var first = new ReleasePromptOptimizer(jdbc, new DataSourceTransactionManager(source), environment, JSON);
        var second = new ReleasePromptOptimizer(jdbc, new DataSourceTransactionManager(source), environment, JSON);
        equal(false, first.enabled());
        UUID owner = UUID.randomUUID();
        var owners = new ArrayList<UUID>();
        owners.add(owner);
        try {
            clear(jdbc, owners);
            for (int i = 0; i < 4; i++) first.acquire(owner);
            fails(429, () -> second.acquire(owner));
            equal(4, count(jdbc, "prompt-optimize:v1:global"));
            equal(4, count(jdbc, "prompt-optimize:v1:user:" + owner));

            clear(jdbc, owners);
            equal(4L, concurrent(first, second, java.util.Collections.nCopies(24, owner)));
            equal(4, count(jdbc, "prompt-optimize:v1:global"));
            for (int i = 0; i < 24; i++) owners.add(UUID.randomUUID());
            clear(jdbc, owners);
            equal(12L, concurrent(first, second, owners.subList(1, owners.size())));
            equal(12, count(jdbc, "prompt-optimize:v1:global"));
            // Expired buckets reset rather than trapping a user after a previous window.
            jdbc.update("UPDATE studio_auth_rate_limit SET expires_at = now() - interval '1 second' WHERE bucket_hash = ?",
                    digest("prompt-optimize:v1:global"));
            jdbc.update("UPDATE studio_auth_rate_limit SET expires_at = now() - interval '1 second' WHERE bucket_hash = ?",
                    digest("prompt-optimize:v1:user:" + owner));
            first.acquire(owner);
            equal(1, count(jdbc, "prompt-optimize:v1:global"));
        } finally {
            clear(jdbc, owners);
        }
    }

    private static long concurrent(ReleasePromptOptimizer first, ReleasePromptOptimizer second, List<UUID> owners) throws Exception {
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<java.util.concurrent.Callable<Boolean>>();
            for (int i = 0; i < owners.size(); i++) {
                var optimizer = i % 2 == 0 ? first : second;
                var owner = owners.get(i);
                tasks.add(() -> {
                    try { optimizer.acquire(owner); return true; }
                    catch (ApiException failure) { equal(429, failure.status()); return false; }
                });
            }
            long allowed = 0;
            for (var result : executor.invokeAll(tasks)) if (result.get()) allowed++;
            return allowed;
        }
    }

    private static int count(JdbcTemplate jdbc, String label) throws Exception {
        return jdbc.queryForObject("SELECT attempts FROM studio_auth_rate_limit WHERE bucket_hash = ?", Integer.class, digest(label));
    }

    private static void clear(JdbcTemplate jdbc, List<UUID> owners) throws Exception {
        jdbc.update("DELETE FROM studio_auth_rate_limit WHERE bucket_hash = ?", digest("prompt-optimize:v1:global"));
        for (UUID owner : owners) jdbc.update("DELETE FROM studio_auth_rate_limit WHERE bucket_hash = ?",
                digest("prompt-optimize:v1:user:" + owner));
    }

    private static byte[] digest(String value) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    }

    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + "; got " + actual);
    }

    private static void fails(int status, Runnable action) {
        try { action.run(); throw new AssertionError("Expected status " + status); }
        catch (ApiException failure) { equal(status, failure.status()); }
    }
}
