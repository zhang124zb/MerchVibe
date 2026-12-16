package com.guangxu.studio.release.text;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.core.ProviderSecretCipher;
import com.guangxu.studio.release.core.ReleaseAmount;
import com.guangxu.studio.release.core.ReleaseBilling;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Billing records contain identifiers and amounts, never a draft or a provider credential. */
final class PromptUsage {
    static final BigDecimal MAX_PRICE = BigDecimal.valueOf(10000);

    private record Usage(UUID account, BigDecimal points, String status, boolean fresh, boolean idempotent) {}
    private record Request(UUID id, String status, byte[] fingerprint, byte[] response, boolean fresh) {}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    PromptUsage(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        transactions = new TransactionTemplate(manager);
        transactions.setTimeout(3);
    }

    /** Call inside a transaction, before selecting a route, to serialize plan changes with eligibility checks. */
    void lockAccount(UUID account) {
        List<Integer> wallets = jdbc.query("""
            select 1 from studio_wallet w join studio_account a on a.id = w.account_id
            where w.account_id = ? and a.enabled for update of w
            """, (row, index) -> row.getInt(1), account);
        if (wallets.isEmpty()) throw new ApiException(403, "PROMPT_MODEL_UNAVAILABLE", "当前账户暂未开通提示词优化");
    }

    UUID reserve(UUID account, UUID model, BigDecimal points) {
        return reserve(account, model, points, null, null);
    }

    /** Caller holds the wallet lock before checking replay and reserving a new request. */
    UUID reserve(UUID account, UUID model, BigDecimal price, String requestKey, byte[] fingerprint) {
        BigDecimal points = ReleaseAmount.exact(price);
        if (points.signum() < 0 || points.compareTo(MAX_PRICE) > 0) throw new IllegalArgumentException("Invalid optimization price");
        if ((requestKey == null) != (fingerprint == null) || (fingerprint != null && fingerprint.length != 32)) {
            throw new IllegalArgumentException("Invalid prompt request identity");
        }
        return transactions.execute(status -> {
            lockAccount(account);
            ReleaseBilling.expire(jdbc, account);
            BigDecimal available = jdbc.queryForObject("select credits - held from studio_wallet where account_id = ?", BigDecimal.class, account);
            if (available.compareTo(points) < 0) throw new ApiException(409, "INSUFFICIENT_POINTS", "可用余额不足");
            UUID id = UUID.randomUUID();
            jdbc.update("""
                    insert into studio_prompt_usage (id, account_id, model_id, points, request_key, request_fingerprint)
                    values (?, ?, ?, ?, ?, ?)
                    """, id, account, model, points, requestKey, fingerprint);
            if (points.signum() > 0) {
                jdbc.update("update studio_wallet set held = held + ? where account_id = ?", points, account);
                jdbc.update("""
                    insert into studio_wallet_ledger (account_id, prompt_usage_id, operation, amount)
                    values (?, ?, 'HOLD', ?)
                    """, account, id, points);
            }
            return id;
        });
    }

