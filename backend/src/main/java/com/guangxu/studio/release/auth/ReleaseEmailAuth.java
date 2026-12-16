package com.guangxu.studio.release.auth;

import com.guangxu.studio.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Profile("release & user-api")
class ReleaseEmailAuth {
    enum Purpose { REGISTER, RESET }

    record Options(boolean registrationEnabled, boolean passwordResetEnabled) {}
    private record AccountCredential(UUID accountId, String passwordHash, boolean enabled) {}
    private record Challenge(UUID accountId, byte[] credentialFingerprint, byte[] codeHash, int failedAttempts) {}

    private static final int MAX_CODE_ATTEMPTS = 5;
    private static final Duration SOURCE_WINDOW = Duration.ofMinutes(10);
    private static final Duration MAILBOX_WINDOW = Duration.ofHours(1);
    private static final Duration COOLDOWN = Duration.ofSeconds(60);
    private static final String MAC_ALGORITHM = "HmacSHA256";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final ReleaseIdentity identity;
    private final ReleaseVerificationMail mail;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
    private final Options options;
    private final SecretKeySpec hmacKey;

    ReleaseEmailAuth(JdbcTemplate db, PlatformTransactionManager manager, ReleaseIdentity identity,
                     ReleaseVerificationMail mail,
                     @Value("${studio.release.registration-enabled:false}") boolean registrationEnabled,
                     @Value("${studio.release.password-reset-enabled:false}") boolean passwordResetEnabled,
                     @Value("${studio.release.email-verification-key:}") String verificationKey) {
        this.db = db;
        this.transactions = new TransactionTemplate(manager);
        this.identity = identity;
        this.mail = mail;
        this.options = new Options(registrationEnabled && mail.enabled(), passwordResetEnabled && mail.enabled());
        this.hmacKey = options.registrationEnabled() || options.passwordResetEnabled() ? key(verificationKey) : null;
    }

    Options options() { return options; }

    void issue(HttpServletRequest request, Purpose purpose, String rawEmail) {
        requireEnabled(purpose);
        String email = ReleaseIdentity.normalizeEmail(rawEmail);
        identity.rateLimit("user:email:issue:source:" + request.getRemoteAddr(), 12, SOURCE_WINDOW);
        identity.rateLimit("user:email:issue:cooldown:" + purpose + ':' + email, 1, COOLDOWN);
        identity.rateLimit("user:email:issue:mailbox:" + email, 4, MAILBOX_WINDOW);
        identity.rateLimit("user:email:issue:global", 120, SOURCE_WINDOW);

        AccountCredential account = findAccount(email, false);
        boolean eligible = purpose == Purpose.REGISTER ? account == null : account != null && account.enabled();
        AccountCredential recipient = purpose == Purpose.RESET && eligible ? account : null;
        String code = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
        int issued = db.update("""
            insert into studio_email_challenge
                (email, purpose, code_hash, issued_at, expires_at, failed_attempts, account_id, credential_fingerprint)
            select ?, ?, ?, statement_timestamp(), statement_timestamp() + interval '10 minutes', 0,
                cast(? as uuid), cast(? as bytea)
            where ?
            on conflict (email, purpose) do update set code_hash = excluded.code_hash, issued_at = excluded.issued_at,
                expires_at = excluded.expires_at, failed_attempts = 0,
                account_id = excluded.account_id, credential_fingerprint = excluded.credential_fingerprint
            """, email, purpose.name(), codeHash(purpose, email, code),
            recipient == null ? null : recipient.accountId(), recipient == null ? null : fingerprint(recipient), eligible);
        if (issued == 1) mail.send(email, purpose.name(), code);
    }

    void register(HttpServletRequest request, String rawEmail, String code, String password, String name) {
        complete(request, Purpose.REGISTER, rawEmail, code, password, name);
    }

    void reset(HttpServletRequest request, String rawEmail, String code, String password) {
        complete(request, Purpose.RESET, rawEmail, code, password, null);
    }

    private void complete(HttpServletRequest request, Purpose purpose, String rawEmail, String code,
                          String password, String rawName) {
        requireEnabled(purpose);
        String email = ReleaseIdentity.normalizeEmail(rawEmail);
        identity.rateLimit("user:email:verify:source:" + request.getRemoteAddr(), 40, SOURCE_WINDOW);
        identity.rateLimit("user:email:verify:mailbox:" + purpose + ':' + email, 20, MAILBOX_WINDOW);
        if (code == null || !code.matches("[0-9]{6}")) throw invalidCode();
        if (!ReleaseIdentity.validPassword(password)) {
            throw new ApiException(400, "INVALID_REQUEST", "密码须至少 12 个字符，最多 72 个 UTF-8 字节");
        }
        String name = purpose == Purpose.REGISTER
            ? ReleaseIdentity.normalizeName(rawName == null ? email.substring(0, email.indexOf('@')) : rawName) : null;
        boolean completed = Boolean.TRUE.equals(transactions.execute(status -> {
            Challenge challenge = lockChallenge(email, purpose);
            if (challenge == null || challenge.failedAttempts() >= MAX_CODE_ATTEMPTS) return false;
            if (!MessageDigest.isEqual(challenge.codeHash(), codeHash(purpose, email, code))) {
                db.update("update studio_email_challenge set failed_attempts = failed_attempts + 1 where email = ? and purpose = ?",
                    email, purpose.name());
                return false;
            }

            boolean changed = purpose == Purpose.REGISTER ? createAccount(email, name, password) : resetAccount(email, challenge, password);
            db.update("delete from studio_email_challenge where email = ? and purpose = ?", email, purpose.name());
            return changed;
        }));
        // Return the same result for absent, expired, used, superseded and incorrect challenges.
        if (!completed) throw invalidCode();
    }

