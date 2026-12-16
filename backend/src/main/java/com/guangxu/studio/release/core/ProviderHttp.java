package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** A small bounded HTTP/1.1 transport which pins validated DNS answers for TLS. */
@Component
@Profile("release")
public final class ProviderHttp {
    private static final ExecutorService DNS = Executors.newVirtualThreadPerTaskExecutor();
    private static final ScheduledThreadPoolExecutor DEADLINES = deadlines();
    private final Set<String> hosts;

    public record Response(int status, byte[] body) {}
    private record ResponseHead(int status, Map<String, String> headers) {}

    public ProviderHttp(@Value("${STUDIO_PROVIDER_ALLOWED_HOSTS:api.deepseek.com,api.openai.com,ark.cn-beijing.volces.com,token-plan.maas.qianwenaiapi.com,maas.qianwenaiapi.com,api.minimax.cn,api-beijing.klingai.com,open.bigmodel.cn,openrouter.ai,tokendance.space}") String configuredHosts) {
        hosts = approvedHosts(configuredHosts);
    }

    public static Set<String> approvedHosts(String configuredHosts) {
        Set<String> parsed = new HashSet<>();
        for (String item : configuredHosts.split(",")) {
            if (item.isBlank()) continue;
            String host = item.strip().toLowerCase(Locale.ROOT);
            if (!hostname(host)) throw new IllegalStateException("Provider allowlist contains an invalid hostname");
            parsed.add(host);
        }
        return Set.copyOf(parsed);
    }

    public List<String> allowedHosts() { return hosts.stream().sorted().toList(); }

    public String canonicalBaseUrl(String value) {
        if (value == null || value.length() > 500) throw endpointError();
        try {
            URI uri = URI.create(value.strip());
            String host = uri.getHost();
            if (!"https".equals(uri.getScheme()) || host == null || !hostname(host.toLowerCase(Locale.ROOT))
                    || !hosts.contains(host.toLowerCase(Locale.ROOT)) || (uri.getPort() != -1 && uri.getPort() != 443)
                    || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) throw endpointError();
            String prefix = uri.getRawPath();
            if (prefix == null || prefix.isEmpty()) prefix = "";
            else prefix = safePath(prefix).replaceAll("/+$", "");
            return "https://" + host.toLowerCase(Locale.ROOT) + prefix;
        } catch (IllegalArgumentException malformed) {
            throw endpointError();
        }
    }

    public String safePath(String value) {
        if (value == null || value.length() > 300 || !value.matches("/[A-Za-z0-9._~/-]*") || value.contains("//")) throw endpointError();
        for (String segment : value.split("/")) if (segment.equals(".") || segment.equals("..")) throw endpointError();
        return value;
    }

    public Response request(ManagedProviders.Connection connection, String method, String relativePath,
            byte[] body, String key, int maxBytes, Duration timeout) throws IOException {
        return request(connection, method, relativePath, body, key, maxBytes, timeout, Map.of());
    }

    public Response request(ManagedProviders.Connection connection, String method, String relativePath,
            byte[] body, String key, int maxBytes, Duration timeout, Map<String, String> extraHeaders) throws IOException {
        return request(connection, method, relativePath, Map.of(), body, key, maxBytes, timeout, extraHeaders, 256 * 1024);
    }

    public Response request(ManagedProviders.Connection connection, String method, String relativePath, Map<String, String> query,
            byte[] body, String key, int maxBytes, Duration timeout) throws IOException {
        return request(connection, method, relativePath, query, body, key, maxBytes, timeout, Map.of(), 256 * 1024);
    }

    /** Only the approved product pipeline endpoints may carry an encoded local image. */
    public Response requestWithProductImage(ManagedProviders.Connection connection, String relativePath,
            byte[] body, String key, int maxBytes, Duration timeout, Map<String, String> extraHeaders) throws IOException {
        boolean chat = "OPENAI_COMPATIBLE".equals(connection.apiMode())
                && connection.chatPath().equals(relativePath);
        boolean generation = MediaProviderRules.isQwenMedia(connection.apiMode())
                && MediaProviderRules.fixedBase(connection.apiMode()).equals(connection.baseUrl()) && (
                "/api/v1/services/aigc/multimodal-generation/generation".equals(relativePath)
                || "/api/v1/services/aigc/video-generation/video-synthesis".equals(relativePath));
        if (!chat && !generation) throw new IOException("Reference image endpoint is unavailable");
        return request(connection, "POST", relativePath, Map.of(), body, key, maxBytes, timeout, extraHeaders, 8 * 1024 * 1024);
    }

