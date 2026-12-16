package com.guangxu.studio.release.text;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.core.ProviderSecretCipher;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** No provider requests: exercises real request uniqueness, wallet transactions and encrypted replay. */
public final class PromptIdempotencyFixture {
    public static void main(String[] args) throws Exception {
        byte[] master = new byte[32];
        new SecureRandom().nextBytes(master);
        String configuredKey = Base64.getEncoder().encodeToString(master);
        ProviderSecretCipher secrets = new ProviderSecretCipher(configuredKey);
        UUID identifier = UUID.randomUUID();
        byte[] ciphertext = secrets.encryptResult(identifier, "Synthetic optimized result");
        equal("Synthetic optimized result", secrets.decryptResult(identifier, ciphertext));
        fails(503, "PROVIDER_SECRET_UNAVAILABLE", () -> secrets.decrypt(identifier, ciphertext));
        fails(503, "PROVIDER_SECRET_UNAVAILABLE", () -> secrets.decryptResult(UUID.randomUUID(), ciphertext));
        if (args.length > 0 && "database".equals(args[0])) databaseChecks(configuredKey, secrets);
        System.out.println("Prompt request idempotency and encrypted replay checks passed");
    }

    private static void databaseChecks(String configuredKey, ProviderSecretCipher secrets) throws Exception {
        String url = System.getenv("STUDIO_JDBC_URL");
        if (!"true".equals(System.getenv("STUDIO_TEST_ALLOW_DATABASE_CREATE")) || url == null
                || !url.matches("jdbc:postgresql://(127[.]0[.]0[.]1|localhost):[0-9]+/guangxu_test_[a-z0-9]+")) {
            throw new IllegalArgumentException("Only a marked disposable loopback test database is permitted");
        }
        var source = new DriverManagerDataSource(url, System.getenv("STUDIO_DB_USER"), System.getenv("STUDIO_DB_PASSWORD"));
        var jdbc = new JdbcTemplate(source);
        var owner = new JdbcTemplate(new DriverManagerDataSource(url, System.getenv("STUDIO_TEST_DB_USER"), System.getenv("STUDIO_TEST_DB_PASSWORD")));
        var firstManager = new DataSourceTransactionManager(source);
        var secondManager = new DataSourceTransactionManager(source);
        var first = new PromptUsage(jdbc, firstManager);
        var second = new PromptUsage(jdbc, secondManager);
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("idempotency-fixture-no-network", Map.of(
            "DEEPSEEK_API_KEY", "", "STUDIO_PROMPT_OPTIMIZATION_ENABLED", false, "STUDIO_PROVIDER_MASTER_KEY", configuredKey)));
        var optimizer = new ReleasePromptOptimizer(jdbc, firstManager, environment, new ObjectMapper());
        List<UUID> accounts = new ArrayList<>();
        String constraint = "fixture_prompt_result_" + UUID.randomUUID().toString().replace("-", "");
        try {
            UUID user = account(owner, accounts, 100);
            String draft = "A product draft";
            BigDecimal points = new BigDecimal("25.50");
            String requestKey = UUID.randomUUID().toString();
            byte[] fingerprint = ReleasePromptOptimizer.requestFingerprint(draft, "IMAGE", points);
            byte[] legacyFingerprint = MessageDigest.getInstance("SHA-256")
                .digest(("IMAGE\u000025\u0000" + draft).getBytes(StandardCharsets.UTF_8));
            if (!Arrays.equals(legacyFingerprint, ReleasePromptOptimizer.requestFingerprint(draft, "IMAGE", new BigDecimal("25.00")))) {
                throw new AssertionError("Stored integer-price request fingerprints must remain valid");
            }
            List<Callable<UUID>> attempts = new ArrayList<>();
            for (int index = 0; index < 12; index++) {
                PromptUsage billing = index % 2 == 0 ? first : second;
                var tx = new TransactionTemplate(index % 2 == 0 ? firstManager : secondManager);
                attempts.add(() -> {
                    try {
                        return tx.execute(status -> {
                            billing.lockAccount(user);
                            equal(null, billing.replay(user, requestKey, fingerprint, secrets));
                            return billing.reserve(user, null, points, requestKey, fingerprint);
                        });
                    } catch (ApiException inProgress) {
                        equal(409, inProgress.status());
                        equal("PROMPT_REQUEST_IN_PROGRESS", inProgress.code());
                        return null;
                    }
                });
            }
            List<UUID> created = concurrent(attempts).stream().filter(java.util.Objects::nonNull).toList();
            equal(1, created.size());
            UUID usage = created.getFirst();
            wallet(owner, user, "100.00", "25.50");
            ledger(owner, usage, "HOLD", 1);
            fails(409, "PROMPT_REQUEST_IN_PROGRESS", () -> optimizer.optimize(user, draft, "IMAGE", points, requestKey));
            fails(409, "IDEMPOTENCY_CONFLICT", () -> optimizer.optimize(user, "Another draft", "IMAGE", points, requestKey));
            equal(true, second.complete(usage, "优化后的商品摄影提示词", secrets));
            wallet(owner, user, "74.50", "0.00");
            ledger(owner, usage, "CAPTURE", 1);
            equal("优化后的商品摄影提示词", optimizer.optimize(user, "  " + draft + "  ", "IMAGE", new BigDecimal("25.5"), requestKey));
            List<Callable<String>> replays = new ArrayList<>();
            for (int index = 0; index < 8; index++) replays.add(() -> optimizer.optimize(user, draft, "IMAGE", points, requestKey));
            for (String result : concurrent(replays)) equal("优化后的商品摄影提示词", result);
            wallet(owner, user, "74.50", "0.00");
            equal(1, owner.queryForObject("select count(*) from studio_prompt_usage where account_id = ?", Integer.class, user));
            equal(0, owner.queryForObject("select count(*) from studio_auth_rate_limit where bucket_hash = ?", Integer.class,
                java.security.MessageDigest.getInstance("SHA-256").digest(("prompt-optimize:v1:user:" + user).getBytes(StandardCharsets.UTF_8))));
            byte[] stored = owner.queryForObject("select result_cipher from studio_prompt_usage where id = ?", byte[].class, usage);
            if (new String(stored, StandardCharsets.UTF_8).contains("优化后的商品摄影提示词")) throw new AssertionError("Result persisted as plaintext");
            fails(409, "IDEMPOTENCY_CONFLICT", () -> optimizer.optimize(user, draft, "VIDEO", points, requestKey));
            fails(409, "IDEMPOTENCY_CONFLICT", () -> optimizer.optimize(user, draft, "IMAGE", points.add(BigDecimal.ONE), requestKey));
            fails(400, "INVALID_IDEMPOTENCY_KEY", () -> optimizer.optimize(user, draft, "IMAGE", points, null));
            fails(400, "INVALID_IDEMPOTENCY_KEY", () -> optimizer.optimize(user, draft, "IMAGE", points, "bad\nkey"));

            // A key is scoped to one account and a terminal failure can never be resubmitted as a new call.
            UUID other = account(owner, accounts, 100);
            UUID failed = second.reserve(other, null, points, requestKey, fingerprint);
            equal(false, first.settle(failed, false));
            fails(502, "PROMPT_REQUEST_FAILED", () -> optimizer.optimize(other, draft, "IMAGE", points, requestKey));
            wallet(owner, other, "100.00", "0.00");
            ledger(owner, failed, "RELEASE", 1);
            ledger(owner, failed, "CAPTURE", 0);

            String timedKey = UUID.randomUUID().toString();
            UUID timed = first.reserve(other, null, points, timedKey, fingerprint);
            owner.update("update studio_prompt_usage set expires_at = clock_timestamp() - interval '1 second' where id = ?", timed);
            second.recoverExpired();
            fails(502, "PROMPT_REQUEST_FAILED", () -> optimizer.optimize(other, draft, "IMAGE", points, timedKey));
            ledger(owner, timed, "RELEASE", 1);

            // Failure to persist a result must roll back both the result and the points capture.
            String atomicKey = UUID.randomUUID().toString();
            UUID atomic = first.reserve(other, null, points, atomicKey, fingerprint);
            owner.execute("alter table studio_wallet_ledger add constraint " + constraint
                + " check (prompt_usage_id <> '" + atomic + "'::uuid or operation <> 'CAPTURE')");
            try { second.complete(atomic, "Atomic result", secrets); throw new AssertionError("Injected write failure was ignored"); }
            catch (DataAccessException expected) { /* Transaction rolls back before exposing a result. */ }
            wallet(owner, other, "100.00", "25.50");
            ledger(owner, atomic, "CAPTURE", 0);
            equal("HELD", owner.queryForObject("select status from studio_prompt_usage where id = ?", String.class, atomic));
            equal(null, owner.queryForObject("select result_cipher from studio_prompt_usage where id = ?", byte[].class, atomic));
            owner.execute("alter table studio_wallet_ledger drop constraint " + constraint);
            equal(true, first.complete(atomic, "Atomic result", secrets));
            equal("Atomic result", optimizer.optimize(other, draft, "IMAGE", points, atomicKey));
            wallet(owner, other, "74.50", "0.00");
            ledger(owner, atomic, "CAPTURE", 1);
            byte[] tampered = owner.queryForObject("select result_cipher from studio_prompt_usage where id = ?", byte[].class, atomic);
            tampered[tampered.length - 1] ^= 1;
            owner.update("update studio_prompt_usage set result_cipher = ? where id = ?", tampered, atomic);
            fails(503, "PROVIDER_SECRET_UNAVAILABLE", () -> optimizer.optimize(other, draft, "IMAGE", points, atomicKey));
            wallet(owner, other, "74.50", "0.00");
            ledger(owner, atomic, "CAPTURE", 1);

            owner.update("update studio_prompt_usage set result_expires_at = clock_timestamp() - interval '1 second' where id = ?", usage);
            fails(410, "PROMPT_RESULT_EXPIRED", () -> optimizer.optimize(user, draft, "IMAGE", points, requestKey));
            second.clearExpiredResults();
            equal(null, owner.queryForObject("select result_cipher from studio_prompt_usage where id = ?", byte[].class, usage));
            equal(requestKey, owner.queryForObject("select request_key from studio_prompt_usage where id = ?", String.class, usage));
            fails(410, "PROMPT_RESULT_EXPIRED", () -> optimizer.optimize(user, draft, "IMAGE", points, requestKey));
            wallet(owner, user, "74.50", "0.00");
        } finally {
            owner.execute("alter table studio_wallet_ledger drop constraint if exists " + constraint);
            for (UUID account : accounts) {
                owner.update("delete from studio_wallet_ledger where account_id = ?", account);
                owner.update("delete from studio_prompt_usage where account_id = ?", account);
                owner.update("delete from studio_wallet where account_id = ?", account);
                owner.update("delete from studio_account where id = ?", account);
            }
        }
    }

    private static UUID account(JdbcTemplate owner, List<UUID> created, int credits) {
        UUID account = UUID.randomUUID();
        created.add(account);
        owner.update("insert into studio_account (id, email, name, password_hash) values (?, ?, 'Idempotency fixture', 'unused')",
            account, account + "@idempotency.example.test");
        owner.update("insert into studio_wallet (account_id, credits) values (?, ?)", account, credits);
        return account;
    }

    private static void wallet(JdbcTemplate owner, UUID account, String credits, String held) {
        Map<String, Object> actual = owner.queryForMap("select credits, held from studio_wallet where account_id = ?", account);
        equal(0, new BigDecimal(credits).compareTo((BigDecimal) actual.get("credits")));
        equal(0, new BigDecimal(held).compareTo((BigDecimal) actual.get("held")));
    }

    private static void ledger(JdbcTemplate owner, UUID usage, String operation, int expected) {
        equal(expected, owner.queryForObject("select count(*) from studio_wallet_ledger where prompt_usage_id = ? and operation = ?",
            Integer.class, usage, operation));
    }

    private static <T> List<T> concurrent(List<Callable<T>> actions) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<T> result = new ArrayList<>();
            for (var future : executor.invokeAll(actions)) result.add(future.get());
            return result;
        }
    }

    private static void fails(int status, String code, Runnable action) {
        try { action.run(); throw new AssertionError("Expected failure " + code); }
        catch (ApiException rejected) { equal(status, rejected.status()); equal(code, rejected.code()); }
    }

    private static void equal(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + "; got " + actual);
    }
}