    private Challenge lockChallenge(String email, Purpose purpose) {
        return db.query("""
            select account_id, credential_fingerprint, code_hash, failed_attempts
            from studio_email_challenge where email = ? and purpose = ? and expires_at > clock_timestamp() for update
            """, (rs, row) -> new Challenge(rs.getObject("account_id", UUID.class), rs.getBytes("credential_fingerprint"),
                rs.getBytes("code_hash"), rs.getInt("failed_attempts")), email, purpose.name()).stream().findFirst().orElse(null);
    }

    private boolean createAccount(String email, String name, String password) {
        UUID account = UUID.randomUUID();
        int inserted = db.update("""
            insert into studio_account (id, email, name, password_hash, registration_source, email_verified_at)
            values (?, ?, ?, ?, 'EMAIL', clock_timestamp()) on conflict (email) do nothing
            """, account, email, name, passwords.encode(password));
        if (inserted == 0) return false;
        db.update("insert into studio_wallet (account_id, credits) values (?, 1)", account);
        db.update("insert into studio_wallet_ledger (account_id, operation, amount) values (?, 'SIGNUP_BONUS', 1)", account);
        db.update("""
            insert into studio_notification (account_id, category, event_type, source_id, title, body)
            values (?, 'POINTS', 'SIGNUP_BONUS', ?, '注册赠送余额 1.00', '欢迎加入 MerchVibe，注册赠送的 1.00 余额已到账。')
            """, account, account);
        return true;
    }

    private AccountCredential findAccount(String email, boolean lock) {
        String sql = "select id, password_hash, enabled from studio_account where email = ?";
        if (lock) sql += " for update";
        return db.query(sql, (rs, row) -> new AccountCredential(rs.getObject("id", UUID.class),
            rs.getString("password_hash"), rs.getBoolean("enabled")), email).stream().findFirst().orElse(null);
    }

    private boolean resetAccount(String email, Challenge challenge, String password) {
        AccountCredential account = findAccount(email, true);
        if (account == null || !account.enabled() || !account.accountId().equals(challenge.accountId())
                || !MessageDigest.isEqual(challenge.credentialFingerprint(), fingerprint(account))) return false;
        db.update("""
            update studio_account set password_hash = ?, email_verified_at = coalesce(email_verified_at, clock_timestamp()),
                must_change_password = false, temporary_password_expires_at = null where id = ?
            """, passwords.encode(password), account.accountId());
        db.update("delete from studio_user_session where account_id = ?", account.accountId());
        return true;
    }

    @Scheduled(fixedDelayString = "PT15M", initialDelayString = "PT15M")
    void cleanExpiredChallenges() {
        if (options.registrationEnabled() || options.passwordResetEnabled()) {
            db.update("delete from studio_email_challenge where expires_at <= now()");
        }
    }

    private void requireEnabled(Purpose purpose) {
        if (purpose == Purpose.REGISTER && !options.registrationEnabled()) {
            throw new ApiException(403, "REGISTRATION_CLOSED", "注册暂未开放，请使用内部账号登录");
        }
        if (purpose == Purpose.RESET && !options.passwordResetEnabled()) {
            throw new ApiException(403, "PASSWORD_RESET_UNAVAILABLE", "暂未开放邮箱找回密码");
        }
    }

    private static ApiException invalidCode() {
        return new ApiException(400, "EMAIL_CODE_INVALID", "验证码无效或已失效，请检查后重试或重新获取");
    }

    private static SecretKeySpec key(String configured) {
        try {
            byte[] decoded = Base64.getDecoder().decode(configured.strip());
            try {
                if (decoded.length == 32) return new SecretKeySpec(decoded, MAC_ALGORITHM);
            } finally {
                Arrays.fill(decoded, (byte) 0);
            }
        } catch (IllegalArgumentException ignored) {
            // The startup diagnostic never includes the received value.
        }
        throw new IllegalStateException("STUDIO_EMAIL_VERIFICATION_KEY must be a base64-encoded 32-byte key");
    }

    private byte[] codeHash(Purpose purpose, String email, String code) {
        return authenticate("code\0" + purpose + "\0" + email + "\0" + code);
    }

    private byte[] fingerprint(AccountCredential account) {
        return authenticate("password\0" + account.accountId() + "\0" + account.passwordHash());
    }

    private byte[] authenticate(String message) {
        try {
            Mac mac = Mac.getInstance(MAC_ALGORITHM);
            mac.init(hmacKey);
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("Email verification MAC is unavailable", unavailable);
        }
    }
}
