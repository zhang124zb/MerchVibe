package com.guangxu.studio.release;

import com.guangxu.studio.release.auth.LocalAdminPolicy;
import com.guangxu.studio.release.core.ReleaseAudioAssetStore;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Profile("release & (user-api | admin-api)")
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
final class ReleaseBoundary extends OncePerRequestFilter {
    static final int MAX_REQUEST_BYTES = 64 * 1024;
    static final int MAX_CANVAS_SAVE_BYTES = 256 * 1024;
    private static final List<String> READ_METHODS = List.of("GET", "HEAD");
    private static final List<String> LOOPBACK_HOSTS = List.of("localhost", "127.0.0.1", "[::1]");
    private static final Pattern CANVAS_PROJECT_SAVE = Pattern.compile(
        "/api/v1/canvas/projects/[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final Pattern CANVAS_ASSET_UPLOAD = Pattern.compile(
        "/api/v1/(?:canvas/projects/[0-9a-fA-F-]{36}/assets|assets/projects/[0-9a-fA-F-]{36}/uploads)");
    private static final Pattern SUPPORT_ATTACHMENT_UPLOAD = Pattern.compile(
        "/api/v1/support/tickets/[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}/attachments");
    private static final Pattern CANVAS_MUSIC_UPLOAD = Pattern.compile(
        "/api/v1/canvas/projects/[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}/audio/music");
    private static final String ASSERTION_HEADER = "X-Studio-Gateway-Assertion";
    private static final Duration GATEWAY_ASSERTION_TTL = Duration.ofMinutes(5);
    private final boolean admin;
    private final String allowedOrigin;
    private final NimbusJwtDecoder gateway;
    private final boolean local;
    private final boolean referenceImageUpload;

    ReleaseBoundary(Environment environment) {
        admin = environment.acceptsProfiles(Profiles.of("admin-api"));
        allowedOrigin = origin(environment.getRequiredProperty(admin ? "studio.release.admin-origin" : "studio.release.user-origin"));
        local = environment.matchesProfiles("local");
        referenceImageUpload = environment.getProperty("studio.release.reference-image-upload", Boolean.class, false);
        if (local) LocalAdminPolicy.emails(environment);
        gateway = admin && !local ? decoder(environment) : null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        String path = request.getServletPath();
        if (!path.startsWith("/api/")) {
            chain.doFilter(request, response);
            return;
        }
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        if (!path.startsWith(admin ? "/api/admin/v1/" : "/api/v1/")) {
            reject(response, 404, "NOT_FOUND", "未找到接口");
            return;
        }
        String requestOrigin = request.getHeader("Origin");
        boolean mutation = !READ_METHODS.contains(request.getMethod());
        boolean signedSandboxCallback = !admin && "POST".equals(request.getMethod())
            && "/api/v1/billing/sandbox/callback".equals(path);
        if ((requestOrigin != null && !allowedOrigin.equals(requestOrigin)) || (mutation && requestOrigin == null && !signedSandboxCallback)
                || "cross-site".equals(request.getHeader("Sec-Fetch-Site"))) {
            reject(response, 403, "ORIGIN_FORBIDDEN", "请从对应的应用访问接口");
            return;
        }
        boolean canvasUpload = !admin && "POST".equals(request.getMethod()) && CANVAS_ASSET_UPLOAD.matcher(path).matches();
        boolean canvasVideoUpload = canvasUpload && ReleaseCanvasVideoUpload.accepts(request.getContentType());
        boolean imageUpload = !admin && "POST".equals(request.getMethod()) && !canvasVideoUpload
                && ((referenceImageUpload && ReferenceImageController.PATH.equals(path)) || "/api/v1/generation/commerce/logo".equals(path)
                    || canvasUpload
                    || SUPPORT_ATTACHMENT_UPLOAD.matcher(path).matches());
        if (imageUpload && !ReleaseImageUpload.accepts(request.getContentType())) {
            reject(response, 415, "UNSUPPORTED_UPLOAD_TYPE", "请以 image/png、image/jpeg 或 application/octet-stream 直接上传图片");
            return;
        }
        boolean musicUpload = !admin && "POST".equals(request.getMethod()) && CANVAS_MUSIC_UPLOAD.matcher(path).matches();
        boolean canvasProjectSave = !admin && "PUT".equals(request.getMethod()) && CANVAS_PROJECT_SAVE.matcher(path).matches();
        int maxBytes = musicUpload ? ReleaseAudioAssetStore.MAX_MUSIC_BYTES
            : canvasVideoUpload ? ReleaseCanvasVideoUpload.MAX_BYTES
            : imageUpload ? ReleaseImageUpload.MAX_BYTES
            : canvasProjectSave ? MAX_CANVAS_SAVE_BYTES : MAX_REQUEST_BYTES;
        if (request.getContentLengthLong() > maxBytes) {
            reject(response, 413, "REQUEST_TOO_LARGE", "请求内容超出限制");
            return;
        }
        if (admin && !authenticateGateway(request)) {
            reject(response, 401, "GATEWAY_REQUIRED", "需要通过管理网关验证身份");
            return;
        }
        try {
            chain.doFilter(new LimitedRequest(request, maxBytes), response);
        } catch (IOException | ServletException failure) {
            if (!causedByBodyLimit(failure) || response.isCommitted()) throw failure;
            response.resetBuffer();
            reject(response, 413, "REQUEST_TOO_LARGE", "请求内容超出限制");
        }
    }