    /** Returns null only for a new key. Replays never select another route or reserve more points. */
    String replay(UUID account, String requestKey, byte[] fingerprint, ProviderSecretCipher secrets) {
        List<Request> requests = jdbc.query("""
            select id, status, request_fingerprint, result_cipher,
                result_expires_at > clock_timestamp() from studio_prompt_usage
            where account_id = ? and request_key = ?
            """, (row, index) -> new Request(row.getObject(1, UUID.class), row.getString(2), row.getBytes(3), row.getBytes(4), row.getBoolean(5)),
                account, requestKey);
        if (requests.isEmpty()) return null;
        Request request = requests.getFirst();
        if (!MessageDigest.isEqual(request.fingerprint(), fingerprint)) {
            throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "此提交标识已用于其他优化请求");
        }
        return switch (request.status()) {
            case "HELD" -> throw new ApiException(409, "PROMPT_REQUEST_IN_PROGRESS", "本次优化仍在处理中，请使用原提交标识稍后查询");
            case "FAILED" -> throw failed();
            case "SUCCEEDED" -> {
                if (!request.fresh() || request.response() == null) {
                    throw new ApiException(410, "PROMPT_RESULT_EXPIRED", "本次优化结果已过期；原提交标识不会再次扣费");
                }
                yield secrets.decryptResult(request.id(), request.response());
            }
            default -> throw new IllegalStateException("Unknown prompt request status");
        };
    }

    boolean complete(UUID id, String result, ProviderSecretCipher secrets) {
        // Encryption must succeed before a transaction can capture points or expose the result.
        return settle(id, true, secrets.encryptResult(id, result));
    }

    /** Repeated settlement is harmless; a late response cannot charge an already expired/released request. */
    boolean settle(UUID id, boolean success) {
        return settle(id, success, null);
    }

    private boolean settle(UUID id, boolean success, byte[] encryptedResult) {
        return Boolean.TRUE.equals(transactions.execute(status -> {
            List<Usage> prior = usage(id, false);
            if (prior.isEmpty()) return false;
            // Every prompt settlement locks wallet before usage; concurrent expiry and completion share this order.
            UUID account = prior.getFirst().account();
            jdbc.queryForObject("select account_id from studio_wallet where account_id = ? for update", UUID.class, account);
            Usage current = usage(id, true).getFirst();
            if (!"HELD".equals(current.status())) return "SUCCEEDED".equals(current.status());
            boolean capture = success && current.fresh();
            if (capture && current.idempotent()) {
                if (encryptedResult == null) throw new IllegalArgumentException("An idempotent success needs an encrypted result");
                jdbc.update("""
                    update studio_prompt_usage set status = 'SUCCEEDED', completed_at = clock_timestamp(),
                        result_cipher = ?, result_expires_at = clock_timestamp() + interval '24 hours' where id = ?
                    """, encryptedResult, id);
            } else {
                jdbc.update("update studio_prompt_usage set status = ?, completed_at = clock_timestamp() where id = ?",
                        capture ? "SUCCEEDED" : "FAILED", id);
            }
            if (current.points().signum() > 0) {
                int changed = jdbc.update("""
                    update studio_wallet set held = held - ?, credits = credits - ?
                    where account_id = ? and held >= ?
                    """, current.points(), capture ? current.points() : BigDecimal.ZERO, account, current.points());
                if (changed != 1) throw new IllegalStateException("Prompt billing invariant failed");
                jdbc.update("""
                    insert into studio_wallet_ledger (account_id, prompt_usage_id, operation, amount)
                    values (?, ?, ?, ?)
                    """, account, id, capture ? "CAPTURE" : "RELEASE", current.points());
            }
            return capture;
        }));
    }

    private List<Usage> usage(UUID id, boolean lock) {
        return jdbc.query("""
            select account_id, points, status, expires_at > clock_timestamp(), request_key is not null
            from studio_prompt_usage where id = ?
            """ + (lock ? " for update" : ""),
                (row, index) -> new Usage(row.getObject(1, UUID.class), row.getBigDecimal(2), row.getString(3),
                    row.getBoolean(4), row.getBoolean(5)), id);
    }

    void recoverExpired() {
        List<UUID> expired = jdbc.query("""
            select id from studio_prompt_usage where status = 'HELD' and expires_at <= clock_timestamp()
            order by expires_at, id limit 100
            """, (row, index) -> row.getObject(1, UUID.class));
        for (UUID id : expired) settle(id, false);
    }

    void clearExpiredResults() {
        // Keep the request key/fingerprint as a tombstone; an expired retry can never become a new charge.
        transactions.executeWithoutResult(status -> jdbc.update("""
            update studio_prompt_usage set result_cipher = null where id in (
                select id from studio_prompt_usage
                where result_cipher is not null and result_expires_at <= clock_timestamp()
                order by result_expires_at, id limit 100 for update skip locked
            )
            """));
    }

    static ApiException failed() {
        return new ApiException(502, "PROMPT_REQUEST_FAILED", "本次优化未完成，冻结余额已释放。重新优化请使用新的提交标识");
    }
}
