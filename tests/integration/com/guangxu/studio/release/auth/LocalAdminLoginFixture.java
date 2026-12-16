package com.guangxu.studio.release.auth;

import com.guangxu.studio.ApiException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/** Disposable PostgreSQL checks. No application credentials, provider requests, or password changes. */
public final class LocalAdminLoginFixture {
    private static int checks;
    private static final String IP = "127.0.0.9";

    public static void main(String[] args) throws Exception {
        String url = System.getenv("STUDIO_JDBC_URL");
        if (!"true".equals(System.getenv("STUDIO_TEST_ALLOW_DATABASE_CREATE")) || url == null
                || !url.matches("jdbc:postgresql://(127[.]0[.]0[.]1|localhost):[0-9]+/guangxu_test_[a-z0-9]+")) {
            throw new IllegalArgumentException("Only a marked disposable loopback test database is permitted");
        }
        var source = new DriverManagerDataSource(url, System.getenv("STUDIO_DB_USER"), System.getenv("STUDIO_DB_PASSWORD"));
        var jdbc = new JdbcTemplate(source);
        var owner = new JdbcTemplate(new DriverManagerDataSource(url, System.getenv("STUDIO_TEST_DB_USER"), System.getenv("STUDIO_TEST_DB_PASSWORD")));
        var tx = new DataSourceTransactionManager(source);
        String suffix = UUID.randomUUID().toString().replace("-", "");
        List<String> emails = List.of("local-owner-" + suffix + "@example.test", "local-publisher-" + suffix + "@example.test",
                "local-disabled-" + suffix + "@example.test", "local-unlisted-" + suffix + "@example.test");
        List<UUID> ids = new ArrayList<>();
        String firstPassword = "Fixture-" + UUID.randomUUID();
        String secondPassword = "Fixture-" + UUID.randomUUID();
        BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
        String firstHash = passwords.encode(firstPassword), secondHash = passwords.encode(secondPassword);
        try {
            for (int index = 0; index < emails.size(); index++) {
                UUID id = UUID.randomUUID();
                ids.add(id);
                owner.update("insert into studio_admin_account(id,email,name,password_hash,enabled,role) values (?,?,?,?,?,?)",
                        id, emails.get(index), "Local auth fixture", index == 0 ? firstHash : secondHash, index != 2,
                        index == 1 ? "PUBLISHER" : "ADMIN");
            }
            var local = environment(true, emails.get(0), emails.get(1) + "," + emails.get(2));
            var identity = new ReleaseIdentity(jdbc, tx, local);
            var firstCookies = new ArrayList<String>();
            var first = identity.loginAdmin(request(null, null, emails.get(1)), response(firstCookies), emails.get(0), firstPassword);
            verify(first.id().equals(ids.get(0)) && first.email().equals(emails.get(0)) && first.role().toString().equals("ADMIN"),
                    "first allowed administrator authenticates as self with the operations role");
            Cookie firstCookie = cookie(firstCookies, false);
            var publisherCookies = new ArrayList<String>();
            var publisher = identity.loginAdmin(request(null, null, emails.get(0)), response(publisherCookies), emails.get(1), secondPassword);
            verify(publisher.id().equals(ids.get(1)) && publisher.email().equals(emails.get(1)) && publisher.role().toString().equals("PUBLISHER"),
                    "publisher authenticates as self with the publishing role");
            Cookie publisherCookie = cookie(publisherCookies, false);
            verify(!firstCookie.getValue().equals(publisherCookie.getValue()), "administrators have independent random sessions");
            verify(identity.requireAdmin(request(firstCookie, null, emails.get(1))).equals(ids.get(0)), "forwarded publisher email cannot switch first session identity");
            verify(identity.requirePublisher(request(publisherCookie, emails.get(0), emails.get(0))).equals(ids.get(1)),
                    "local session identity and role come from the authenticated database account");
            verify(identity.adminMe(request(publisherCookie, null, null)).email().equals(emails.get(1)), "publisher can read its own session");
            fails(403, "ADMIN_ROLE_REQUIRED", () -> identity.requireAdmin(request(publisherCookie, null, null)));
            fails(403, "PUBLISHER_ROLE_REQUIRED", () -> identity.requirePublisher(request(firstCookie, null, null)));
            fails("LOGIN_FAILED", () -> identity.loginAdmin(request(null, null, null), response(new ArrayList<>()), emails.get(1), firstPassword));
            fails("LOGIN_FAILED", () -> identity.loginAdmin(request(null, null, null), response(new ArrayList<>()), emails.get(2), secondPassword));
            fails("LOGIN_FAILED", () -> identity.loginAdmin(request(null, emails.get(3), emails.get(3)), response(new ArrayList<>()), emails.get(3), secondPassword));
            fails("AUTH_REQUIRED", () -> identity.requireAdmin(request(null, emails.get(1), emails.get(1))));
            var legacy = new ReleaseIdentity(jdbc, tx, environment(true, emails.get(0), ""));
            fails("AUTH_REQUIRED", () -> legacy.requirePublisher(request(publisherCookie, emails.get(1), emails.get(1))));
            verify(legacy.requireAdmin(request(firstCookie, null, null)).equals(ids.get(0)), "legacy primary session remains valid");
            owner.update("update studio_admin_account set enabled=false where id=?", ids.get(1));
            fails("AUTH_REQUIRED", () -> identity.requirePublisher(request(publisherCookie, null, null)));
            owner.update("update studio_admin_account set enabled=true where id=?", ids.get(1));

            var production = new ReleaseIdentity(jdbc, tx, environment(false, emails.get(0), emails.get(1)));
            fails("LOGIN_FAILED", () -> production.loginAdmin(request(null, null, emails.get(1)), response(new ArrayList<>()), emails.get(1), secondPassword));
            fails("LOGIN_FAILED", () -> production.loginAdmin(request(null, emails.get(0), emails.get(1)), response(new ArrayList<>()), emails.get(1), secondPassword));
            var productionCookies = new ArrayList<String>();
            production.loginAdmin(request(null, emails.get(1), null), response(productionCookies), emails.get(1), secondPassword);
            Cookie productionCookie = cookie(productionCookies, true);
            verify(production.requirePublisher(request(productionCookie, emails.get(1), null)).equals(ids.get(1)),
                    "production still binds the publisher session to verified gateway identity");
            fails("AUTH_REQUIRED", () -> production.requirePublisher(request(productionCookie, emails.get(0), emails.get(1))));
            fails("AUTH_REQUIRED", () -> production.requirePublisher(request(productionCookie, null, emails.get(1))));
            var switched = new ArrayList<String>();
            identity.loginAdmin(request(firstCookie, null, null), response(switched), emails.get(1), secondPassword);
            fails("AUTH_REQUIRED", () -> identity.requireAdmin(request(firstCookie, null, null)));
            verify(identity.requirePublisher(request(cookie(switched, false), null, null)).equals(ids.get(1)),
                    "account switch requires the second password and revokes the old browser session");
            System.out.println("Local administrator login/session checks passed: " + checks);
        } finally {
            for (UUID id : ids) owner.update("delete from studio_admin_account where id=?", id);
            for (String email : emails) owner.update("delete from studio_auth_rate_limit where bucket_hash=?", digest("admin:login:email:" + email));
            owner.update("delete from studio_auth_rate_limit where bucket_hash=?", digest("admin:login:ip:" + IP));
        }
    }