    private static boolean causedByBodyLimit(Throwable failure) {
        for (int depth = 0; failure != null && depth < 32; depth++, failure = failure.getCause()) {
            if (failure instanceof RequestBodyTooLargeException) return true;
        }
        return false;
    }

    /** Counts bytes as the consumer reads them; never buffers the complete request. */
    static final class LimitedRequest extends HttpServletRequestWrapper {
        private ServletInputStream stream;
        private BufferedReader reader;
        private boolean streamRequested;
        private final int maxBytes;

        LimitedRequest(HttpServletRequest request) { this(request, MAX_REQUEST_BYTES); }

        LimitedRequest(HttpServletRequest request, int maxBytes) {
            super(request);
            this.maxBytes = maxBytes;
        }

        private ServletInputStream limitedStream() throws IOException {
            if (stream == null) stream = new LimitedInputStream(super.getInputStream(), maxBytes);
            return stream;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (reader != null) throw new IllegalStateException("getReader() has already been called");
            streamRequested = true;
            return limitedStream();
        }

        @Override
        public BufferedReader getReader() throws IOException {
            if (streamRequested) throw new IllegalStateException("getInputStream() has already been called");
            if (reader == null) {
                String encoding = getCharacterEncoding();
                reader = new BufferedReader(new InputStreamReader(limitedStream(),
                        encoding == null ? StandardCharsets.ISO_8859_1.name() : encoding));
            }
            return reader;
        }
    }

    private static final class LimitedInputStream extends ServletInputStream {
        private final ServletInputStream delegate;
        private int remaining;
        private boolean exceeded;

        LimitedInputStream(ServletInputStream delegate, int maxBytes) {
            this.delegate = delegate;
            remaining = maxBytes;
        }

        @Override
        public int read() throws IOException {
            if (exceeded) throw new RequestBodyTooLargeException();
            int value = delegate.read();
            if (value >= 0) {
                if (remaining == 0) { exceeded = true; throw new RequestBodyTooLargeException(); }
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length == 0) return 0;
            if (exceeded) throw new RequestBodyTooLargeException();
            // One extra byte distinguishes an exact-limit body from an oversized body.
            int read = delegate.read(bytes, offset, Math.min(length, remaining + 1));
            if (read > remaining) { exceeded = true; throw new RequestBodyTooLargeException(); }
            if (read > 0) remaining -= read;
            return read;
        }

        @Override public int available() throws IOException { return Math.min(delegate.available(), remaining); }
        @Override public boolean isFinished() { return delegate.isFinished(); }
        @Override public boolean isReady() { return delegate.isReady(); }
        @Override public void setReadListener(ReadListener listener) { delegate.setReadListener(listener); }
        @Override public void close() throws IOException { delegate.close(); }
    }

