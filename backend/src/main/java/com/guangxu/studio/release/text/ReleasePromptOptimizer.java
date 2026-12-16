package com.guangxu.studio.release.text;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.core.ManagedProviders;
import com.guangxu.studio.release.core.ProviderHttp;
import com.guangxu.studio.release.core.ProviderSecretCipher;
import com.guangxu.studio.release.core.ReleaseAmount;
import com.guangxu.studio.release.core.ReleaseBilling;
import com.guangxu.studio.release.core.ReleaseCatalog;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile("release & user-api")
final class ReleasePromptOptimizer {
    private record Route(UUID model, UUID provider, String providerModel, BigDecimal points, ManagedProviders.Connection connection) {}
    private record Reservation(Route route, UUID usage, String key, String replay) {
        @Override public String toString() { return "Prompt reservation"; }
    }
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final DeepSeekPromptClient legacyClient;
    private final boolean featureEnabled;
    private final boolean legacyEnabled;
    private final boolean enterpriseDiscountAddons;
    private final ReleaseCatalog catalog;
    private final ManagedProviders providers;
    private final ManagedPromptClient managedClient;
    private final PromptUsage billing;
    private final ProviderSecretCipher resultSecrets;

    /** Used by the isolated rate-limit fixture; no provider configuration or calls are needed there. */
    ReleasePromptOptimizer(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
            Environment environment, ObjectMapper mapper) {
        this(jdbc, transactionManager, environment, mapper, null, null, null,
            new ProviderSecretCipher(environment.getProperty("STUDIO_PROVIDER_MASTER_KEY", "")));
    }

    @Autowired
    ReleasePromptOptimizer(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
            Environment environment, ObjectMapper mapper, ReleaseCatalog catalog, ManagedProviders providers,
            ProviderHttp http, ProviderSecretCipher resultSecrets) {
        this.jdbc = jdbc;
        transactions = new TransactionTemplate(transactionManager);
        transactions.setTimeout(3);
        String apiKey = environment.getProperty("DEEPSEEK_API_KEY", "").strip();
        featureEnabled = environment.getProperty("STUDIO_PROMPT_OPTIMIZATION_ENABLED", Boolean.class, true);
        enterpriseDiscountAddons = environment.getProperty("STUDIO_ENTERPRISE_DISCOUNT_ADDONS", Boolean.class, false);
        legacyEnabled = !apiKey.isEmpty();
        legacyClient = new DeepSeekPromptClient(apiKey, mapper);
        this.catalog = catalog;
        this.providers = providers;
        managedClient = new ManagedPromptClient(http, mapper);
        billing = new PromptUsage(jdbc, transactionManager);
        this.resultSecrets = resultSecrets;
    }

    boolean enabled() {
        if (!featureEnabled) return false;
        if (!hasConfiguration()) return legacyEnabled;
        // Public capabilities expose one boolean, never a provider name, route, model ID, or price.
        return jdbc.query("""
            select distinct m.provider_id from studio_model_revision m
            join studio_provider_connection p on p.id = m.provider_id
            where m.type = 'PROMPT' and m.status = 'PUBLISHED' and m.provider_version = p.route_version
                and p.api_mode is not null and p.enabled and p.credential_cipher is not null
            """, (row, index) -> row.getObject(1, UUID.class)).stream().anyMatch(providers::configured);
    }

    Map<String, Object> pricing(UUID account) {
        requireFeature();
        return transactions.execute(status -> {
            if (catalog != null) catalog.lockForRead();
            Route route = route(account);
            return Map.of("enabled", true, "points", billedPoints(account, route.points()));
        });
    }

    private BigDecimal billedPoints(UUID account, BigDecimal listPoints) {
        if (!enterpriseDiscountAddons || !ReleaseBilling.enterprise(jdbc, account)) return listPoints;
        return listPoints.multiply(new BigDecimal("0.625")).setScale(2, RoundingMode.HALF_UP);
    }

