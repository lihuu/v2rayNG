package com.v2ray.ang.directcore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import javax.net.ssl.HttpsURLConnection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Fetches remote rule snapshots without depending on Android or the Go engine.
 *
 * Call {@link #refresh} from a worker thread. The returned snapshot is immutable;
 * any fetch, encoding, size, or validation failure leaves the caller's current
 * snapshot untouched.
 */
public final class RuleSubscriptions {
    static final int MAX_SOURCES = 64;
    static final int MAX_ENTRIES = 1024;
    static final int MAX_TOTAL_BYTES = 4 * 1024 * 1024;
    static final int CONNECT_TIMEOUT_MS = 10_000;
    static final int READ_TIMEOUT_MS = 10_000;
    static final int TOTAL_TIMEOUT_MS = 30_000;

    private static final int MAX_URL_LENGTH = 4096;
    private static final int READ_BUFFER_SIZE = 8192;

    public interface Validator {
        void validate(Map<String, String> candidate) throws IOException;
    }

    interface Connection {
        int getResponseCode() throws IOException;

        String getContentType() throws IOException;

        InputStream getInputStream() throws IOException;

        void disconnect();
    }

    interface ConnectionFactory {
        Connection open(URI uri, int connectTimeoutMs, int readTimeoutMs) throws IOException;
    }

    private static final class Source {
        final String name;
        final URI uri;

        Source(String name, URI uri) {
            this.name = name;
            this.uri = uri;
        }
    }

    private static final class Fetched {
        final String name;
        final String body;
        final int byteLength;

        Fetched(String name, String body, int byteLength) {
            this.name = name;
            this.body = body;
            this.byteLength = byteLength;
        }
    }

    private static volatile ConnectionFactory testConnectionFactory;

    private RuleSubscriptions() {}

    static void setConnectionFactoryForTest(ConnectionFactory factory) {
        testConnectionFactory = factory;
    }

    static void clearConnectionFactoryForTest() {
        testConnectionFactory = null;
    }

    private static final ConnectionFactory DEFAULT_FACTORY = new ConnectionFactory() {
        @Override
        public Connection open(URI uri, int connectTimeoutMs, int readTimeoutMs) throws IOException {
            if (uri == null || uri.getScheme() == null
                    || !"https".equalsIgnoreCase(uri.getScheme())) {
                throw new IOException("rule source connection failed");
            }
            URL url;
            try {
                url = uri.toURL();
            } catch (IOException | RuntimeException e) {
                throw new IOException("rule source connection failed");
            }
            URLConnection raw;
            try {
                raw = url.openConnection();
            } catch (IOException | RuntimeException e) {
                throw new IOException("rule source connection failed");
            }
            if (!(raw instanceof HttpsURLConnection)) {
                if (raw instanceof HttpURLConnection) {
                    try {
                        ((HttpURLConnection) raw).disconnect();
                    } catch (RuntimeException ignored) {
                        // Best-effort cleanup; no URL is logged or reported.
                    }
                }
                throw new IOException("rule source connection failed");
            }
            final HttpsURLConnection conn = (HttpsURLConnection) raw;
            try {
                // Keep the platform TLS trust manager and hostname verifier.
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(connectTimeoutMs);
                conn.setReadTimeout(readTimeoutMs);
                conn.setUseCaches(false);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Accept-Encoding", "identity");
            } catch (IOException | RuntimeException e) {
                try {
                    conn.disconnect();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup; no URL is logged or reported.
                }
                throw new IOException("rule source connection failed");
            }
            return new Connection() {
                @Override
                public int getResponseCode() throws IOException {
                    int code;
                    try {
                        code = conn.getResponseCode();
                    } catch (IOException | RuntimeException e) {
                        throw new IOException("rule source response failed");
                    }
                    try {
                        URL actual = conn.getURL();
                        if (actual == null || !uri.equals(actual.toURI())) {
                            throw new IOException("rule source response failed");
                        }
                    } catch (URISyntaxException | RuntimeException e) {
                        throw new IOException("rule source response failed");
                    }
                    return code;
                }

                @Override
                public String getContentType() throws IOException {
                    try {
                        return conn.getContentType();
                    } catch (RuntimeException e) {
                        throw new IOException("rule source response failed");
                    }
                }

                @Override
                public InputStream getInputStream() throws IOException {
                    try {
                        InputStream in = conn.getInputStream();
                        if (in == null) {
                            throw new IOException("rule source response failed");
                        }
                        return in;
                    } catch (IOException | RuntimeException e) {
                        throw new IOException("rule source response failed");
                    }
                }

                @Override
                public void disconnect() {
                    try {
                        conn.disconnect();
                    } catch (RuntimeException ignored) {
                        // Best-effort cleanup; no URL is logged or reported.
                    }
                }
            };
        }
    };

    /**
     * Downloads all configured HTTPS rule sources and returns a complete,
     * immutable snapshot. Entries in {@code current} that are not named in
     * {@code sources} are retained. No result is returned unless every source
     * was fetched and {@code validator} accepted the whole candidate.
     */
    public static Map<String, String> refresh(
            Map<String, String> sources,
            Map<String, String> current,
            Validator validator) throws IOException {
        if (sources == null || current == null) {
            throw new IOException("rule sources and current snapshot are required");
        }
        long deadlineNanos = System.nanoTime() + TOTAL_TIMEOUT_MS * 1_000_000L;
        if (sources.size() > MAX_SOURCES) {
            throw new IOException("too many rule sources");
        }
        if (current.size() > MAX_ENTRIES) {
            throw new IOException("too many rule snapshot entries");
        }

        ConnectionFactory factory = testConnectionFactory;
        if (factory == null) {
            factory = DEFAULT_FACTORY;
        }

        List<Source> parsedSources = new ArrayList<Source>(sources.size());
        Set<String> sourceNames = new HashSet<String>();
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            String name = entry.getKey();
            if (name == null || isBlank(name)) {
                throw new IOException("invalid rule source name");
            }
            URI uri = parseSourceUrl(entry.getValue());
            parsedSources.add(new Source(name, uri));
            sourceNames.add(name);
        }

        long currentBytes = 0L;
        for (Map.Entry<String, String> entry : current.entrySet()) {
            String name = entry.getKey();
            String body = entry.getValue();
            if (name == null || isBlank(name) || body == null) {
                throw new IOException("invalid rule snapshot");
            }
            currentBytes += utf8Length(body);
            if (currentBytes > MAX_TOTAL_BYTES) {
                throw new IOException("rule snapshot too large");
            }
        }

        long unionSize = (long) current.size();
        for (Source source : parsedSources) {
            if (!current.containsKey(source.name)) {
                unionSize++;
            }
        }
        if (unionSize > MAX_ENTRIES) {
            throw new IOException("too many rule snapshot entries");
        }

        long retainedBytes = 0L;
        for (Map.Entry<String, String> entry : current.entrySet()) {
            if (!sourceNames.contains(entry.getKey())) {
                retainedBytes += utf8Length(entry.getValue());
            }
        }
        long remainingBudget = (long) MAX_TOTAL_BYTES - retainedBytes;
        if (!parsedSources.isEmpty() && remainingBudget <= 0L) {
            throw new IOException("rule snapshot too large");
        }

        List<Fetched> fetched = new ArrayList<Fetched>(parsedSources.size());
        long fetchedBytes = 0L;
        for (Source source : parsedSources) {
            int connectTimeout = boundedTimeout(CONNECT_TIMEOUT_MS, deadlineNanos);
            int readTimeout = boundedTimeout(READ_TIMEOUT_MS, deadlineNanos);
            long sourceBudget = remainingBudget - fetchedBytes;
            if (sourceBudget <= 0L) {
                throw new IOException("rule snapshot too large");
            }
            Fetched item = fetchOne(
                    factory, source, connectTimeout, readTimeout, deadlineNanos, sourceBudget);
            fetched.add(item);
            fetchedBytes += item.byteLength;
        }

        LinkedHashMap<String, String> candidate = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> entry : current.entrySet()) {
            candidate.put(entry.getKey(), entry.getValue());
        }
        for (Fetched item : fetched) {
            candidate.put(item.name, item.body);
        }
        if (candidate.size() > MAX_ENTRIES) {
            throw new IOException("too many rule snapshot entries");
        }

        Map<String, String> immutableCandidate = Collections.unmodifiableMap(candidate);
        if (validator != null) {
            try {
                validator.validate(immutableCandidate);
            } catch (IOException | RuntimeException e) {
                throw new IOException("rule validation failed");
            }
        }
        return immutableCandidate;
    }

    private static Fetched fetchOne(
            ConnectionFactory factory,
            Source source,
            int connectTimeoutMs,
            int readTimeoutMs,
            long deadlineNanos,
            long budget) throws IOException {
        Connection conn;
        try {
            conn = factory.open(source.uri, connectTimeoutMs, readTimeoutMs);
        } catch (IOException | RuntimeException e) {
            throw new IOException("rule source connection failed");
        }
        if (conn == null) {
            throw new IOException("rule source connection failed");
        }
        try {
            int code;
            try {
                code = conn.getResponseCode();
            } catch (IOException | RuntimeException e) {
                throw new IOException("rule source response failed");
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("unexpected rule source response");
            }
            String contentType;
            try {
                contentType = conn.getContentType();
            } catch (IOException | RuntimeException e) {
                throw new IOException("rule source response failed");
            }
            if (isHtmlContentType(contentType)) {
                throw new IOException("HTML rule source rejected");
            }
            InputStream in;
            try {
                in = conn.getInputStream();
            } catch (IOException | RuntimeException e) {
                throw new IOException("rule source response failed");
            }
            if (in == null) {
                throw new IOException("rule source response failed");
            }
            byte[] bytes;
            try {
                bytes = readBounded(in, budget, deadlineNanos);
            } finally {
                try {
                    in.close();
                } catch (IOException | RuntimeException ignored) {
                    // Best-effort cleanup; no URL is logged or reported.
                }
            }
            String body = decodeBody(bytes);
            return new Fetched(source.name, body, bytes.length);
        } finally {
            try {
                conn.disconnect();
            } catch (RuntimeException ignored) {
                // Best-effort cleanup; no URL is logged or reported.
            }
        }
    }

    private static byte[] readBounded(
            InputStream in, long maxBytes, long deadlineNanos) throws IOException {
        if (maxBytes <= 0L) {
            throw new IOException("rule snapshot too large");
        }
        int limit = (int) Math.min(maxBytes, (long) Integer.MAX_VALUE - 1);
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limit, READ_BUFFER_SIZE));
        byte[] buffer = new byte[READ_BUFFER_SIZE];
        int total = 0;
        while (true) {
            checkDeadline(deadlineNanos);
            int allowance = limit - total;
            int request = Math.min(buffer.length, allowance + 1);
            if (request <= 0) {
                throw new IOException("rule source response too large");
            }
            int read;
            try {
                read = in.read(buffer, 0, request);
            } catch (IOException | RuntimeException e) {
                throw new IOException("rule source read failed");
            }
            if (read < 0) {
                break;
            }
            if (read == 0) {
                throw new IOException("rule source read failed");
            }
            total += read;
            if (total > limit) {
                throw new IOException("rule source response too large");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String decodeBody(byte[] bytes) throws IOException {
        if (bytes.length == 0) {
            throw new IOException("empty rule source body");
        }
        String body;
        try {
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            body = decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new IOException("rule source is not valid UTF-8");
        }
        if (isBlank(body)) {
            throw new IOException("empty rule source body");
        }
        if (looksLikeHtml(body)) {
            throw new IOException("HTML rule source rejected");
        }
        return body;
    }

    private static URI parseSourceUrl(String raw) throws IOException {
        if (raw == null) {
            throw new IOException("invalid rule source URL");
        }
        int length = raw.length();
        if (length == 0 || length > MAX_URL_LENGTH) {
            throw new IOException("invalid rule source URL");
        }
        for (int i = 0; i < length; i++) {
            char c = raw.charAt(i);
            if (c <= 0x20 || c == 0x7F || c == '\\'
                    || Character.isWhitespace(c)
                    || Character.isSpaceChar(c)
                    || Character.isISOControl(c)) {
                throw new IOException("invalid rule source URL");
            }
        }
        URI uri;
        try {
            uri = new URI(raw);
        } catch (URISyntaxException e) {
            throw new IOException("invalid rule source URL");
        }
        if (uri.isOpaque()
                || uri.getScheme() == null
                || !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IOException("invalid rule source URL");
        }
        String authority = uri.getRawAuthority();
        if (authority == null || authority.isEmpty() || authority.indexOf('@') >= 0
                || uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            throw new IOException("invalid rule source URL");
        }
        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            throw new IOException("invalid rule source URL");
        }
        int port = uri.getPort();
        if (port == 0 || port > 65535) {
            throw new IOException("invalid rule source URL");
        }
        return uri;
    }

    private static boolean isHtmlContentType(String contentType) {
        if (contentType == null) {
            return false;
        }
        String lower = contentType.toLowerCase(Locale.ROOT);
        return lower.contains("text/html") || lower.contains("application/xhtml+xml");
    }

    private static boolean looksLikeHtml(String body) {
        int length = body.length();
        int i = 0;
        if (i < length && body.charAt(i) == '\uFEFF') {
            i++;
        }
        while (i < length
                && (Character.isWhitespace(body.charAt(i))
                || Character.isSpaceChar(body.charAt(i)))) {
            i++;
        }
        return i < length && body.charAt(i) == '<';
    }

    private static boolean isBlank(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\uFEFF' && i == 0) {
                continue;
            }
            if (!Character.isWhitespace(c) && !Character.isSpaceChar(c)) {
                return false;
            }
        }
        return true;
    }

    private static long utf8Length(String value) throws IOException {
        long total = 0L;
        int length = value.length();
        for (int i = 0; i < length; ) {
            char c = value.charAt(i);
            if (c <= 0x7F) {
                total += 1L;
                i++;
            } else if (c <= 0x7FF) {
                total += 2L;
                i++;
            } else if (Character.isHighSurrogate(c)) {
                if (i + 1 >= length || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IOException("invalid rule snapshot");
                }
                total += 4L;
                i += 2;
            } else if (Character.isLowSurrogate(c)) {
                throw new IOException("invalid rule snapshot");
            } else {
                total += 3L;
                i++;
            }
            if (total > MAX_TOTAL_BYTES) {
                throw new IOException("rule snapshot too large");
            }
        }
        return total;
    }

    private static int boundedTimeout(int preferredMs, long deadlineNanos) throws IOException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw new IOException("rule source timed out");
        }
        long remainingMs = remainingNanos / 1_000_000L;
        if (remainingMs < 1L) {
            remainingMs = 1L;
        }
        if (remainingMs > preferredMs) {
            remainingMs = preferredMs;
        }
        return (int) remainingMs;
    }

    private static void checkDeadline(long deadlineNanos) throws IOException {
        if (deadlineNanos - System.nanoTime() <= 0L) {
            throw new IOException("rule source timed out");
        }
    }
}
