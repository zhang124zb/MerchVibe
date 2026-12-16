package com.guangxu.studio.release;

import com.guangxu.studio.release.auth.LocalAdminPolicy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/** Standalone boundary checks, using only the application's existing dependencies. */
public final class LocalAccessChecks {
    private static int checks;

    public static void main(String[] args) throws Exception {
        StandardEnvironment local = environment();
        LocalReleaseRuntime runtime = new LocalReleaseRuntime(local);
        new ReleaseRuntime(local);
        rejects(() -> new LocalReleaseRuntime(environment("server.address", "0.0.0.0")));
        rejects(() -> new LocalReleaseRuntime(environment("server.address", "::")));
        rejects(() -> new LocalReleaseRuntime(environment("server.address", "localhost")));
        rejects(() -> new LocalReleaseRuntime(environment("server.forward-headers-strategy", "native")));
        rejects(() -> new LocalReleaseRuntime(environment("server.forward-headers-strategy", "framework")));
        rejects(() -> new LocalReleaseRuntime(environment("management.server.address", "0.0.0.0")));
        for (String property : new String[] {"studio.release.user-origin", "studio.release.admin-origin"}) {
            for (String origin : new String[] {"https://example.com", "http://192.168.1.2:5173",
                    "http://127.0.0.1.evil.test", "http://127.0.0.1:0", "http://127.0.0.1:65536",
                    "http://127.0.0.1/path", "http://user@127.0.0.1", "http://127.0.0.1?query"}) {
                rejects(() -> new LocalReleaseRuntime(environment(property, origin)));
            }
        }
        for (String email : new String[] {"", "ADMIN@guangxu.local", " admin@guangxu.local",
                "admin@guangxu.local ", "admin@@guangxu.local", "admin@localhost", "管理员@guangxu.local"}) {
            rejects(() -> new LocalReleaseRuntime(environment("studio.local.admin-email", email)));
        }
        StandardEnvironment multipleAdmins = environment("studio.local.admin-emails",
                "admin@guangxu.local, publisher@guangxu.local");
        new LocalReleaseRuntime(multipleAdmins);
        check(LocalAdminPolicy.emails(multipleAdmins).equals(Set.of("admin@guangxu.local", "publisher@guangxu.local")),
                "Explicit additional administrators supplement the legacy primary configuration");
        check(LocalAdminPolicy.emails(environment()).equals(Set.of("admin@guangxu.local")),
                "Legacy single-administrator configuration remains compatible");
        check(LocalAdminPolicy.emails(environment("studio.local.admin-email", "", "studio.local.admin-emails", "publisher@guangxu.local"))
                .equals(Set.of("publisher@guangxu.local")), "The explicit list can independently define local access");
        for (String emails : new String[] {" ", ",", "publisher@guangxu.local,", "admin@guangxu.local,,publisher@guangxu.local",
                "PUBLISHER@guangxu.local", "admin@*.local", "admin@localhost"}) {
            rejects(() -> new LocalReleaseRuntime(environment("studio.local.admin-emails", emails)));
        }
        rejects(() -> new LocalReleaseRuntime(environment("studio.local.admin-emails", "other@guangxu.local,".repeat(20) + "last@guangxu.local")));
        StandardEnvironment withoutRelease = environment();
        withoutRelease.setActiveProfiles("local", "admin-api");
        rejects(() -> new LocalReleaseRuntime(withoutRelease));
        StandardEnvironment mixedRoles = environment();
        mixedRoles.setActiveProfiles("release", "local", "user-api", "admin-api");
        rejects(() -> new ReleaseRuntime(mixedRoles));
        for (String role : new String[] {"user-api", "worker", "migrate", "provision-admin", "provision-user"}) {
            StandardEnvironment wrongBind = environment("server.address", "0.0.0.0");
            wrongBind.setActiveProfiles("release", "local", role);
            rejects(() -> new LocalReleaseRuntime(wrongBind));
        }

        verifyRequest(runtime, "127.0.0.1", "127.0.0.1", true);
        verifyRequest(runtime, "::1", "127.0.0.1", true);
        verifyRequest(runtime, "192.168.1.2", "127.0.0.1", false);
        verifyRequest(runtime, "127.0.0.1", "192.168.1.2", false);
        verifyRequest(runtime, "localhost", "127.0.0.1", false);

        Map<String, Object> attributes = new HashMap<>();
        HttpServletRequest request = request("127.0.0.1", "127.0.0.1", attributes);
        AtomicBoolean reached = new AtomicBoolean();
        new ReleaseBoundary(local).doFilterInternal(request, response(new AtomicInteger()),
                (req, res) -> reached.set(true));
        check(reached.get(), "Local administrator reaches the real authentication controller");
        check(!attributes.containsKey("studio.gateway.email"),
                "Loopback access never asserts a fixed identity or trusts forwarded gateway headers");
        attributes.put("studio.gateway.email", "attacker@example.com");
        new ReleaseBoundary(multipleAdmins).doFilterInternal(request, response(new AtomicInteger()), (req, res) -> {});
        check(!attributes.containsKey("studio.gateway.email"), "Local requests clear stale gateway identity attributes");

        StandardEnvironment production = environment();
        production.setActiveProfiles("release", "admin-api");
        rejects(() -> new ReleaseBoundary(production));
        System.out.println("Local access boundary checks passed: " + checks);
    }