    String optimize(UUID accountId, String prompt, String type) {
        return optimize(accountId, prompt, type, null);
    }

    String optimize(UUID accountId, String prompt, String type, BigDecimal expectedPoints) {
        // Backwards-compatible internal entry point for isolated fixtures, never used by HTTP.
        return execute(accountId, prompt, type, expectedPoints, null);
    }

    String optimize(UUID accountId, String prompt, String type, BigDecimal expectedPoints, String requestKey) {
        if (requestKey == null || !requestKey.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new ApiException(400, "INVALID_IDEMPOTENCY_KEY", "请提供有效的优化提交标识");
        }
        return execute(accountId, prompt, type, expectedPoints, requestKey);
    }

    private String execute(UUID accountId, String prompt, String type, BigDecimal expectedPoints, String requestKey) {
        String validPrompt = validate(prompt, type);
        byte[] fingerprint = requestKey == null ? null : requestFingerprint(validPrompt, type, expectedPoints);
        Reservation reserved;
        try {
            reserved = transactions.execute(status -> {
                if (catalog != null) catalog.lockForRead();
                billing.lockAccount(accountId);
                if (requestKey != null) {
                    String replay = billing.replay(accountId, requestKey, fingerprint, resultSecrets);
                    if (replay != null) return new Reservation(null, null, null, replay);
                    if (!resultSecrets.available()) throw unavailable();
                }
                requireFeature();
                Route route = route(accountId);
                BigDecimal points = billedPoints(accountId, route.points());
                if (expectedPoints == null ? points.signum() != 0 : expectedPoints.compareTo(points) != 0) {
                    throw new ApiException(409, "PROMPT_PRICE_CHANGED", "提示词优化价格已变化，请重新确认");
                }
                // Only a new, authorized, price-confirmed request consumes call capacity.
                acquire(accountId);
                // Snapshot endpoint and credential under the same catalog lock. A concurrent host/key
                // change must not send a newly rotated credential to the previous destination.
                String key = null;
                if (route.connection() != null) {
                    try { key = providers.readKey(route.provider()); }
                    catch (RuntimeException unavailableCredential) { throw unavailable(); }
                }
                return new Reservation(route, billing.reserve(accountId, route.model(), points, requestKey, fingerprint), key, null);
            });
        } catch (DataAccessException | TransactionException failure) {
            throw unavailable();
        }
        if (reserved.replay() != null) return reserved.replay();
        final String result;
        try {
            Route route = reserved.route();
            if (route.connection() == null) {
                result = legacyClient.optimize(validPrompt, type);
            } else {
                result = managedClient.optimize(route.connection(), route.providerModel(), reserved.key(), validPrompt, type);
            }
        } catch (RuntimeException failure) {
            release(reserved.usage());
            if (requestKey != null) throw PromptUsage.failed();
            if (failure instanceof ApiException safe) throw safe;
            throw unavailable();
        }
        try {
            boolean captured = requestKey == null ? billing.settle(reserved.usage(), true)
                : billing.complete(reserved.usage(), result, resultSecrets);
            if (!captured) {
                if (requestKey != null) throw PromptUsage.failed();
                throw new ApiException(409, "PROMPT_REQUEST_EXPIRED", "本次优化已失效，请重新发起");
            }
        } catch (DataAccessException | TransactionException failure) {
            // The expiry worker will release an unresolved hold; never return an unconfirmed billable result.
            throw unavailable();
        }
        return result;
    }

    private boolean hasConfiguration() {
        return catalog != null && catalog.hasPromptConfiguration();
    }