    private Response request(ManagedProviders.Connection connection, String method, String relativePath, Map<String, String> query,
            byte[] body, String key, int maxBytes, Duration timeout, Map<String, String> extraHeaders,
            int maxRequestBytes) throws IOException {
        if (!Set.of("GET", "POST").contains(method) || maxBytes < 1 || maxBytes > 64 * 1024 * 1024
                || key == null || !key.matches("[!-~]{8,8191}")) throw new IOException("Invalid provider request");
        validateTimeout(timeout);
        byte[] payload = body == null ? new byte[0] : body;
        if (payload.length > maxRequestBytes) throw new IOException("Provider request exceeds limit");
        URI endpoint = requestEndpoint(connection, method, relativePath, query);
        return exchange(endpoint, requestHeaders(endpoint, method, key, payload.length, extraHeaders), payload, timeout,
                input -> readResponse(input, maxBytes));
    }

    URI requestEndpoint(ManagedProviders.Connection connection, String method, String relativePath, Map<String, String> query)
            throws IOException {
        try {
            String suffix = querySuffix(connection, method, relativePath, query);
            return URI.create(canonicalBaseUrl(connection.baseUrl()) + safePath(relativePath) + suffix);
        } catch (ApiException | IllegalArgumentException invalid) {
            throw new IOException("Provider endpoint is not approved");
        }
    }

    private static String querySuffix(ManagedProviders.Connection connection, String method, String path, Map<String, String> query)
            throws IOException {
        if (query != null && query.isEmpty()) return "";
        if (query == null || query.size() != 1 || !"GET".equals(method)) throw new IOException("Unsupported provider query");
        if (openRouterContent(connection, path) && query.equals(Map.of("index", "0"))) return "?index=0";
        if (MediaProviderRules.isMiniMaxMedia(connection.apiMode())
                && MediaProviderRules.fixedBase(connection.apiMode()).equals(connection.baseUrl())) {
            String parameter = switch (path) {
                case "/v1/query/video_generation" -> "task_id";
                case "/v1/files/retrieve" -> "file_id";
                default -> "";
            };
            String value = query.get(parameter);
            // Opaque task identifiers contain only unreserved ASCII characters.
            if (!parameter.isEmpty() && value != null && value.matches("[A-Za-z0-9_-]{1,160}")) return "?" + parameter + "=" + value;
        }
        throw new IOException("Unsupported provider query");
    }

    private static boolean openRouterContent(ManagedProviders.Connection connection, String path) {
        return "OPENROUTER_MEDIA".equals(connection.apiMode())
                && MediaProviderRules.fixedBase(connection.apiMode()).equals(connection.baseUrl())
                && path != null && path.matches("/videos/[A-Za-z0-9_-]{1,160}/content");
    }

    /** OpenRouter serves result bytes from a fixed authenticated path on its configured API origin. */
    public void downloadProviderResult(ManagedProviders.Connection connection, String relativePath, Map<String, String> query,
            String key, Path file, long maxBytes, Duration timeout) throws IOException {
        if (!openRouterContent(connection, relativePath) || !Map.of("index", "0").equals(query)
                || key == null || !key.matches("[!-~]{8,8191}")) throw new IOException("Provider content endpoint is not approved");
        validateDownload(file, maxBytes, timeout);
        URI endpoint = requestEndpoint(connection, "GET", relativePath, query);
        streamDownload(endpoint, downloadHeaders(endpoint, key), file, maxBytes, timeout);
    }

    /** Downloads approved signed media URLs without forwarding provider authorization. */
    public long download(String url, Path file, Set<String> approvedDownloadHosts, long maxBytes, Duration timeout) throws IOException {
        validateDownload(file, maxBytes, timeout);
        URI endpoint = downloadEndpoint(url, approvedDownloadHosts);
        return streamDownload(endpoint, downloadHeaders(endpoint), file, maxBytes, timeout);
    }

    private static void validateDownload(Path file, long maxBytes, Duration timeout) throws IOException {
        validateTimeout(timeout);
        if (maxBytes < 1 || maxBytes > 512L * 1024 * 1024 || file == null
                || !file.isAbsolute() || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid provider download");
        }
    }

