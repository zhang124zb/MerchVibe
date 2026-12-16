package com.guangxu.studio.release;

import com.fasterxml.jackson.databind.DeserializationFeature;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Actual MVC/Jackson and servlet stream checks; no database or vendor requests. */
public final class RequestBodyLimitFixture {
    private static int checks;
    private static final int LIMIT = ReleaseBoundary.MAX_REQUEST_BYTES;

    public static void main(String[] args) throws Exception {
        streamChecks();
        mvcChecks();
        System.out.println("Request body limit checks passed: " + checks);
    }

    private static void streamChecks() throws Exception {
        byte[] exact = new byte[LIMIT];
        Arrays.fill(exact, (byte) 'a');
        var request = wrapped(exact);
        verify(request.getInputStream().readAllBytes().length == LIMIT, "exact byte limit accepted");
        verify(request.getInputStream().read() == -1, "exact byte limit reaches EOF");

        byte[] oversized = new byte[LIMIT + 1];
        rejects(() -> wrapped(oversized).getInputStream().readAllBytes(), "bulk read is bounded");
        rejects(() -> {
            var stream = wrapped(oversized).getInputStream();
            while (stream.read() != -1) { }
        }, "single byte reads are bounded");
        rejects(() -> wrapped(oversized).getInputStream().skip(LIMIT + 1L), "skip cannot bypass count");
        rejects(() -> wrapped("界".repeat(LIMIT / 3 + 1).getBytes(StandardCharsets.UTF_8))
                .getReader().lines().toList(), "reader counts encoded bytes");
        var empty = wrapped(new byte[0]).getInputStream();
        verify(empty.read(new byte[0], 0, 0) == 0 && empty.read() == -1, "empty and zero length reads");

        var reader = wrapped(exact);
        reader.getReader();
        try { reader.getInputStream(); throw new AssertionError("reader/stream exclusivity"); }
        catch (IllegalStateException expected) { checks++; }
    }

    private static ReleaseBoundary.LimitedRequest wrapped(byte[] bytes) {
        var source = new ByteArrayInputStream(bytes);
        var input = new ServletInputStream() {
            @Override public int read() { return source.read(); }
            @Override public int read(byte[] b, int off, int len) { return source.read(b, off, len); }
            @Override public int available() { return source.available(); }
            @Override public boolean isFinished() { return source.available() == 0; }
            @Override public boolean isReady() { return true; }
            @Override public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
        };
        var raw = (HttpServletRequest) Proxy.newProxyInstance(RequestBodyLimitFixture.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, (proxy, method, arguments) -> switch (method.getName()) {
                    case "getInputStream" -> input;
                    case "getCharacterEncoding" -> "UTF-8";
                    case "getContentLengthLong" -> -1L;
                    case "getContentLength" -> -1;
                    default -> null;
                });
        return new ReleaseBoundary.LimitedRequest(raw);
    }