    private Route route(UUID account) {
        if (!hasConfiguration()) {
            if (legacyEnabled) return new Route(null, null, null, BigDecimal.ZERO, null);
            throw new ApiException(503, "PROMPT_OPTIMIZATION_DISABLED", "提示词优化暂未开放");
        }
        var candidates = catalog.promptCandidates(account);
        if (candidates.isEmpty()) {
            throw new ApiException(403, "PROMPT_MODEL_UNAVAILABLE", "当前账户暂未开通提示词优化");
        }
        ReleaseCatalog.Model selected = candidates.getFirst();
        ManagedProviders.Connection connection = providers.find(selected.providerId())
                .orElseThrow(ReleasePromptOptimizer::unavailable);
        return new Route(selected.id(), selected.providerId(), selected.providerModel(), selected.cost(), connection);
    }

    private void requireFeature() {
        if (!featureEnabled) throw new ApiException(503, "PROMPT_OPTIMIZATION_DISABLED", "提示词优化暂未开放");
    }

    private void release(UUID usage) {
        try { billing.settle(usage, false); }
        catch (DataAccessException | TransactionException failure) { throw unavailable(); }
    }

    @Scheduled(fixedDelayString = "${studio.prompt.recovery-delay-ms:15000}")
    void recoverExpired() {
        try { billing.recoverExpired(); billing.clearExpiredResults(); }
        catch (DataAccessException | TransactionException failure) {
            // A subsequent pass retries. No credential, prompt text, or upstream body is logged.
        }
    }

    private static ApiException unavailable() {
        return new ApiException(503, "PROMPT_OPTIMIZATION_UNAVAILABLE", "提示词优化暂不可用，请稍后再试");
    }

    static String validate(String prompt, String type) {
        if (prompt == null || prompt.length() > 2000 || prompt.isBlank()
                || prompt.codePoints().anyMatch(character ->
                    (Character.isISOControl(character) && character != '\n' && character != '\r' && character != '\t')
                        || Character.getType(character) == Character.SURROGATE)) {
            throw new ApiException(400, "INVALID_REQUEST", "请输入 1 至 2000 个字符的提示词");
        }
        if (!"IMAGE".equals(type) && !"VIDEO".equals(type)) {
            throw new ApiException(400, "INVALID_REQUEST", "请选择图片或视频生成类型");
        }
        return prompt.strip();
    }

    void acquire(UUID accountId) {
        try {
            // Always lock the global bucket first. Both counters commit together across API instances.
            transactions.executeWithoutResult(status -> {
                acquireBucket("prompt-optimize:v1:global", 12);
                acquireBucket("prompt-optimize:v1:user:" + accountId, 4);
            });
        } catch (DataAccessException | TransactionException failure) {
            throw new ApiException(503, "PROMPT_OPTIMIZATION_UNAVAILABLE", "提示词优化暂不可用，请稍后再试");
        }
    }

    private void acquireBucket(String label, int limit) {
        boolean allowed = !jdbc.query("""
                INSERT INTO studio_auth_rate_limit AS bucket (bucket_hash, attempts, expires_at)
                VALUES (?, 1, now() + interval '60 seconds')
                ON CONFLICT (bucket_hash) DO UPDATE SET
                    attempts = CASE WHEN bucket.expires_at <= now() THEN 1 ELSE bucket.attempts + 1 END,
                    expires_at = CASE WHEN bucket.expires_at <= now() THEN excluded.expires_at ELSE bucket.expires_at END
                WHERE bucket.expires_at <= now() OR bucket.attempts < ?
                RETURNING attempts
                """, (rs, row) -> rs.getInt(1), digest(label), limit).isEmpty();
        if (!allowed) {
            throw new ApiException(429, "PROMPT_OPTIMIZATION_RATE_LIMITED", "优化请求较多，请一分钟后再试");
        }
    }

    private static byte[] digest(String label) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(label.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable");
        }
    }

    static byte[] requestFingerprint(String prompt, String type, BigDecimal expectedPoints) {
        // NUL cannot occur in a validated draft/type, so these fields have an unambiguous encoding.
        String amount = expectedPoints == null ? "null" : ReleaseAmount.text(expectedPoints);
        return digest(type + "\u0000" + amount + "\u0000" + prompt);
    }
}
