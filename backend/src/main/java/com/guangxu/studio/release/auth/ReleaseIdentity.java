package com.guangxu.studio.release.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.core.ReleaseAmount;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Profile("release & (user-api | admin-api)")
public class ReleaseIdentity {
    private static final Pattern EMAIL = Pattern.compile(
            "[a-z0-9!#$%&'*+/=?^_{|}~-]+(?:\\.[a-z0-9!#$%&'*+/=?^_{|}~-]+)*"
                    + "@[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final String GATEWAY_EMAIL = "studio.gateway.email";
    private static final Duration LOGIN_WINDOW = Duration.ofMinutes(10);
    private static final SecureRandom RANDOM = new SecureRandom();

    private enum Scope {
        USER("studio_account", "studio_user_session", "__Host-guangxu-user", "/", Duration.ofHours(12)),
        ADMIN("studio_admin_account", "studio_admin_session", "__Secure-guangxu-admin", "/api/admin/v1",
                Duration.ofMinutes(30));

        final String accountTable;
        final String sessionTable;
        final String cookie;
        final String path;
        final Duration lifetime;

        Scope(String accountTable, String sessionTable, String cookie, String path, Duration lifetime) {
            this.accountTable = accountTable;
            this.sessionTable = sessionTable;
            this.cookie = cookie;
            this.path = path;
            this.lifetime = lifetime;
        }
    }

    record UserView(UUID id, String email, String name, String plan, BigDecimal credits, boolean mustChangePassword) {
        @JsonProperty("availableBalance")
        public String availableBalance() {
            return ReleaseAmount.text(credits);
        }
    }
    record AdminView(UUID id, String email, String name, String role, boolean mustChangePassword) {}
    record Device(UUID id, String label, OffsetDateTime signedInAt, boolean current) {}
    private record Account(UUID id, String email, String name, String role, boolean mustChangePassword, boolean provisionedSupport) {}
    private record Credentials(Account account, String hash, boolean enabled) {}
    private record SignIn<T>(T view, String token) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
    private final String dummyHash = passwords.encode(newToken());
    private final boolean userApi;
    private final boolean adminApi;
    private final boolean local;
    private final Set<String> localAdminEmails;

    ReleaseIdentity(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, Environment environment) {
        this.jdbc = jdbc;
        transactions = new TransactionTemplate(transactionManager);
        userApi = environment.matchesProfiles("user-api");
        adminApi = environment.matchesProfiles("admin-api");
        local = environment.matchesProfiles("local");
        localAdminEmails = local ? LocalAdminPolicy.emails(environment) : Set.of();
    }

    UserView loginUser(HttpServletRequest request, HttpServletResponse response, String email, String password) {
        Credentials verified = authenticate(request, Scope.USER, email, password);
        Account account = verified.account();
        SignIn<UserView> result = transactions.execute(status -> {
            // Recheck after obtaining the same account lock as password changes.
            if (!verified.hash().equals(userPasswordHash(account.id(), true))) throw loginFailed();
            return new SignIn<>(userView(account), replaceSession(request, Scope.USER, account.id()));
        });
        setCookie(response, Scope.USER, result.token(), Scope.USER.lifetime);
        return result.view();
    }

    AdminView loginAdmin(HttpServletRequest request, HttpServletResponse response, String email, String password) {
        Credentials verified = authenticate(request, Scope.ADMIN, email, password);
        SignIn<AdminView> result = transactions.execute(status -> {
            lockAdminAuth(verified.account().id());
            Credentials current = adminCredentials(verified.account().id());
            if (current == null || !verified.hash().equals(current.hash()) || !adminIdentityAllowed(request, current.account())) {
                throw loginFailed();
            }
            return new SignIn<>(adminView(current.account()), replaceSession(request, Scope.ADMIN, current.account().id()));
        });
        setCookie(response, Scope.ADMIN, result.token(), Scope.ADMIN.lifetime);
        return result.view();
    }

    public UUID requireUser(HttpServletRequest request) {
        Account account = currentAccount(request, Scope.USER);
        if (account.mustChangePassword()) {
            throw new ApiException(403, "PASSWORD_CHANGE_REQUIRED", "请先修改临时密码");
        }
        return account.id();
    }

    public UUID requireAdmin(HttpServletRequest request) {
        Account account = operationalAdmin(request);
        if (!"ADMIN".equals(account.role())) {
            throw adminRoleRequired();
        }
        return account.id();
    }

    public void limitUserAccountCredentialWrites(UUID actor) {
        rateLimit("admin:user-account-credentials:" + actor, 20, LOGIN_WINDOW);
    }

    /** Caller keeps the transaction open until the role change and session revocation commit. */
    public void lockAdminRoleChange(HttpServletRequest request, UUID actor, UUID target) {
        if (actor.equals(target)) {
            throw new ApiException(409, "OWN_ROLE_CHANGE_FORBIDDEN", "请由另一位管理员调整您的角色");
        }
        UUID first = actor.compareTo(target) < 0 ? actor : target;
        UUID second = first.equals(actor) ? target : actor;
        lockAdminAuth(first);
        lockAdminAuth(second);
        if (!actor.equals(requireAdmin(request))) throw adminRoleRequired();
    }

    public UUID requirePublisher(HttpServletRequest request) {
        Account account = operationalAdmin(request);
        if (!"PUBLISHER".equals(account.role())) {
            throw new ApiException(403, "PUBLISHER_ROLE_REQUIRED", "仅发布员可以发布模型");
        }
        return account.id();
    }

    public boolean modelReviewOnly(HttpServletRequest request) {
        String role = operationalAdmin(request).role();
        return switch (role) {
            case "ADMIN" -> false;
            case "PUBLISHER" -> true;
            default -> throw new ApiException(403, "MODEL_ROLE_REQUIRED", "仅管理员和发布员可以查看模型目录");
        };
    }

    public UUID requireSupport(HttpServletRequest request) {
        return supportAccount(request).id();
    }

    public boolean queueReadOnly(HttpServletRequest request) {
        return switch (operationalAdmin(request).role()) {
            case "ADMIN" -> false;
            case "SUPPORT" -> true;
            default -> throw adminRoleRequired();
        };
    }

    private static ApiException adminRoleRequired() {
        return new ApiException(403, "ADMIN_ROLE_REQUIRED", "此操作仅对管理员开放");
    }

    private Account supportAccount(HttpServletRequest request) {
        Account account = operationalAdmin(request);
        if (!"ADMIN".equals(account.role()) && !"SUPPORT".equals(account.role())) {
            throw new ApiException(403, "SUPPORT_ROLE_REQUIRED", "仅管理员和客服可访问");
        }
        return account;
    }

    private Account operationalAdmin(HttpServletRequest request) {
        Account account = currentAccount(request, Scope.ADMIN);
        if (account.mustChangePassword()) {
            throw new ApiException(403, "PASSWORD_CHANGE_REQUIRED", "请先修改客服账号的临时密码");
        }
        return account;
    }

    UserView userMe(HttpServletRequest request) {
        return userView(currentAccount(request, Scope.USER));
    }

    AdminView adminMe(HttpServletRequest request) {
        return adminView(currentAccount(request, Scope.ADMIN));
    }

    void logoutUser(HttpServletRequest request, HttpServletResponse response) {
        revokeCookieSession(request, Scope.USER);
        setCookie(response, Scope.USER, "", Duration.ZERO);
    }

    void logoutAdmin(HttpServletRequest request, HttpServletResponse response) {
        revokeCookieSession(request, Scope.ADMIN);
        setCookie(response, Scope.ADMIN, "", Duration.ZERO);
    }

    void changeAdminPassword(HttpServletRequest request, HttpServletResponse response,
                             String currentPassword, String newPassword) {
        Account account = currentAccount(request, Scope.ADMIN);
        if (!account.provisionedSupport() || !account.mustChangePassword()) {
            throw new ApiException(409, "PASSWORD_CHANGE_NOT_REQUIRED", "当前账号无需修改临时密码");
        }
        if (!validPassword(newPassword)) {
            throw new ApiException(400, "INVALID_REQUEST", "新密码须至少 12 个字符，最多 72 个 UTF-8 字节");
        }
        if (!validPassword(currentPassword)) throw currentPasswordMismatch();
        if (newPassword.equals(currentPassword)) {
            throw new ApiException(400, "INVALID_REQUEST", "新密码须与临时密码不同");
        }
        rateLimit("admin:password:account:" + account.id(), 8, LOGIN_WINDOW);
        Credentials verified = adminCredentials(account.id());
        if (verified == null || !passwords.matches(currentPassword, verified.hash())) throw currentPasswordMismatch();
        String replacementHash = passwords.encode(newPassword);
        transactions.executeWithoutResult(status -> {
            lockAdminAuth(account.id());
            currentAccount(request, Scope.ADMIN);
            Boolean changed = jdbc.queryForObject("select public.studio_change_support_password(?, ?, ?)",
                    Boolean.class, account.id(), verified.hash(), replacementHash);
            if (!Boolean.TRUE.equals(changed)) throw currentPasswordMismatch();
            jdbc.update("DELETE FROM studio_admin_session WHERE account_id = ?", account.id());
        });
        setCookie(response, Scope.ADMIN, "", Duration.ZERO);
    }

    private void lockAdminAuth(UUID accountId) {
        // Serialize login and first password change without granting an UPDATE on the staff table.
        jdbc.queryForObject("select 1 from pg_advisory_xact_lock(hashtextextended(?, 0))", Integer.class,
                "admin-auth:" + accountId);
    }

    private Credentials adminCredentials(UUID accountId) {
        return jdbc.query("""
                SELECT id, email, name, role, must_change_password, provisioned_by, password_hash, enabled
                FROM studio_admin_account WHERE id = ? AND enabled
                    AND (NOT must_change_password OR temporary_password_expires_at > clock_timestamp())
                """, (rs, row) -> readCredentials(rs, Scope.ADMIN), accountId).stream().findFirst().orElse(null);
    }

    List<Device> userDevices(HttpServletRequest request) {
        UUID account = requireUser(request);
        byte[] tokenHash = currentTokenHash(request, Scope.USER);
        List<Device> devices = jdbc.query("""
                SELECT d.device_id, coalesce(d.device_label, '未知设备') AS device_label, d.signed_in_at,
                    d.token_hash = current_session.token_hash AS current_device
                FROM studio_user_session current_session
                JOIN studio_account a ON a.id = current_session.account_id AND a.enabled
                JOIN studio_user_session d ON d.account_id = a.id AND d.expires_at > now()
                WHERE a.id = ? AND NOT a.must_change_password
                    AND current_session.token_hash = ? AND current_session.expires_at > now()
                ORDER BY current_device DESC, d.signed_in_at DESC NULLS LAST, d.device_id
                """, (rs, row) -> new Device(rs.getObject("device_id", UUID.class), rs.getString("device_label"),
                rs.getObject("signed_in_at", OffsetDateTime.class), rs.getBoolean("current_device")), account, tokenHash);
        if (devices.isEmpty()) throw sessionRequired();
        return devices;
    }

    void revokeUserDevice(HttpServletRequest request, UUID deviceId) {
        UUID account = requireUser(request);
        byte[] tokenHash = currentTokenHash(request, Scope.USER);
        transactions.executeWithoutResult(status -> {
            if (deviceId.equals(lockCurrentUserDevice(account, tokenHash))) {
                throw new ApiException(400, "CURRENT_DEVICE", "请使用退出登录功能退出当前设备");
            }
            int removed = jdbc.update("""
                    DELETE FROM studio_user_session WHERE account_id = ? AND device_id = ? AND expires_at > now()
                    """, account, deviceId);
            if (removed == 0) throw new ApiException(404, "DEVICE_NOT_FOUND", "该登录设备已失效或不存在");
        });
    }

    void revokeOtherUserDevices(HttpServletRequest request) {
        UUID account = requireUser(request);
        byte[] tokenHash = currentTokenHash(request, Scope.USER);
        transactions.executeWithoutResult(status -> {
            lockCurrentUserDevice(account, tokenHash);
            revokeOtherUserSessions(account, tokenHash);
        });
    }

    void changeUserPassword(HttpServletRequest request, HttpServletResponse response,
                            String currentPassword, String newPassword) {
        Account account = currentAccount(request, Scope.USER);
        byte[] tokenHash = currentTokenHash(request, Scope.USER);
        if (!validPassword(newPassword)) {
            throw new ApiException(400, "INVALID_REQUEST", "新密码须至少 12 个字符，最多 72 个 UTF-8 字节");
        }
        if (!validPassword(currentPassword)) throw currentPasswordMismatch();
        if (newPassword.equals(currentPassword)) {
            throw new ApiException(400, "INVALID_REQUEST", "新密码须与当前密码不同");
        }
        rateLimit("user:password:account:" + account.id(), 8, LOGIN_WINDOW);
        String verifiedHash = userPasswordHash(account.id(), false);
        if (verifiedHash == null) throw sessionRequired();
        if (!passwords.matches(currentPassword, verifiedHash)) throw currentPasswordMismatch();
        String newHash = passwords.encode(newPassword);
        String token = transactions.execute(status -> {
            String latestHash = userPasswordHash(account.id(), true);
            if (latestHash == null) throw sessionRequired();
            if (!latestHash.equals(verifiedHash)) throw currentPasswordMismatch();
            String replacement = newToken();
            byte[] replacementHash = digest(replacement);
            int rotated = jdbc.update("""
                    UPDATE studio_user_session
                    SET token_hash = ?, expires_at = clock_timestamp() + (? * interval '1 second')
                    WHERE account_id = ? AND token_hash = ? AND expires_at > clock_timestamp()
                    """, replacementHash, Scope.USER.lifetime.toSeconds(), account.id(), tokenHash);
            if (rotated != 1) throw sessionRequired();
            jdbc.update("""
                    UPDATE studio_account
                    SET password_hash = ?, must_change_password = false, temporary_password_expires_at = NULL
                    WHERE id = ?
                    """, newHash, account.id());
            revokeOtherUserSessions(account.id(), replacementHash);
            return replacement;
        });
        setCookie(response, Scope.USER, token, Scope.USER.lifetime);
    }

    private String userPasswordHash(UUID account, boolean lock) {
        String query = """
                SELECT password_hash FROM studio_account WHERE id = ? AND enabled
                    AND (NOT must_change_password OR temporary_password_expires_at > clock_timestamp())
                """;
        if (lock) query += " FOR NO KEY UPDATE";
        return jdbc.query(query, (rs, row) -> rs.getString(1), account).stream().findFirst().orElse(null);
    }

    private UUID lockCurrentUserDevice(UUID account, byte[] tokenHash) {
        if (userPasswordHash(account, true) == null) throw sessionRequired();
        return jdbc.query("""
                SELECT device_id FROM studio_user_session
                WHERE account_id = ? AND token_hash = ? AND expires_at > clock_timestamp() FOR KEY SHARE
                """, (rs, row) -> rs.getObject(1, UUID.class), account, tokenHash)
                .stream().findFirst().orElseThrow(ReleaseIdentity::sessionRequired);
    }

    private void revokeOtherUserSessions(UUID account, byte[] currentTokenHash) {
        jdbc.update("DELETE FROM studio_user_session WHERE account_id = ? AND token_hash <> ?", account, currentTokenHash);
    }

    private Credentials authenticate(HttpServletRequest request, Scope scope, String rawEmail, String password) {
        String email = canonicalEmail(rawEmail);
        if (email == null || !validPassword(password)
                || (scope == Scope.ADMIN && !local && !email.equals(gatewayEmail(request)))) {
            throw loginFailed();
        }
        String bucket = scope.name().toLowerCase(Locale.ROOT) + ":login:";
        rateLimit(bucket + "ip:" + request.getRemoteAddr(), 60, LOGIN_WINDOW);
        rateLimit(bucket + "email:" + email, scope == Scope.ADMIN ? 8 : 12, LOGIN_WINDOW);
        String accountColumn = scope == Scope.ADMIN ? ", role, provisioned_by" : "";
        String sql = "SELECT id, email, name, password_hash, enabled, must_change_password" + accountColumn
                + " FROM " + scope.accountTable + " WHERE email = ?"
                + " AND (NOT must_change_password OR temporary_password_expires_at > clock_timestamp())";
        Credentials credentials = jdbc.query(sql, (rs, row) -> readCredentials(rs, scope), email).stream().findFirst().orElse(null);
        boolean matches = passwords.matches(password, credentials == null ? dummyHash : credentials.hash());
        if (!matches || credentials == null || !credentials.enabled()
                || (scope == Scope.ADMIN && !adminIdentityAllowed(request, credentials.account()))) {
            throw loginFailed();
        }
        return credentials;
    }

    private Account currentAccount(HttpServletRequest request, Scope scope) {
        byte[] tokenHash = currentTokenHash(request, scope);
        String accountColumn = scope == Scope.ADMIN ? ", a.role, a.provisioned_by" : "";
        String sql = """
                SELECT a.id, a.email, a.name, a.must_change_password%s
                FROM %s s JOIN %s a ON a.id = s.account_id
                WHERE s.token_hash = ? AND s.expires_at > now() AND a.enabled
                    AND (NOT a.must_change_password OR a.temporary_password_expires_at > clock_timestamp())
                """.formatted(accountColumn, scope.sessionTable, scope.accountTable);
        Account account = jdbc.query(sql,
                (rs, row) -> readAccount(rs, scope),
                tokenHash).stream().findFirst().orElseThrow(ReleaseIdentity::sessionRequired);
        if (scope == Scope.ADMIN && !adminIdentityAllowed(request, account)) {
            throw sessionRequired();
        }
        return account;
    }

    private static Account readAccount(ResultSet rs, Scope scope) throws SQLException {
        String role = scope == Scope.ADMIN ? rs.getString("role") : null;
        return new Account(rs.getObject("id", UUID.class), rs.getString("email"), rs.getString("name"),
                role, rs.getBoolean("must_change_password"), "SUPPORT".equals(role) && rs.getObject("provisioned_by") != null);
    }

    private static Credentials readCredentials(ResultSet rs, Scope scope) throws SQLException {
        return new Credentials(readAccount(rs, scope), rs.getString("password_hash"), rs.getBoolean("enabled"));
    }

    private UserView userView(Account account) {
        if (account.mustChangePassword()) {
            return new UserView(account.id(), account.email(), account.name(), null, BigDecimal.ZERO, true);
        }
        return jdbc.queryForObject("""
                SELECT studio_billing_plan(w.account_id, w.plan) AS plan,
                    w.credits - w.held - coalesce((
                        select sum(l.available) from studio_billing_lot l where l.account_id=w.account_id
                            and l.upgrade_id is null and l.expires_at<=clock_timestamp()
                    ), 0) AS available
                FROM studio_wallet w WHERE w.account_id = ?
                """, (rs, row) -> new UserView(account.id(), account.email(), account.name(),
                rs.getString("plan"), rs.getBigDecimal("available"), false), account.id());
    }

    private static AdminView adminView(Account account) {
        return new AdminView(account.id(), account.email(), account.name(), account.role(), account.mustChangePassword());
    }

    private String replaceSession(HttpServletRequest request, Scope scope, UUID accountId) {
        revokeCookieSession(request, scope);
        String token = newToken();
        if (scope == Scope.USER) {
            jdbc.update("""
                    INSERT INTO studio_user_session (token_hash, account_id, expires_at, device_label)
                    VALUES (?, ?, now() + (? * interval '1 second'), ?)
                    """, digest(token), accountId, scope.lifetime.toSeconds(), deviceLabel(request.getHeader("User-Agent")));
        } else {
            jdbc.update("""
                    INSERT INTO studio_admin_session (token_hash, account_id, expires_at)
                    VALUES (?, ?, now() + (? * interval '1 second'))
                    """, digest(token), accountId, scope.lifetime.toSeconds());
        }
        return token;
    }

    private byte[] currentTokenHash(HttpServletRequest request, Scope scope) {
        String token = readToken(request, scope);
        if (token == null) throw sessionRequired();
        return digest(token);
    }

    private static String deviceLabel(String header) {
        if (header == null) return "未知设备";
        String agent = header.substring(0, Math.min(header.length(), 512)).toLowerCase(Locale.ROOT);
        String system = deviceSystem(agent);
        String browser = deviceBrowser(agent);
        if (system == null && browser == null) return "未知设备";
        if (system == null) return browser;
        return browser == null ? system : browser + " · " + system;
    }

    private static String deviceSystem(String agent) {
        if (agent.contains("iphone") || agent.contains("ipad")) return "iOS";
        if (agent.contains("android")) return "Android";
        if (agent.contains("windows")) return "Windows";
        if (agent.contains("macintosh") || agent.contains("mac os")) return "macOS";
        if (agent.contains("cros")) return "ChromeOS";
        if (agent.contains("linux")) return "Linux";
        return null;
    }

    private static String deviceBrowser(String agent) {
        if (agent.contains("edg/") || agent.contains("edga/") || agent.contains("edgios/")) return "Edge";
        if (agent.contains("opr/") || agent.contains("opios/")) return "Opera";
        if (agent.contains("samsungbrowser/")) return "Samsung Internet";
        if (agent.contains("firefox/") || agent.contains("fxios/")) return "Firefox";
        if (agent.contains("chrome/") || agent.contains("crios/")) return "Chrome";
        if (agent.contains("safari/")) return "Safari";
        return null;
    }

    private void revokeCookieSession(HttpServletRequest request, Scope scope) {
        String token = readToken(request, scope);
        if (token != null) {
            jdbc.update("DELETE FROM " + scope.sessionTable + " WHERE token_hash = ?", digest(token));
        }
    }

    private String readToken(HttpServletRequest request, Scope scope) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        String token = null;
        for (Cookie cookie : cookies) {
            if (cookieName(scope).equals(cookie.getName())) {
                if (token != null || !TOKEN.matcher(cookie.getValue()).matches()) {
                    return null;
                }
                token = cookie.getValue();
            }
        }
        return token;
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private String cookieName(Scope scope) {
        return local ? (scope == Scope.USER ? "guangxu-local-user" : "guangxu-local-admin") : scope.cookie;
    }

    private void setCookie(HttpServletResponse response, Scope scope, String value, Duration age) {
        ResponseCookie cookie = ResponseCookie.from(cookieName(scope), value)
                .path(scope.path).secure(!local).httpOnly(true).sameSite("Lax").maxAge(age).build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    void rateLimit(String label, int limit, Duration window) {
        boolean allowed = !jdbc.query("""
                INSERT INTO studio_auth_rate_limit AS bucket (bucket_hash, attempts, expires_at)
                VALUES (?, 1, now() + (? * interval '1 second'))
                ON CONFLICT (bucket_hash) DO UPDATE SET
                    attempts = CASE WHEN bucket.expires_at <= now() THEN 1 ELSE bucket.attempts + 1 END,
                    expires_at = CASE WHEN bucket.expires_at <= now() THEN excluded.expires_at ELSE bucket.expires_at END
                WHERE bucket.expires_at <= now() OR bucket.attempts < ?
                RETURNING attempts
                """, (rs, row) -> rs.getInt(1), digest(label), window.toSeconds(), limit).isEmpty();
        if (!allowed) {
            throw new ApiException(429, "RATE_LIMITED", "操作过于频繁，请稍后再试");
        }
    }

    @Scheduled(fixedDelayString = "PT15M", initialDelayString = "PT15M")
    void cleanExpired() {
        if (userApi) {
            jdbc.update("DELETE FROM studio_user_session WHERE expires_at <= now()");
        }
        if (adminApi) {
            jdbc.update("DELETE FROM studio_admin_session WHERE expires_at <= now()");
        }
        if (userApi || adminApi) {
            jdbc.update("DELETE FROM studio_auth_rate_limit WHERE expires_at <= now()");
        }
    }

    private static String gatewayEmail(HttpServletRequest request) {
        Object asserted = request.getAttribute(GATEWAY_EMAIL);
        return asserted instanceof String email ? canonicalEmail(email) : null;
    }

    private boolean adminIdentityAllowed(HttpServletRequest request, Account account) {
        return local ? localAdminEmails.contains(account.email()) || account.provisionedSupport()
                : account.email().equals(gatewayEmail(request));
    }

    private static String canonicalEmail(String value) {
        if (value == null || value.length() > 254) {
            return null;
        }
        String stripped = value.strip();
        if (stripped.chars().anyMatch(character -> character > 127)) {
            return null;
        }
        String email = stripped.toLowerCase(Locale.ROOT);
        return email.indexOf('@') <= 64 && EMAIL.matcher(email).matches() ? email : null;
    }

    public static String normalizeEmail(String value) {
        String email = canonicalEmail(value);
        if (email == null) {
            throw new ApiException(400, "INVALID_REQUEST", "请输入有效的邮箱地址");
        }
        return email;
    }

    public static String normalizeName(String value) {
        String name = value == null ? "" : value.strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 80 || !hasPrintableCharacters(name)) {
            throw new ApiException(400, "INVALID_REQUEST", "请输入 1 至 80 个字符的名称");
        }
        return name;
    }

    static boolean validPassword(String value) {
        return value != null && value.length() <= 72 && value.codePointCount(0, value.length()) >= 12
                && value.getBytes(StandardCharsets.UTF_8).length <= 72 && hasPrintableCharacters(value);
    }

    private static boolean hasPrintableCharacters(String value) {
        return value.codePoints().noneMatch(character ->
                Character.isISOControl(character) || Character.getType(character) == Character.SURROGATE);
    }

    private static ApiException loginFailed() {
        return new ApiException(401, "LOGIN_FAILED", "登录失败，请检查邮箱和密码");
    }

    private static ApiException sessionRequired() {
        return new ApiException(401, "AUTH_REQUIRED", "请先登录");
    }

    private static ApiException currentPasswordMismatch() {
        return new ApiException(400, "CURRENT_PASSWORD_MISMATCH", "当前密码不正确");
    }
}