    private long streamDownload(URI endpoint, String headers, Path file, long maxBytes, Duration timeout) throws IOException {
        // The destination is an existing private staging file, never a provider-controlled path.
        try (OutputStream output = Files.newOutputStream(file, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
            return exchange(endpoint, headers, new byte[0], timeout,
                    input -> readDownloadResponse(input, output, maxBytes));
        }
    }

    static URI downloadEndpoint(String url, Set<String> approvedDownloadHosts) throws IOException {
        if (url == null || url.length() > 16 * 1024 || approvedDownloadHosts == null || approvedDownloadHosts.isEmpty()) {
            throw new IOException("Provider download endpoint is not approved");
        }
        try {
            URI endpoint = URI.create(url);
            String host = endpoint.getHost();
            if (!"https".equals(endpoint.getScheme()) || host == null || !hostname(host.toLowerCase(Locale.ROOT))
                    || !approvedDownloadHosts.contains(host.toLowerCase(Locale.ROOT))
                    || endpoint.getUserInfo() != null || endpoint.getRawFragment() != null
                    || (endpoint.getPort() != -1 && endpoint.getPort() != 443)) {
                throw new IOException("Provider download endpoint is not approved");
            }
            // Signed queries must be preserved exactly, and request targets must remain ASCII.
            endpoint = URI.create(endpoint.toASCIIString());
            String target = target(endpoint);
            if (!target.chars().allMatch(value -> value >= 33 && value <= 126)) {
                throw new IOException("Invalid provider download target");
            }
            return endpoint;
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Provider download endpoint is not approved");
        }
    }

    static String requestHeaders(URI endpoint, String method, String key, int payloadLength,
            Map<String, String> extraHeaders) throws IOException {
        if (extraHeaders == null || extraHeaders.size() > 1 || extraHeaders.entrySet().stream().anyMatch(entry ->
                !"X-DashScope-Async".equals(entry.getKey()) || !"enable".equals(entry.getValue()))) {
            throw new IOException("Unsupported provider header");
        }
        return method + " " + target(endpoint) + " HTTP/1.1\r\nHost: " + endpoint.getHost()
                + "\r\nAuthorization: Bearer " + key
                + "\r\nUser-Agent: Guangxu-Provider/1\r\nAccept: application/json\r\nAccept-Encoding: identity"
                + (extraHeaders.isEmpty() ? "" : "\r\nX-DashScope-Async: enable")
                + "\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: " + payloadLength + "\r\n\r\n";
    }

    static String downloadHeaders(URI endpoint) {
        return downloadHeaders(endpoint, null);
    }

    private static String downloadHeaders(URI endpoint, String key) {
        return "GET " + target(endpoint) + " HTTP/1.1\r\nHost: " + endpoint.getHost()
                + (key == null ? "" : "\r\nAuthorization: Bearer " + key)
                + "\r\nUser-Agent: Guangxu-Media/1\r\nAccept: */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n";
    }

    private static String target(URI endpoint) {
        String path = endpoint.getRawPath();
        return (path == null || path.isEmpty() ? "/" : path)
                + (endpoint.getRawQuery() == null ? "" : "?" + endpoint.getRawQuery());
    }

    private static void validateTimeout(Duration timeout) throws IOException {
        if (timeout == null || timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofMinutes(2)) > 0) {
            throw new IOException("Invalid provider timeout");
        }
    }

    @FunctionalInterface private interface ResponseReader<T> { T read(InputStream input) throws IOException; }