    private static StandardEnvironment environment(String... overrides) {
        Map<String, Object> settings = new HashMap<>(Map.of(
                "server.address", "127.0.0.1", "server.forward-headers-strategy", "none",
                "studio.local.admin-email", "admin@guangxu.local",
                "studio.release.user-origin", "http://127.0.0.1:5173",
                "studio.release.admin-origin", "http://127.0.0.1:5174"));
        for (int i = 0; i < overrides.length; i += 2) settings.put(overrides[i], overrides[i + 1]);
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("local-access-check", settings));
        environment.setActiveProfiles("release", "local", "admin-api");
        return environment;
    }

    private static void verifyRequest(LocalReleaseRuntime runtime, String remote, String local, boolean allowed)
            throws Exception {
        AtomicBoolean reached = new AtomicBoolean();
        AtomicInteger status = new AtomicInteger(200);
        runtime.doFilterInternal(request(remote, local, new HashMap<>()), response(status),
                (req, res) -> reached.set(true));
        check(reached.get() == allowed && status.get() == (allowed ? 200 : 403),
                "Socket addresses determine local access, independently of forwarded headers");
    }

    private static HttpServletRequest request(String remote, String local, Map<String, Object> attributes) {
        return (HttpServletRequest) Proxy.newProxyInstance(LocalAccessChecks.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getRemoteAddr" -> remote;
                    case "getLocalAddr" -> local;
                    case "getServletPath" -> "/api/admin/v1/auth/login";
                    case "getMethod" -> "POST";
                    case "getContentLengthLong" -> 0L;
                    case "getHeader" -> switch ((String) args[0]) {
                        case "Origin" -> "http://127.0.0.1:5174";
                        case "X-Real-IP", "X-Forwarded-For" -> "127.0.0.1";
                        case "X-Studio-Gateway-Assertion", "X-Studio-Gateway-Email" -> "attacker@example.com";
                        default -> null;
                    };
                    case "setAttribute" -> attributes.put((String) args[0], args[1]);
                    case "removeAttribute" -> attributes.remove((String) args[0]);
                    case "getAttribute" -> attributes.get((String) args[0]);
                    default -> null;
                });
    }

    private static HttpServletResponse response(AtomicInteger status) {
        return (HttpServletResponse) Proxy.newProxyInstance(LocalAccessChecks.class.getClassLoader(),
                new Class<?>[] {HttpServletResponse.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "setStatus" -> { status.set((int) args[0]); yield null; }
                    case "getWriter" -> new PrintWriter(new StringWriter());
                    default -> null;
                });
    }

    private static void rejects(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException | IllegalStateException expected) {
            checks++;
            return;
        }
        throw new AssertionError("Unsafe local or gateway configuration was accepted");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }
}