    static final class RequestBodyTooLargeException extends IOException {
        RequestBodyTooLargeException() { super("Request body exceeds the allowed byte limit"); }
    }

    private boolean authenticateGateway(HttpServletRequest request) {
        if (local) {
            // Loopback access is enforced by LocalReleaseRuntime. The authentication
            // service resolves an allowed identity only after checking its password/session.
            // Neither a supplied email nor a forwarded header becomes a gateway assertion.
            request.removeAttribute("studio.gateway.email");
            return true;
        }
        String assertion = request.getHeader(ASSERTION_HEADER);
        if (assertion == null || assertion.isBlank() || assertion.length() > 8192) return false;
        try {
            Jwt token = gateway.decode(assertion);
            String email = token.getClaimAsString("email");
            var authenticationMethods = token.getClaimAsStringList("amr");
            if (email == null || email.length() > 254 || !email.matches("[!-~]+") || !email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")
                    || !Boolean.TRUE.equals(token.getClaim("email_verified")) || authenticationMethods == null
                    || !authenticationMethods.contains("mfa")) return false;
            request.setAttribute("studio.gateway.email", email.toLowerCase(Locale.ROOT));
            return true;
        } catch (JwtException | IllegalArgumentException invalidAssertion) {
            return false;
        }
    }

    private static NimbusJwtDecoder decoder(Environment environment) {
        String issuer = required(environment, "studio.release.gateway-issuer");
        String audience = required(environment, "studio.release.gateway-audience");
        RSAPublicKey publicKey = readPublicKey(required(environment, "studio.release.gateway-public-key-file"));
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(publicKey).signatureAlgorithm(SignatureAlgorithm.RS256).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuer), jwt -> {
            Instant issuedAt = jwt.getIssuedAt();
            Instant expiresAt = jwt.getExpiresAt();
            Instant now = Instant.now();
            if (jwt.getAudience() == null || !jwt.getAudience().contains(audience) || issuedAt == null || expiresAt == null
                    || !expiresAt.isAfter(now) || !expiresAt.isAfter(issuedAt) || issuedAt.isAfter(now.plusSeconds(20))
                    || expiresAt.isAfter(issuedAt.plus(GATEWAY_ASSERTION_TTL))) {
                return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
            }
            return OAuth2TokenValidatorResult.success();
        }));
        return decoder;
    }

    private static RSAPublicKey readPublicKey(String filename) {
        try {
            String pem = Files.readString(Path.of(filename));
            String data = pem.replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");
            var keyFactory = KeyFactory.getInstance("RSA");
            var key = (RSAPublicKey) keyFactory.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(data)));
            if (key.getModulus().bitLength() < 2048) throw new IllegalArgumentException("RSA key size");
            return key;
        } catch (Exception invalidKey) {
            throw new IllegalStateException("The admin gateway requires an RSA public key in SPKI PEM format");
        }
    }

    private static String required(Environment environment, String property) {
        String value = environment.getRequiredProperty(property).strip();
        if (value.isEmpty()) throw new IllegalStateException("Missing release configuration: " + property);
        return value;
    }

    private static String origin(String value) {
        URI uri = URI.create(value);
        String host = uri.getHost();
        boolean allowedScheme = "https".equals(uri.getScheme())
            || (host != null && "http".equals(uri.getScheme()) && LOOPBACK_HOSTS.contains(host));
        if (!allowedScheme || host == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !"".equals(uri.getRawPath())) {
            throw new IllegalStateException("Release origin must be an HTTPS origin or a loopback HTTP origin without a path");
        }
        return value;
    }

    private static void reject(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}");
    }
}

/** Jackson wraps stream IO failures; resolve this specific cause before generic JSON errors. */
@RestControllerAdvice
@Profile("release & (user-api | admin-api)")
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestBodyLimitErrors {
    @ExceptionHandler(ReleaseBoundary.RequestBodyTooLargeException.class)
    ResponseEntity<Map<String, String>> tooLarge() {
        return ResponseEntity.status(413).body(Map.of("code", "REQUEST_TOO_LARGE", "message", "请求内容超出限制"));
    }
}
