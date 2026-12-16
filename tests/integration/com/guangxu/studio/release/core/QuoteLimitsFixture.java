package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/** Uses real transactions and two API service instances; never makes provider requests. */
public final class QuoteLimitsFixture {
    @Configuration
    @EnableTransactionManagement
    @Import({ReleaseJobs.class, ReleaseCatalog.class, ReleaseJson.class, ReleaseCanvasProjects.class,
        ReleaseCommerce.class, ReleaseCommerceLogoStore.class, ReleaseSkillPricing.class,
        ManagedProviders.class, ProviderSecretCipher.class, ProviderHttp.class})
    static class Config {
        @Bean DriverManagerDataSource dataSource() {
            return new DriverManagerDataSource(System.getenv("STUDIO_JDBC_URL"),
                System.getenv("STUDIO_DB_USER"), System.getenv("STUDIO_DB_PASSWORD"));
        }
        @Bean JdbcTemplate jdbc(DriverManagerDataSource source) { return new JdbcTemplate(source); }
        @Bean PlatformTransactionManager transactionManager(DriverManagerDataSource source) {
            return new DataSourceTransactionManager(source);
        }
        @Bean ObjectMapper mapper() { return new ObjectMapper().findAndRegisterModules(); }
    }

    private static AnnotationConfigApplicationContext api(String alias) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().setActiveProfiles("release");
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("quote-fixture",
            Map.of("studio.release.provider-aliases", alias)));
        context.register(Config.class);
        context.refresh();
        return context;
    }

    public static void main(String[] args) throws Exception {
        String url = System.getenv("STUDIO_JDBC_URL");
        if (!"true".equals(System.getenv("STUDIO_TEST_ALLOW_DATABASE_CREATE")) || url == null
                || !url.matches("jdbc:postgresql://(127[.]0[.]0[.]1|localhost):[0-9]+/guangxu_test_[a-z0-9]+")) {
            throw new IllegalArgumentException("Only a marked disposable loopback test database is permitted");
        }
        var ownerSource = new DriverManagerDataSource(url, System.getenv("STUDIO_TEST_DB_USER"), System.getenv("STUDIO_TEST_DB_PASSWORD"));
        var owner = new JdbcTemplate(ownerSource);
        List<UUID> accounts = new ArrayList<>();
        UUID administrator = UUID.randomUUID();
        UUID provider = UUID.randomUUID();
        UUID model = UUID.randomUUID();
        String alias = "quote-" + UUID.randomUUID().toString().replace("-", "");
        try (var firstContext = api(alias); var secondContext = api(alias)) {
            ReleaseJobs first = firstContext.getBean(ReleaseJobs.class);
            ReleaseJobs second = secondContext.getBean(ReleaseJobs.class);
            owner.update("insert into studio_admin_account (id, email, name, password_hash) values (?, ?, 'Quote fixture', 'unused')",
                administrator, administrator + "@quote.example.test");
            owner.update("insert into studio_provider_connection (id, name, alias) values (?, 'Quote fixture', ?)", provider, alias);
            owner.update("""
                insert into studio_model_revision (id, created_by, provider_id, provider_model, name, tier, type,
                    cost, ratio, quality, status, mode)
                values (?, ?, ?, 'doubao-seedream-fixture', 'Quote fixture', 'BASIC', 'IMAGE', 1, '1:1', '2K', 'PUBLISHED', 'ECONOMY')
                """, model, administrator, provider);

            UUID zeroBalance = account(owner, accounts, 0);
            List<Callable<UUID>> competing = new ArrayList<>();
            for (int index = 0; index < 32; index++) {
                ReleaseJobs instance = index % 2 == 0 ? first : second;
                competing.add(() -> {
                    try { return quote(instance, zeroBalance, model); }
                    catch (ApiException rejected) {
                        equal(429, rejected.status());
                        equal("QUOTE_LIMIT_REACHED", rejected.code());
                        return null;
                    }
                });
            }
            equal(ReleaseJobs.MAX_UNUSED_QUOTES, concurrent(competing).stream().filter(java.util.Objects::nonNull).count());
            equal(ReleaseJobs.MAX_UNUSED_QUOTES, count(owner, zeroBalance));
            wallet(owner, zeroBalance, 0, 0);
            fails("QUOTE_LIMIT_REACHED", () -> quote(first, zeroBalance, model));
            UUID independent = account(owner, accounts, 0);
            quote(second, independent, model);
            wallet(owner, independent, 0, 0);

            // Consuming/canceling quotes frees pending capacity, but cannot bypass the minute limit.
            UUID funded = account(owner, accounts, 1);
            for (int index = 0; index < ReleaseJobs.QUOTES_PER_MINUTE; index++) {
                ReleaseJobs instance = index % 2 == 0 ? first : second;
                UUID quoted = quote(instance, funded, model);
                var submitted = instance.submit(funded, quoted.toString(), UUID.randomUUID().toString(), false, null, null);
                instance.cancelUser(funded, UUID.fromString(submitted.get("id").toString()));
            }
            int beforeRejected = count(owner, funded);
            fails("QUOTE_RATE_LIMITED", () -> quote(second, funded, model));
            equal(beforeRejected, count(owner, funded));
            wallet(owner, funded, 1, 0);
            owner.update("update studio_auth_rate_limit set expires_at = clock_timestamp() - interval '1 second' where bucket_hash = ?", bucket(funded));
            quote(first, funded, model);

            UUID cleanup = account(owner, accounts, 0);
            UUID busy = account(owner, accounts, 0);
            UUID fresh = insertQuote(owner, cleanup, model, false);
            UUID referenced = insertQuote(owner, cleanup, model, true);
            owner.update("""
                insert into studio_generation_task (id, account_id, quote_id, idempotency_key, status, completed_at, generation_plan)
                values (?, ?, ?, ?, 'FAILED', clock_timestamp(), 'FREE')
                """, UUID.randomUUID(), cleanup, referenced, UUID.randomUUID().toString());
            for (int index = 0; index < ReleaseJobs.QUOTE_CLEANUP_BATCH + 17; index++) insertQuote(owner, cleanup, model, true);
            UUID busyQuote = insertQuote(owner, busy, model, true);

            // Holding the same wallet lock as submission forces cleanup to skip that account.
            try (Connection held = firstContext.getBean(DriverManagerDataSource.class).getConnection()) {
                held.setAutoCommit(false);
                try (var statement = held.prepareStatement("select account_id from studio_wallet where account_id = ? for update")) {
                    statement.setObject(1, busy);
                    try (var rows = statement.executeQuery()) { if (!rows.next()) throw new AssertionError("Missing fixture wallet"); }
                }
                int removed = second.deleteExpiredQuotes();
                equal(ReleaseJobs.QUOTE_CLEANUP_BATCH, removed);
                equal(true, exists(owner, busyQuote));
                equal(true, exists(owner, referenced));
                equal(true, exists(owner, fresh));
                held.rollback();
            }
            List<Callable<Integer>> cleanups = new ArrayList<>();
            for (int index = 0; index < 6; index++) cleanups.add((index % 2 == 0 ? first : second)::deleteExpiredQuotes);
            concurrent(cleanups);
            equal(false, exists(owner, busyQuote));
            equal(true, exists(owner, referenced));
            equal(true, exists(owner, fresh));
            equal(2, count(owner, cleanup));

            // An account can obtain fresh quotes after its old unused quotes expire, even at zero balance.
            owner.update("update studio_generation_quote set expires_at = clock_timestamp() - interval '1 second' where account_id = ?", zeroBalance);
            quote(first, zeroBalance, model);
            equal(1, count(owner, zeroBalance));
            wallet(owner, zeroBalance, 0, 0);
            System.out.println("Quote limits, multi-instance concurrency, zero-balance access and bounded expiry cleanup passed");
        } finally {
            // Delete only this fixture's UUID-owned data in the validated disposable database.
            for (UUID account : accounts) {
                owner.update("delete from studio_wallet_ledger where account_id = ?", account);
                owner.update("delete from studio_generation_task where account_id = ?", account);
                owner.update("delete from studio_generation_quote where account_id = ?", account);
                owner.update("delete from studio_wallet where account_id = ?", account);
                owner.update("delete from studio_account where id = ?", account);
                owner.update("delete from studio_auth_rate_limit where bucket_hash = ?", bucket(account));
            }
            owner.update("delete from studio_model_revision where id = ?", model);
            owner.update("delete from studio_provider_connection where id = ?", provider);
            owner.update("delete from studio_admin_account where id = ?", administrator);
        }
    }

    private static UUID account(JdbcTemplate owner, List<UUID> created, int credits) {
        UUID account = UUID.randomUUID();
        created.add(account);
        owner.update("insert into studio_account (id, email, name, password_hash) values (?, ?, 'Quote fixture', 'unused')",
            account, account + "@quote.example.test");
        owner.update("insert into studio_wallet (account_id, plan, credits) values (?, 'PRO', ?)", account, credits);
        return account;
    }

    private static UUID quote(ReleaseJobs jobs, UUID account, UUID model) {
        return UUID.fromString(jobs.quote(account, "IMAGE", "ECONOMY", model.toString(), "Synthetic quote fixture",
            Map.of("ratio", "1:1", "quality", "2K", "quantity", 1)).get("id").toString());
    }

    private static UUID insertQuote(JdbcTemplate owner, UUID account, UUID model, boolean expired) {
        UUID id = UUID.randomUUID();
        owner.update("""
            insert into studio_generation_quote (id, account_id, model_id, model_version, prompt, params, points, expires_at, generation_mode)
            values (?, ?, ?, 1, 'Synthetic quote cleanup fixture', '{}'::jsonb, 1,
                clock_timestamp() + (? * interval '1 minute'), 'ECONOMY')
            """, id, account, model, expired ? -1 : 5);
        return id;
    }

    private static int count(JdbcTemplate owner, UUID account) {
        return owner.queryForObject("select count(*) from studio_generation_quote where account_id = ?", Integer.class, account);
    }

    private static boolean exists(JdbcTemplate owner, UUID quote) {
        return Boolean.TRUE.equals(owner.queryForObject("select exists(select 1 from studio_generation_quote where id = ?)", Boolean.class, quote));
    }

    private static void wallet(JdbcTemplate owner, UUID account, int credits, int held) {
        Map<String, Object> actual = owner.queryForMap("select credits, held from studio_wallet where account_id = ?", account);
        equal(credits, ((Number) actual.get("credits")).intValue());
        equal(held, ((Number) actual.get("held")).intValue());
    }

    private static byte[] bucket(UUID account) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(("generation-quote:v1:user:" + account).getBytes(StandardCharsets.UTF_8));
    }

    private static <T> List<T> concurrent(List<Callable<T>> actions) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<T> result = new ArrayList<>();
            for (var future : executor.invokeAll(actions)) result.add(future.get());
            return result;
        }
    }

    private static void fails(String code, Runnable action) {
        try { action.run(); throw new AssertionError("Expected failure " + code); }
        catch (ApiException rejected) { equal(429, rejected.status()); equal(code, rejected.code()); }
    }

    private static void equal(Object expected, Object actual) {
        if (expected instanceof Number left && actual instanceof Number right && left.longValue() == right.longValue()) return;
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + "; got " + actual);
    }
}