    private static <T> T exchange(URI endpoint, String headers, byte[] payload, Duration timeout, ResponseReader<T> reader)
            throws IOException {
        long deadline = System.nanoTime() + timeout.toNanos();
        InetAddress[] addresses = resolve(endpoint.getHost(), deadline);
        if (addresses.length == 0 || Arrays.stream(addresses).anyMatch(address -> !publicAddress(address))) {
            throw new IOException("Provider address is not public");
        }
        // Fall back between validated addresses only while establishing TCP;
        // once any request bytes are sent there is no automatic retry.
        Socket raw = connect(addresses, deadline);
        ScheduledFuture<?> watchdog = null;
        try (raw) {
            watchdog = DEADLINES.schedule(() -> {
                try { raw.close(); } catch (IOException ignored) { }
            }, remaining(deadline), TimeUnit.NANOSECONDS);
            raw.setSoTimeout(milliseconds(deadline));
            // Connect to the validated address, but authenticate the original DNS name.
            try (SSLSocket socket = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(raw, endpoint.getHost(), 443, true)) {
                SSLParameters tls = socket.getSSLParameters();
                tls.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setServerNames(List.of(new SNIHostName(endpoint.getHost())));
                socket.setSSLParameters(tls);
                socket.setEnabledProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
                socket.setSoTimeout(milliseconds(deadline));
                socket.startHandshake();
                OutputStream output = socket.getOutputStream();
                output.write(headers.getBytes(StandardCharsets.US_ASCII));
                output.write(payload);
                output.flush();
                return reader.read(socket.getInputStream());
            }
        } finally {
            if (watchdog != null) watchdog.cancel(false);
        }
    }

    static Response readResponse(InputStream input, int maxBytes) throws IOException {
        ResponseHead head = readHead(input);
        ByteArrayOutputStream body = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        readBody(input, head, body, maxBytes);
        return new Response(head.status(), body.toByteArray());
    }

    static long readDownloadResponse(InputStream input, OutputStream output, long maxBytes) throws IOException {
        ResponseHead head = readHead(input);
        // Do not follow redirects or write error pages into a successful media result.
        if (head.status() != 200) throw new IOException("Provider media download is unavailable");
        return readBody(input, head, output, maxBytes);
    }

    private static ResponseHead readHead(InputStream input) throws IOException {
        String statusLine = line(input, 8192);
        if (!statusLine.matches("HTTP/1\\.[01] [2-5][0-9]{2}(?: [\\x20-\\x7e]*)?")) throw new IOException("Invalid provider response status");
        int status = Integer.parseInt(statusLine.substring(9, 12));
        Map<String, String> headers = new HashMap<>();
        int headerBytes = statusLine.length() + 2;
        for (int count = 0; ; count++) {
            String entry = line(input, 8192);
            headerBytes += entry.length() + 2;
            if (headerBytes > 64 * 1024 || count > 1000) throw new IOException("Provider headers exceed limit");
            if (entry.isEmpty()) break;
            int separator = entry.indexOf(':');
            if (separator < 1 || !entry.substring(0, separator).matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) throw new IOException("Invalid provider header");
            String name = entry.substring(0, separator).toLowerCase(Locale.ROOT);
            String value = entry.substring(separator + 1).strip();
            if (headers.putIfAbsent(name, value) != null && Set.of("content-length", "transfer-encoding", "content-encoding").contains(name)) {
                throw new IOException("Ambiguous provider response framing");
            }
        }
        if (!headers.getOrDefault("content-encoding", "identity").equalsIgnoreCase("identity")) throw new IOException("Unsupported provider encoding");
        if (headers.containsKey("transfer-encoding") && headers.containsKey("content-length")) throw new IOException("Ambiguous provider response framing");
        return new ResponseHead(status, headers);
    }

    private static long readBody(InputStream input, ResponseHead head, OutputStream body, long maxBytes) throws IOException {
        Map<String, String> headers = head.headers();
        if (head.status() == 204 || head.status() == 304) return 0;
        long received = 0;
        if (headers.containsKey("transfer-encoding")) {
            if (!"chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) throw new IOException("Unsupported provider framing");
            for (int count = 0; ; count++) {
                if (count > 100000) throw new IOException("Too many provider chunks");
                String chunk = line(input, 1024).split(";", 2)[0];
                if (!chunk.matches("[0-9A-Fa-f]{1,8}")) throw new IOException("Invalid provider chunk");
                long size = Long.parseLong(chunk, 16);
                if (size > maxBytes - received) throw new IOException("Provider response exceeds limit");
                if (size == 0) {
                    int bytes = 0;
                    while (true) {
                        String trailer = line(input, 8192);
                        bytes += trailer.length() + 2;
                        if (bytes > 64 * 1024) throw new IOException("Provider trailers exceed limit");
                        if (trailer.isEmpty()) break;
                    }
                    break;
                }
                copy(input, body, size);
                received += size;
                if (input.read() != '\r' || input.read() != '\n') throw new IOException("Invalid provider chunk ending");
            }
        } else if (headers.containsKey("content-length")) {
            String length = headers.get("content-length");
            if (!length.matches("[0-9]{1,10}")) throw new IOException("Invalid provider content length");
            long size = Long.parseLong(length);
            if (size > maxBytes) throw new IOException("Provider response exceeds limit");
            copy(input, body, size);
            received = size;
        } else {
            byte[] buffer = new byte[8192];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (count > maxBytes - received) throw new IOException("Provider response exceeds limit");
                body.write(buffer, 0, count);
                received += count;
            }
        }
        return received;
    }

