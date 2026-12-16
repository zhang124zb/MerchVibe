package com.guangxu.studio.release;

import com.guangxu.studio.release.auth.LocalAdminPolicy;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.server.ConfigurableServletWebServerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Explicit workstation access to the real release application and database. */
@Component
@Profile("local")
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
final class LocalReleaseRuntime extends OncePerRequestFilter
        implements WebServerFactoryCustomizer<ConfigurableServletWebServerFactory> {
    private static final List<String> ORIGIN_HOSTS = List.of("localhost", "127.0.0.1", "[::1]");
    LocalReleaseRuntime(Environment environment) {
        if (!environment.matchesProfiles("release")) {
            throw new IllegalStateException("The local profile requires the release profile and one release runtime role");
        }
        if (!"127.0.0.1".equals(environment.getProperty("server.address"))) {
            throw new IllegalStateException("The local profile requires server.address=127.0.0.1");
        }
        if (!"none".equalsIgnoreCase(environment.getProperty("server.forward-headers-strategy", ""))) {
            throw new IllegalStateException("The local profile requires server.forward-headers-strategy=none");
        }
        String managementAddress = environment.getProperty("management.server.address");
        if (managementAddress != null && !"127.0.0.1".equals(managementAddress)) {
            throw new IllegalStateException("The local profile requires a loopback management server");
        }
        for (String property : List.of("studio.release.user-origin", "studio.release.admin-origin")) {
            requireLoopbackOrigin(environment.getRequiredProperty(property));
        }
        LocalAdminPolicy.emails(environment);
    }

    private static void requireLoopbackOrigin(String value) {
        URI uri = URI.create(value);
        String host = uri.getHost();
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                || host == null || !ORIGIN_HOSTS.contains(host.toLowerCase(Locale.ROOT))
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !"".equals(uri.getRawPath()) || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalStateException("The local profile requires loopback HTTP(S) user and admin origins without paths");
        }
    }

    @Override
    public void customize(ConfigurableServletWebServerFactory factory) {
        try {
            factory.setAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
        } catch (UnknownHostException impossibleAddress) {
            throw new IllegalStateException("Cannot configure the local loopback address", impossibleAddress);
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!isLoopbackAddress(request.getRemoteAddr()) || !isLoopbackAddress(request.getLocalAddr())) {
            response.setStatus(403);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":\"LOCAL_ACCESS_ONLY\",\"message\":\"本地模式仅允许从本机访问\"}");
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean isLoopbackAddress(String value) {
        if (value == null || !(value.matches("127(?:\\.[0-9]{1,3}){3}")
                || value.equals("::1") || value.equals("0:0:0:0:0:0:0:1"))) return false;
        try {
            return InetAddress.getByName(value).isLoopbackAddress();
        } catch (UnknownHostException invalidAddress) {
            return false;
        }
    }
}