    private static void mvcChecks() throws Exception {
        var environment = new StandardEnvironment();
        environment.setActiveProfiles("release", "user-api");
        environment.getPropertySources().addFirst(new MapPropertySource("fixture", Map.of(
                "studio.release.user-origin", "http://127.0.0.1:5173")));
        var context = new AnnotationConfigWebApplicationContext();
        context.setEnvironment(environment);
        context.register(MvcConfiguration.class, ReleaseBoundary.class, RequestBodyLimitErrors.class,
                Class.forName("com.guangxu.studio.ApiErrors"));
        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
        WebServer server = factory.getWebServer(servletContext -> {
            context.setServletContext(servletContext);
            context.refresh();
            var servlet = servletContext.addServlet("fixtureDispatcher", new DispatcherServlet(context));
            servlet.setLoadOnStartup(1);
            servlet.addMapping("/");
            servletContext.addFilter("fixtureBoundary", context.getBean(ReleaseBoundary.class))
                    .addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), false, "/*");
        });
        try {
            server.start();
            URI base = URI.create("http://127.0.0.1:" + server.getPort());
            verify(send(base, "/api/v1/limits/json", "POST", json(LIMIT), false).statusCode() == 200,
                    "MVC accepts exact limit with Content-Length");
            verify(send(base, "/api/v1/limits/json", "POST", json(LIMIT), true).statusCode() == 200,
                    "MVC accepts exact limit with chunked body");
            tooLarge(send(base, "/api/v1/limits/json", "POST", json(LIMIT + 1), false),
                    "declared length rejection");
            tooLarge(send(base, "/api/v1/limits/json", "POST", json(LIMIT + 1), true),
                    "Jackson-wrapped chunked exception remains 413");
            int before = BodyController.jsonCalls.get();
            tooLarge(send(base, "/api/v1/limits/json", "POST",
                    ("{\"value\":\"small\"}" + " ".repeat(LIMIT)).getBytes(StandardCharsets.UTF_8), true),
                    "oversized trailing whitespace is read and rejected before business logic");
            var trailingJson = send(base, "/api/v1/limits/json", "POST",
                    "{\"value\":\"first\"}{\"value\":\"second\"}".getBytes(StandardCharsets.UTF_8), true);
            verify(trailingJson.statusCode() == 400 && trailingJson.body().contains("INVALID_REQUEST"),
                    "multiple JSON values rejected");
            verify(BodyController.jsonCalls.get() == before, "oversized/trailing payloads never reach controller");
            tooLarge(send(base, "/api/v1/limits/reader", "GET", new byte[LIMIT + 1], true),
                    "GET reader uses the same limit");
            tooLarge(send(base, "/api/v1/limits/reader", "GET",
                    "界".repeat(LIMIT / 3 + 1).getBytes(StandardCharsets.UTF_8), true),
                    "UTF-8 reader byte limit");
            var malformed = send(base, "/api/v1/limits/json", "POST", "{".getBytes(StandardCharsets.UTF_8), true);
            verify(malformed.statusCode() == 400 && malformed.body().contains("INVALID_REQUEST"),
                    "unrelated malformed JSON keeps existing 400 mapping");
            verify(send(base, "/api/v1/limits/reader", "GET", new byte[0], true).statusCode() == 200,
                    "empty chunked request remains valid");
        } finally {
            server.stop();
            server.destroy();
            context.close();
        }
    }

    private static byte[] json(int bytes) {
        return ("{\"value\":\"" + "a".repeat(bytes - 12) + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    private static HttpResponse<String> send(URI base, String path, String method, byte[] bytes, boolean chunked)
            throws Exception {
        var body = chunked ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes))
                : HttpRequest.BodyPublishers.ofByteArray(bytes);
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10))
                .header("Origin", "http://127.0.0.1:5173").header("Content-Type", "application/json;charset=UTF-8")
                .method(method, body).build();
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static void tooLarge(HttpResponse<String> response, String name) {
        verify(response.statusCode() == 413 && response.body().contains("REQUEST_TOO_LARGE"), name);
    }

    private static void rejects(Check operation, String name) throws Exception {
        try { operation.run(); throw new AssertionError(name); }
        catch (Exception expected) {
            Throwable cause = expected;
            while (cause != null && !(cause instanceof ReleaseBoundary.RequestBodyTooLargeException)) cause = cause.getCause();
            verify(cause != null, name);
        }
    }

    private static void verify(boolean value, String name) {
        if (!value) throw new AssertionError(name);
        checks++;
    }

    @FunctionalInterface interface Check { void run() throws Exception; }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class MvcConfiguration implements WebMvcConfigurer {
        @Bean BodyController bodyController() { return new BodyController(); }
        @Override public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
            for (var converter : converters) {
                if (converter instanceof MappingJackson2HttpMessageConverter jackson) {
                    // Mirror application.properties without starting the database-backed application.
                    jackson.getObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
                }
            }
        }
    }

    @RestController
    static class BodyController {
        static final AtomicInteger jsonCalls = new AtomicInteger();
        record Input(String value) {}
        @PostMapping("/api/v1/limits/json")
        Map<String, Integer> json(@RequestBody Input input) {
            jsonCalls.incrementAndGet();
            return Map.of("length", input.value().length());
        }
        @GetMapping("/api/v1/limits/reader")
        Map<String, Long> reader(HttpServletRequest request) throws IOException {
            long read = 0;
            char[] buffer = new char[1024];
            var reader = request.getReader();
            int amount;
            while ((amount = reader.read(buffer)) != -1) read += amount;
            return Map.of("length", read);
        }
    }
}