    private static StandardEnvironment environment(boolean local, String primary, String additional) {
        var result = new StandardEnvironment();
        result.getPropertySources().addFirst(new MapPropertySource("local-admin-fixture", Map.of(
                "studio.local.admin-email", primary, "studio.local.admin-emails", additional)));
        result.setActiveProfiles(local ? new String[] {"release", "local", "admin-api"} : new String[] {"release", "admin-api"});
        return result;
    }

    private static HttpServletRequest request(Cookie cookie, String verifiedEmail, String forgedHeader) {
        return (HttpServletRequest) Proxy.newProxyInstance(LocalAdminLoginFixture.class.getClassLoader(), new Class<?>[] {HttpServletRequest.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "getRemoteAddr", "getLocalAddr" -> IP;
                    case "getCookies" -> cookie == null ? null : new Cookie[] {cookie};
                    case "getAttribute" -> "studio.gateway.email".equals(arguments[0]) ? verifiedEmail : null;
                    case "getHeader" -> forgedHeader;
                    default -> null;
                });
    }

    private static HttpServletResponse response(List<String> cookies) {
        return (HttpServletResponse) Proxy.newProxyInstance(LocalAdminLoginFixture.class.getClassLoader(), new Class<?>[] {HttpServletResponse.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("addHeader") && "Set-Cookie".equalsIgnoreCase((String) arguments[0])) cookies.add((String) arguments[1]);
                    return null;
                });
    }

    private static Cookie cookie(List<String> headers, boolean production) {
        if (headers.size() != 1) throw new AssertionError("Expected one session cookie");
        String header = headers.get(0);
        String name = production ? "__Secure-guangxu-admin" : "guangxu-local-admin";
        verify(header.startsWith(name + "=") && header.contains("HttpOnly") && header.contains("SameSite=Lax")
                && header.contains("Path=/api/admin/v1"), "administrator session cookie stays scoped and HttpOnly");
        verify(header.contains("; Secure") == production, "Secure cookie remains required outside local mode");
        return new Cookie(name, header.substring(name.length() + 1, header.indexOf(';')));
    }

    private static byte[] digest(String value) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    }

    private static void verify(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
        checks++;
    }

    private static void fails(String code, Runnable action) {
        fails(401, code, action);
    }

    private static void fails(int status, String code, Runnable action) {
        try { action.run(); }
        catch (ApiException failure) {
            verify(failure.status() == status && code.equals(failure.code()), "expected access denial");
            return;
        }
        throw new AssertionError("Authentication unexpectedly succeeded");
    }
}