    private static void copy(InputStream input, OutputStream output, long length) throws IOException {
        byte[] buffer = new byte[(int) Math.min(8192, Math.max(length, 1))];
        while (length > 0) {
            int count = input.read(buffer, 0, (int) Math.min(buffer.length, length));
            if (count == -1) throw new EOFException("Truncated provider response");
            output.write(buffer, 0, count);
            length -= count;
        }
    }

    private static String line(InputStream input, int max) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int value; ; ) {
            value = input.read();
            if (value == -1) throw new EOFException("Truncated provider response headers");
            if (value == '\r') {
                if (input.read() != '\n') throw new IOException("Invalid provider response line ending");
                return line.toString(StandardCharsets.US_ASCII);
            }
            if (value < 32 || value > 126 || line.size() >= max) throw new IOException("Invalid provider response header");
            line.write(value);
        }
    }

    static boolean publicAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int first = bytes[0] & 255, second = bytes[1] & 255, third = bytes[2] & 255;
            return first != 0 && first != 10 && first != 127 && first < 224
                    && !(first == 100 && second >= 64 && second <= 127)
                    && !(first == 169 && second == 254) && !(first == 172 && second >= 16 && second <= 31)
                    && !(first == 192 && (second == 168 || (second == 0 && (third == 0 || third == 2))))
                    && !(first == 198 && (second == 18 || second == 19 || (second == 51 && third == 100)))
                    && !(first == 203 && second == 0 && third == 113);
        }
        if (bytes.length != 16 || (bytes[0] & 0xe0) != 0x20) return false;
        // Exclude documentation and IPv4 transition ranges from globally routed IPv6.
        return !((bytes[0] & 255) == 0x20 && (bytes[1] & 255) == 0x02)
                && !((bytes[0] & 255) == 0x20 && (bytes[1] & 255) == 0x01 && bytes[2] == 0 && bytes[3] == 0)
                && !((bytes[0] & 255) == 0x20 && (bytes[1] & 255) == 0x01 && (bytes[2] & 255) == 0x0d && (bytes[3] & 255) == 0xb8);
    }

    private static InetAddress[] resolve(String host, long deadline) throws IOException {
        Future<InetAddress[]> result = DNS.submit(() -> InetAddress.getAllByName(host));
        try { return result.get(remaining(deadline), TimeUnit.NANOSECONDS); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IOException("Provider DNS lookup interrupted"); }
        catch (Exception failure) { throw new IOException("Provider DNS lookup failed"); }
        finally { result.cancel(true); }
    }

    private static Socket connect(InetAddress[] addresses, long deadline) throws IOException {
        InetAddress[] ordered = addresses.clone();
        Arrays.sort(ordered, Comparator.comparingInt(address -> address.getAddress().length));
        for (InetAddress address : ordered) {
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(address, 443), Math.min(7000, milliseconds(deadline)));
                return socket;
            } catch (IOException failure) {
                socket.close();
            }
        }
        throw new IOException("Cannot connect to provider");
    }

    private static boolean hostname(String value) {
        return value.length() <= 253 && value.contains(".") && !value.matches("[0-9.]+")
                && value.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+");
    }

    private static long remaining(long deadline) throws IOException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new IOException("Provider request timed out");
        return remaining;
    }

    private static int milliseconds(long deadline) throws IOException {
        return (int) Math.max(1, Math.min(Integer.MAX_VALUE, TimeUnit.NANOSECONDS.toMillis(remaining(deadline))));
    }

    private static ScheduledThreadPoolExecutor deadlines() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "provider-http-deadlines"); thread.setDaemon(true); return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private static ApiException endpointError() {
        return new ApiException(400, "INVALID_PROVIDER_ENDPOINT", "请填写服务器批准域名的 HTTPS 地址，使用 443 端口及不含参数的接口路径");
    }
}
