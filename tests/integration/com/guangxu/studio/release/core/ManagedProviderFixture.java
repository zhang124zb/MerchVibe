package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** Deterministic transport and encryption boundaries; never connects to a vendor. */
public final class ManagedProviderFixture {
    private static int checks;

    public static void main(String[] args) throws Exception {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 29);
        ProviderSecretCipher cipher = new ProviderSecretCipher(Base64.getEncoder().encodeToString(key));
        UUID id = UUID.randomUUID();
        String sample = "fixture-credential-value";
        byte[] first = cipher.encrypt(id, sample);
        byte[] second = cipher.encrypt(id, sample);
        verify(!Arrays.equals(first, second), "fresh nonces");
        verify(first[0] == 1 && first.length == sample.length() + 29, "versioned envelope");
        verify(cipher.decrypt(id, first).equals(sample), "authenticated round trip");
        rejects(() -> cipher.decrypt(UUID.randomUUID(), first));
        first[first.length - 1] ^= 1;
        rejects(() -> cipher.decrypt(id, first));
        rejects(() -> new ProviderSecretCipher("").encrypt(id, sample));
        rejects(() -> new ProviderSecretCipher("aW52YWxpZA=="));
        rejects(() -> new ProviderSecretCipher("not base64"));

        ProviderHttp http = new ProviderHttp("api.deepseek.com,api.openai.com");
        verify(http.canonicalBaseUrl("https://api.deepseek.com/").equals("https://api.deepseek.com"), "canonical empty prefix");
        verify(http.canonicalBaseUrl("https://api.openai.com:443/v1/").equals("https://api.openai.com/v1"), "canonical default port/prefix");
        for (String url : new String[] {"http://api.deepseek.com", "https://127.0.0.1", "https://api.deepseek.com.evil.test",
                "https://api.deepseek.com:8443", "https://user@api.deepseek.com", "https://api.deepseek.com?key=value",
                "https://api.deepseek.com#fragment", "https://api.deepseek.com/../private", "https://api.deepseek.com/%2fprivate",
                "https://api.deepseek.com//private", "https://api.deepseek.com\\@evil.test", "https://2130706433",
                "https://[::1]", "https://api.deepseek.com./v1"}) rejects(() -> http.canonicalBaseUrl(url));
        for (String path : new String[] {"//evil.test", "/../secret", "/a/./secret", "/%2e%2e/secret", "/path?key=value", "/line\r\nInjected:true"}) {
            rejects(() -> http.safePath(path));
        }
        for (String ip : new String[] {"0.0.0.0", "10.1.2.3", "127.0.0.1", "169.254.169.254", "172.16.1.1", "192.168.1.1",
                "100.64.0.1", "192.0.2.1", "198.18.0.1", "198.51.100.1", "203.0.113.1", "224.0.0.1", "255.255.255.255",
                "::1", "::", "fe80::1", "fc00::1", "2001:db8::1", "2002:7f00:1::1", "2001::1"}) {
            verify(!ProviderHttp.publicAddress(InetAddress.getByName(ip)), "non-public IP denied");
        }
        verify(ProviderHttp.publicAddress(InetAddress.getByName("8.8.8.8")), "public IPv4 accepted");
        verify(ProviderHttp.publicAddress(InetAddress.getByName("2606:4700:4700::1111")), "public IPv6 accepted");

        ProviderHttp.Response fixed = response("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}", 2);
        verify(fixed.status() == 200 && new String(fixed.body(), StandardCharsets.UTF_8).equals("{}"), "fixed response");
        verify(response("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\n{}\r\n0\r\n\r\n", 2).body().length == 2, "chunked response");
        verify(response("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1/\r\nContent-Length: 0\r\n\r\n", 2).status() == 302, "redirect returned without following");
        verify(response("HTTP/1.1 200 OK\r\n\r\n{}", 2).body().length == 2, "connection-close response");
        for (String malformed : new String[] {
            "HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\n{}",
            "HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nabc",
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Length: 2\r\n\r\n{}",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 2\r\n\r\n{}",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip\r\n\r\n{}",
            "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\n\r\n{}",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\n{}\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\n\r\nabc",
            "HTTP/1.1 101 Switching Protocols\r\n\r\n",
            "HTTP/1.1 200 OK\r\n Content-Length:2\r\n\r\n{}"
        }) rejects(() -> response(malformed, 2));
        downloadChecks();
        if (args.length > 0 && "database".equals(args[0])) snapshotChecks(cipher);
        System.out.println("Managed provider security checks passed: " + checks);
    }

    private static void downloadChecks() throws Exception {
        Set<String> hosts = ProviderHttp.approvedHosts("cdn.example.test");
        String signed = "https://cdn.example.test/path/video.mp4?Signature=a%2Fb%2B%3D&Expires=123";
        URI endpoint = ProviderHttp.downloadEndpoint(signed, hosts);
        verify(endpoint.toASCIIString().equals(signed), "signed media query preserved");
        String headers = ProviderHttp.downloadHeaders(endpoint);
        verify(headers.startsWith("GET /path/video.mp4?Signature=a%2Fb%2B%3D&Expires=123 HTTP/1.1\r\n"), "origin-form media target");
        verify(!headers.toLowerCase(java.util.Locale.ROOT).contains("authorization"), "media request never carries authorization");
        verify(!headers.contains("Bearer") && !headers.contains("Cookie:"), "media request never forwards credentials");
        verify(ProviderHttp.downloadHeaders(ProviderHttp.downloadEndpoint("https://cdn.example.test?key=a%2Fb", hosts))
                .startsWith("GET /?key=a%2Fb HTTP/1.1"), "empty signed path is normalized");
        for (String url : new String[] {"http://cdn.example.test/video", "https://127.0.0.1/video", "https://cdn.example.test.evil.test/video",
                "https://cdn.example.test:8443/video", "https://user@cdn.example.test/video", "https://cdn.example.test/video#fragment",
                "https://cdn.example.test/video\r\nInjected:true", "https://cdn.example.test./video", "https://[::1]/video"}) {
            rejects(() -> ProviderHttp.downloadEndpoint(url, hosts));
        }
        rejects(() -> ProviderHttp.downloadEndpoint(signed, Set.of()));
        rejects(() -> ProviderHttp.approvedHosts("*.example.test"));
        String async = ProviderHttp.requestHeaders(URI.create("https://token-plan.maas.qianwenaiapi.com/api/v1/video"),
                "POST", "fixture-only-placeholder", 2, Map.of("X-DashScope-Async", "enable"));
        verify(async.contains("\r\nX-DashScope-Async: enable\r\n"), "fixed asynchronous vendor header accepted");
        for (Map<String, String> unsafe : List.of(Map.of("Authorization", "Bearer other"), Map.of("Host", "127.0.0.1"),
                Map.of("X-DashScope-Async", "enable\r\nHost:127.0.0.1"), Map.of("X-DashScope-Async", "disable"))) {
            rejects(() -> ProviderHttp.requestHeaders(URI.create("https://api.deepseek.com"), "POST", "fixture-only-placeholder", 2, unsafe));
        }
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        verify(ProviderHttp.readDownloadResponse(stream("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nFILE"), file, 4) == 4
                && file.toString(StandardCharsets.US_ASCII).equals("FILE"), "media response streamed");
        for (String rejected : new String[] {
                "HTTP/1.1 302 Found\r\nLocation: https://cdn.example.test/next\r\nContent-Length: 4\r\n\r\nFILE",
                "HTTP/1.1 404 Not Found\r\nContent-Length: 4\r\n\r\nFILE",
                "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nFILEX",
                "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nFIL",
                "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: 4\r\n\r\nFILE"}) {
            rejects(() -> ProviderHttp.readDownloadResponse(stream(rejected), OutputStream.nullOutputStream(), 4));
        }
        verify(ProviderHttp.readDownloadResponse(stream("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nFILE\r\n0\r\n\r\n"),
                OutputStream.nullOutputStream(), 4) == 4, "chunked media streamed");
        // The generated body is much larger than each read and is never materialized in memory.
        long length = 9L * 1024 * 1024;
        InputStream generated = new InputStream() {
            long remaining = length;
            @Override public int read() { if (remaining == 0) return -1; remaining--; return 0; }
            @Override public int read(byte[] buffer, int offset, int count) {
                if (remaining == 0) return -1;
                int result = (int) Math.min(remaining, count);
                java.util.Arrays.fill(buffer, offset, offset + result, (byte) 0);
                remaining -= result;
                return result;
            }
        };
        try (InputStream input = new java.io.SequenceInputStream(stream("HTTP/1.1 200 OK\r\nContent-Length: " + length + "\r\n\r\n"), generated)) {
            verify(ProviderHttp.readDownloadResponse(input, OutputStream.nullOutputStream(), length) == length, "large media copied in bounded buffers");
        }
    }

    private static InputStream stream(String value) { return new ByteArrayInputStream(value.getBytes(StandardCharsets.US_ASCII)); }

    private static void snapshotChecks(ProviderSecretCipher cipher) throws Exception {
        String url = System.getenv("STUDIO_JDBC_URL");
        if (!"true".equals(System.getenv("STUDIO_TEST_ALLOW_DATABASE_CREATE")) || url == null
                || !url.matches("jdbc:postgresql://(127[.]0[.]0[.]1|localhost):[0-9]+/guangxu_test_[a-z0-9]+")) {
            throw new IllegalArgumentException("Only a marked disposable loopback test database is permitted");
        }
        var source = new DriverManagerDataSource(url, System.getenv("STUDIO_DB_USER"), System.getenv("STUDIO_DB_PASSWORD"));
        var ownerSource = new DriverManagerDataSource(url, System.getenv("STUDIO_TEST_DB_USER"), System.getenv("STUDIO_TEST_DB_PASSWORD"));
        var owner = new JdbcTemplate(ownerSource);
        UUID id = UUID.randomUUID();
        String oldKey = "fixture-old-credential";
        String newKey = "fixture-new-credential";
        owner.update("""
                insert into studio_provider_connection
                    (id, name, alias, vendor, api_mode, base_url, credential_cipher)
                values (?, 'Snapshot fixture', ?, 'OPENAI_COMPATIBLE', 'OPENAI_COMPATIBLE', 'https://api.deepseek.com', ?)
                """, id, "snapshot-" + id.toString().replace("-", ""), cipher.encrypt(id, oldKey));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var metadataRead = new CountDownLatch(1);
            var writerAttempted = new CountDownLatch(1);
            Future<?> writer = executor.submit(() -> {
                try {
                    if (!metadataRead.await(5, TimeUnit.SECONDS)) throw new AssertionError("Snapshot reader did not start");
                    new TransactionTemplate(new DataSourceTransactionManager(ownerSource)).executeWithoutResult(transaction -> {
                        writerAttempted.countDown();
                        owner.queryForObject("select singleton from studio_catalog_control where singleton for update", Boolean.class);
                        owner.update("""
                                update studio_provider_connection set base_url = 'https://api.openai.com',
                                    credential_cipher = ?, version = version + 1 where id = ?
                                """, cipher.encrypt(id, newKey), id);
                    });
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Snapshot fixture interrupted");
                }
            });
            AtomicBoolean first = new AtomicBoolean(true);
            JdbcTemplate hooked = new JdbcTemplate(source) {
                @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... parameters) {
                    List<T> result = super.query(sql, mapper, parameters);
                    if (sql.contains("credential_cipher is not null as key_configured") && first.compareAndSet(true, false)) {
                        metadataRead.countDown();
                        try {
                            if (!writerAttempted.await(2, TimeUnit.SECONDS)) throw new AssertionError("Writer did not attempt catalog update");
                            try { writer.get(150, TimeUnit.MILLISECONDS); throw new AssertionError("Writer bypassed snapshot shared lock"); }
                            catch (TimeoutException expected) { checks++; }
                        } catch (Exception failure) { throw new IllegalStateException("Concurrent snapshot check failed", failure); }
                    }
                    return result;
                }
            };
            var service = new ManagedProviders(hooked, cipher, new ProviderHttp("api.deepseek.com,api.openai.com"),
                    new ObjectMapper(), new DataSourceTransactionManager(source));
            ManagedProviders.TestSnapshot before = service.testSnapshot(id, 1);
            verify(before.connection().baseUrl().equals("https://api.deepseek.com") && before.key().equals(oldKey), "route and key share catalog snapshot");
            verify(!before.toString().contains(oldKey) && !before.toString().contains("deepseek"), "connection test snapshot is redacted");
            writer.get(5, TimeUnit.SECONDS);
            ManagedProviders.TestSnapshot after = service.testSnapshot(id, 2);
            verify(after.connection().baseUrl().equals("https://api.openai.com") && after.key().equals(newKey), "next snapshot observes completed rotation");
            rejects(() -> service.testSnapshot(id, 1));
        } finally {
            owner.update("delete from studio_provider_connection where id = ?", id);
        }
    }

    private static ProviderHttp.Response response(String input, int limit) throws IOException {
        return ProviderHttp.readResponse(new ByteArrayInputStream(input.getBytes(StandardCharsets.US_ASCII)), limit);
    }

    private static void verify(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
        checks++;
    }

    private static void rejects(Checked operation) throws Exception {
        try { operation.run(); } catch (ApiException | IllegalArgumentException | IllegalStateException | IOException expected) { checks++; return; }
        throw new AssertionError("Expected unsafe input to be rejected");
    }

    @FunctionalInterface interface Checked { void run() throws Exception; }
}
