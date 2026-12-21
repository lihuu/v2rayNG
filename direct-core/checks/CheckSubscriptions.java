package com.v2ray.ang.directcore;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class CheckSubscriptions {
    private interface ThrowingRunnable {
        void run() throws IOException;
    }

    private static final class FakeConnection implements RuleSubscriptions.Connection {
        int status = 200;
        byte[] body = new byte[0];
        String contentType;
        IOException responseFailure;
        IOException contentTypeFailure;
        IOException inputFailure;
        InputStream streamOverride;
        boolean streamRequested;
        boolean disconnected;

        @Override
        public int getResponseCode() throws IOException {
            if (responseFailure != null) {
                throw responseFailure;
            }
            return status;
        }

        @Override
        public String getContentType() throws IOException {
            if (contentTypeFailure != null) {
                throw contentTypeFailure;
            }
            return contentType;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            streamRequested = true;
            if (inputFailure != null) {
                throw inputFailure;
            }
            if (streamOverride != null) {
                return streamOverride;
            }
            return new ByteArrayInputStream(body);
        }

        @Override
        public void disconnect() {
            disconnected = true;
        }
    }

    private static final class FakeFactory implements RuleSubscriptions.ConnectionFactory {
        final ArrayDeque<FakeConnection> queue = new ArrayDeque<FakeConnection>();
        final List<FakeConnection> issued = new ArrayList<FakeConnection>();
        final List<String> openedUrls = new ArrayList<String>();
        IOException openFailure;
        int openCalls;
        int lastConnectTimeout = -1;
        int lastReadTimeout = -1;

        FakeFactory add(FakeConnection connection) {
            queue.addLast(connection);
            return this;
        }

        FakeFactory addOk(String body) {
            FakeConnection connection = new FakeConnection();
            connection.body = utf8(body);
            return add(connection);
        }

        @Override
        public RuleSubscriptions.Connection open(
                URI uri, int connectTimeoutMs, int readTimeoutMs) throws IOException {
            openCalls++;
            lastConnectTimeout = connectTimeoutMs;
            lastReadTimeout = readTimeoutMs;
            openedUrls.add(uri.toString());
            if (openFailure != null) {
                throw openFailure;
            }
            FakeConnection connection = queue.pollFirst();
            if (connection == null) {
                throw new IOException("missing fake connection for https://leak.example/token");
            }
            issued.add(connection);
            return connection;
        }
    }

    private static final class FailingInputStream extends InputStream {
        private final byte[] prefix;
        private int position;

        FailingInputStream(byte[] prefix) {
            this.prefix = prefix;
        }

        @Override
        public int read() throws IOException {
            if (position < prefix.length) {
                return prefix[position++] & 0xFF;
            }
            throw new IOException("stream failure https://leak.example/token?secret=TOKEN");
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (position < prefix.length) {
                int count = Math.min(len, prefix.length - position);
                System.arraycopy(prefix, position, b, off, count);
                position += count;
                return count;
            }
            throw new IOException("stream failure https://leak.example/token?secret=TOKEN");
        }

        @Override
        public void close() {
        }
    }

    private CheckSubscriptions() {}

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String, String> map(String... entries) {
        if ((entries.length & 1) != 0) {
            throw new IllegalArgumentException("odd map entries");
        }
        Map<String, String> result = new LinkedHashMap<String, String>();
        for (int i = 0; i < entries.length; i += 2) {
            result.put(entries[i], entries[i + 1]);
        }
        return result;
    }

    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        java.util.Arrays.fill(chars, c);
        return new String(chars);
    }

    private static IOException expectFailure(ThrowingRunnable action, String message,
            String... forbidden) {
        try {
            action.run();
        } catch (IOException expected) {
            String text = expected.getMessage();
            check(text != null && !text.isEmpty(), message + ": missing generic message");
            check(!text.contains("https://") && !text.contains("http://"),
                    message + ": error leaked URL");
            for (String value : forbidden) {
                check(!text.contains(value), message + ": error leaked secret");
            }
            return expected;
        }
        throw new AssertionError("expected IOException: " + message);
    }

    private static void expectImmutable(Map<String, String> map, String message) {
        try {
            map.put("mutation", "bad");
            throw new AssertionError("map must be immutable: " + message);
        } catch (UnsupportedOperationException expected) {
            // expected
        }
    }

    private static void testSuccessAndImmutability() throws IOException {
        FakeFactory factory = new FakeFactory()
                .addOk("DOMAIN,example.com\n")
                .addOk("DOMAIN,example.test\n");
        RuleSubscriptions.setConnectionFactoryForTest(factory);
        try {
            String firstUrl = "https://rules.example/rules.txt?token=TOPSECRET";
            String secondUrl = "https://rules.example/direct.txt";
            Map<String, String> sources = new LinkedHashMap<String, String>();
            sources.put("remote", firstUrl);
            sources.put(secondUrl, secondUrl);
            Map<String, String> current = map(
                    "manual", "DOMAIN,manual.test\n",
                    "remote", "OLD");
            final boolean[] validated = {false};
            Map<String, String> result = RuleSubscriptions.refresh(
                    sources, current, candidate -> {
                        check(candidate.size() == 3, "validator saw whole group");
                        check("DOMAIN,manual.test\n".equals(candidate.get("manual")),
                                "manual entry retained in candidate");
                        check("DOMAIN,example.com\n".equals(candidate.get("remote")),
                                "source replaced in candidate");
                        check("DOMAIN,example.test\n".equals(candidate.get(secondUrl)),
                                "URL-named source included");
                        try {
                            candidate.put("x", "y");
                            throw new AssertionError("validator candidate must be immutable");
                        } catch (UnsupportedOperationException expected) {
                            // expected
                        }
                        validated[0] = true;
                    });
            check(validated[0], "validator must run");
            check(result.size() == 3, "result size");
            check("DOMAIN,manual.test\n".equals(result.get("manual")), "manual retained");
            check("DOMAIN,example.com\n".equals(result.get("remote")), "remote replaced");
            check("DOMAIN,example.test\n".equals(result.get(secondUrl)), "URL key retained");
            expectImmutable(result, "result");
            check("DOMAIN,manual.test\n".equals(current.get("manual")), "current manual unchanged");
            check("OLD".equals(current.get("remote")), "current remote unchanged");
            check(current.size() == 2, "current size unchanged");
            check(firstUrl.equals(sources.get("remote")), "sources unchanged");
            check(factory.openCalls == 2, "two opens");
            check(factory.lastConnectTimeout > 0
                            && factory.lastConnectTimeout <= RuleSubscriptions.CONNECT_TIMEOUT_MS,
                    "connect timeout bounded");
            check(factory.lastReadTimeout > 0
                            && factory.lastReadTimeout <= RuleSubscriptions.READ_TIMEOUT_MS,
                    "read timeout bounded");
            check(factory.issued.size() == 2
                            && factory.issued.get(0).disconnected
                            && factory.issued.get(1).disconnected,
                    "connections disconnected");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }
    }

    private static void testEmptySourcesAndNullValidator() throws IOException {
        RuleSubscriptions.setConnectionFactoryForTest(new FakeFactory());
        try {
            Map<String, String> sources = new LinkedHashMap<String, String>();
            Map<String, String> current = map("manual", "DOMAIN,manual.test\n");
            final boolean[] validated = {false};
            Map<String, String> result = RuleSubscriptions.refresh(
                    sources, current, candidate -> {
                        check(candidate.size() == 1, "empty refresh candidate size");
                        validated[0] = true;
                    });
            check(validated[0], "validator runs for empty refresh");
            check("DOMAIN,manual.test\n".equals(result.get("manual")), "manual retained");
            expectImmutable(result, "empty refresh result");
            Map<String, String> resultNullValidator = RuleSubscriptions.refresh(sources, current, null);
            check("DOMAIN,manual.test\n".equals(resultNullValidator.get("manual")),
                    "null validator still returns copy");
            expectImmutable(resultNullValidator, "null validator result");
            check(!sources.containsKey("manual"), "sources unchanged");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }
    }

    private static void testFetchFailureKeepsOldSnapshot() throws IOException {
        FakeFactory factory = new FakeFactory().addOk("NEW");
        FakeConnection failing = new FakeConnection();
        failing.responseFailure = new SocketTimeoutException(
                "timeout https://rules.example/secret?token=TOKEN");
        factory.add(failing);
        RuleSubscriptions.setConnectionFactoryForTest(factory);
        try {
            Map<String, String> sources = map(
                    "remote", "https://rules.example/secret?token=TOKEN",
                    "second", "https://rules.example/two");
            Map<String, String> current = map(
                    "remote", "OLD",
                    "manual", "MANUAL");
            final boolean[] validated = {false};
            expectFailure(() -> RuleSubscriptions.refresh(sources, current, candidate -> {
                validated[0] = true;
            }), "second source timeout", "rules.example", "TOKEN", "second", "remote");
            check(!validated[0], "validator must not run after partial fetch");
            check("OLD".equals(current.get("remote")), "old value preserved");
            check("MANUAL".equals(current.get("manual")), "manual preserved");
            check(current.size() == 2, "current not partially mutated");
            check(factory.issued.size() == 2
                            && factory.issued.get(0).disconnected
                            && factory.issued.get(1).disconnected,
                    "failed fetch disconnects all connections");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }

        FakeFactory openFactory = new FakeFactory();
        openFactory.openFailure = new IOException(
                "connect failed https://rules.example/secret?token=TOKEN");
        RuleSubscriptions.setConnectionFactoryForTest(openFactory);
        try {
            Map<String, String> current = map("remote", "OLD");
            expectFailure(() -> RuleSubscriptions.refresh(
                            map("remote", "https://rules.example/secret?token=TOKEN"),
                            current, candidate -> {
                            }),
                    "open failure", "rules.example", "TOKEN");
            check("OLD".equals(current.get("remote")), "open failure preserves old");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }

        RuleSubscriptions.setConnectionFactoryForTest(new FakeFactory());
        try {
            Map<String, String> current = map("remote", "OLD");
            expectFailure(() -> RuleSubscriptions.refresh(
                            map("remote", "https://rules.example/secret?token=TOKEN"),
                            current, candidate -> {
                            }),
                    "missing fake connection error sanitized", "rules.example", "TOKEN");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }
    }

    private static void testHttpStatusAndRedirects() throws IOException {
        int[] statuses = {204, 301, 302, 303, 307, 308, 400, 403, 404, 500};
        for (int status : statuses) {
            FakeConnection connection = new FakeConnection();
            connection.status = status;
            connection.body = utf8("DOMAIN,example.com\n");
            FakeFactory factory = new FakeFactory().add(connection);
            RuleSubscriptions.setConnectionFactoryForTest(factory);
            try {
                Map<String, String> current = map("remote", "OLD", "manual", "MANUAL");
                expectFailure(() -> RuleSubscriptions.refresh(
                                map("remote", "https://rules.example/rules?token=TOKEN"),
                                current, candidate -> {
                                }),
                        "reject status " + status, "rules.example", "TOKEN");
                check(!connection.streamRequested, "reject status " + status + " before body");
                check(connection.disconnected, "status failure disconnects " + status);
                check("OLD".equals(current.get("remote")), "status failure preserves old");
            } finally {
                RuleSubscriptions.clearConnectionFactoryForTest();
            }
        }
    }

    private static void testValidatorFailureKeepsOldSnapshot() throws IOException {
        FakeFactory factory = new FakeFactory().addOk("NEW");
        RuleSubscriptions.setConnectionFactoryForTest(factory);
        try {
            Map<String, String> sources = map(
                    "remote", "https://rules.example/rules?token=TOKEN");
            Map<String, String> current = map(
                    "remote", "OLD",
                    "manual", "MANUAL");
            final boolean[] sawCandidate = {false};
            expectFailure(() -> RuleSubscriptions.refresh(sources, current, candidate -> {
                sawCandidate[0] = true;
                check("NEW".equals(candidate.get("remote")), "validator sees new value");
                check("MANUAL".equals(candidate.get("manual")), "validator sees manual value");
                throw new IOException("invalid https://rules.example/rules?token=TOKEN");
            }), "validator rejection", "rules.example", "TOKEN");
            check(sawCandidate[0], "validator invoked");
            check("OLD".equals(current.get("remote")), "validator failure preserves old");
            check("MANUAL".equals(current.get("manual")), "validator failure preserves manual");
            check(current.size() == 2, "validator failure leaves map size");

            FakeFactory runtimeFactory = new FakeFactory().addOk("NEW");
            RuleSubscriptions.setConnectionFactoryForTest(runtimeFactory);
            expectFailure(() -> RuleSubscriptions.refresh(
                            sources, current, candidate -> {
                                throw new IllegalStateException("runtime https://rules.example/TOKEN");
                            }),
                    "validator runtime rejection", "rules.example", "TOKEN");
            check("OLD".equals(current.get("remote")), "runtime validator failure preserves old");
            check(runtimeFactory.openCalls == 1, "runtime validator tested after fetch");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }
    }

    private static void testUrlAndInputValidation() throws IOException {
        String[] invalidUrls = {
                "http://rules.example/a",
                "ftp://rules.example/a",
                "https://user:pass@rules.example/a?token=TOKEN",
                "https://user@rules.example/a",
                "https://@rules.example/a",
                " https://rules.example/a",
                "https://rules.example/a ",
                "https://rules.example/a b",
                "https://rules.example/a\nb",
                "https://rules.example/a\tb",
                "https:///missing-host",
                "https://rules.example:0/a",
                "https://rules.example:99999/a",
                "https://rules.example\\@evil/a",
                "https://[bad/a",
                "not a url",
                "",
                null
        };
        FakeFactory factory = new FakeFactory();
        RuleSubscriptions.setConnectionFactoryForTest(factory);
        try {
            for (String invalid : invalidUrls) {
                Map<String, String> sources = new LinkedHashMap<String, String>();
                sources.put("https://rules.example/keysecret?token=KEY", invalid);
                Map<String, String> current = map("manual", "MANUAL");
                expectFailure(() -> RuleSubscriptions.refresh(sources, current, candidate -> {
                        }),
                        "invalid URL", "rules.example", "TOKEN", "KEY", "pass", "user");
                check(factory.openCalls == 0, "invalid URL must not open connection");
                check("MANUAL".equals(current.get("manual")), "invalid URL preserves current");
            }

            Map<String, String> blankName = new LinkedHashMap<String, String>();
            blankName.put("   ", "https://rules.example/a");
            Map<String, String> current = map("manual", "MANUAL");
            expectFailure(() -> RuleSubscriptions.refresh(blankName, current, candidate -> {
                    }), "blank source name", "rules.example");
            Map<String, String> nullName = new LinkedHashMap<String, String>();
            nullName.put(null, "https://rules.example/a");
            expectFailure(() -> RuleSubscriptions.refresh(nullName, current, candidate -> {
                    }), "null source name", "rules.example");
            check(factory.openCalls == 0, "invalid names must not open connection");

            expectFailure(() -> RuleSubscriptions.refresh(null, current, candidate -> {
                    }), "null sources");
            expectFailure(() -> RuleSubscriptions.refresh(map(), null, candidate -> {
                    }), "null current");
            Map<String, String> badValue = new LinkedHashMap<String, String>();
            badValue.put("x", null);
            expectFailure(() -> RuleSubscriptions.refresh(badValue, current, candidate -> {
                    }), "null source value entry");

            Map<String, String> nullManualValue = new LinkedHashMap<String, String>();
            nullManualValue.put("manual", null);
            expectFailure(() -> RuleSubscriptions.refresh(map(), nullManualValue, candidate -> {
                    }), "null manual value");
            Map<String, String> blankManualName = new LinkedHashMap<String, String>();
            blankManualName.put(" ", "MANUAL");
            expectFailure(() -> RuleSubscriptions.refresh(map(), blankManualName, candidate -> {
                    }), "blank manual name");
            expectFailure(() -> RuleSubscriptions.refresh(map(), map("manual", "\uD800"), candidate -> {
                    }), "invalid UTF-16 in current");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }
    }

    private static void testLimits() throws IOException {
        FakeFactory factory = new FakeFactory();
        RuleSubscriptions.setConnectionFactoryForTest(factory);
        try {
            Map<String, String> current = map("manual", "MANUAL");

            Map<String, String> tooManySources = new LinkedHashMap<String, String>();
            for (int i = 0; i <= RuleSubscriptions.MAX_SOURCES; i++) {
                tooManySources.put("s" + i, "https://rules.example/" + i);
            }
            expectFailure(() -> RuleSubscriptions.refresh(tooManySources, current, candidate -> {
                    }), "too many sources", "rules.example");
            check(factory.openCalls == 0, "source limit checked before network");

            Map<String, String> tooManyEntries = new LinkedHashMap<String, String>();
            for (int i = 0; i <= RuleSubscriptions.MAX_ENTRIES; i++) {
                tooManyEntries.put("e" + i, "x");
            }
            expectFailure(() -> RuleSubscriptions.refresh(map(), tooManyEntries, candidate -> {
                    }), "too many current entries");
            check(factory.openCalls == 0, "entry limit checked before network");

            Map<String, String> fullEntries = new LinkedHashMap<String, String>();
            for (int i = 0; i < RuleSubscriptions.MAX_ENTRIES; i++) {
                fullEntries.put("e" + i, "x");
            }
            expectFailure(() -> RuleSubscriptions.refresh(
                            map("new", "https://rules.example/new"),
                            fullEntries, candidate -> {
                            }),
                    "union entry limit", "rules.example");
            check(factory.openCalls == 0, "union limit checked before network");

            String maxAscii = repeat('A', RuleSubscriptions.MAX_TOTAL_BYTES);
            Map<String, String> maxCurrent = map("manual", maxAscii);
            expectFailure(() -> RuleSubscriptions.refresh(
                            map("remote", "https://rules.example/rules"),
                            maxCurrent, candidate -> {
                            }),
                    "retained snapshot uses total budget", "rules.example");
            check(factory.openCalls == 0, "full retained budget rejected before network");

            String overMax = maxAscii + "A";
            Map<String, String> overCurrent = map("remote", overMax);
            expectFailure(() -> RuleSubscriptions.refresh(
                            map("remote", "https://rules.example/rules"),
                            overCurrent, candidate -> {
                            }),
                    "old snapshot included in size limit", "rules.example");
            check(factory.openCalls == 0, "oversized old snapshot rejected before network");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }

        String almostFull = repeat('A', RuleSubscriptions.MAX_TOTAL_BYTES - 10);
        FakeConnection tooLarge = new FakeConnection();
        tooLarge.body = utf8("12345678901");
        FakeFactory largeFactory = new FakeFactory().add(tooLarge);
        RuleSubscriptions.setConnectionFactoryForTest(largeFactory);
        try {
            Map<String, String> current = map("manual", almostFull);
            expectFailure(() -> RuleSubscriptions.refresh(
                            map("remote", "https://rules.example/rules?token=TOKEN"),
                            current, candidate -> {
                            }),
                    "response exceeds remaining budget", "rules.example", "TOKEN");
            check("A".equals(String.valueOf(current.get("manual").charAt(0))), "old untouched");
            check(current.get("manual").length() == RuleSubscriptions.MAX_TOTAL_BYTES - 10,
                    "old length untouched");
            check(tooLarge.disconnected, "oversized response disconnects");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }

        String exactBase = repeat('A', RuleSubscriptions.MAX_TOTAL_BYTES - 5);
        FakeFactory exactFactory = new FakeFactory().addOk("12345");
        RuleSubscriptions.setConnectionFactoryForTest(exactFactory);
        try {
            Map<String, String> current = map("manual", exactBase);
            final boolean[] validated = {false};
            Map<String, String> result = RuleSubscriptions.refresh(
                    map("remote", "https://rules.example/rules"),
                    current,
                    candidate -> validated[0] = true);
            check(validated[0], "exact budget validates");
            check("12345".equals(result.get("remote")), "exact budget response stored");
            check(exactBase.equals(result.get("manual")), "exact budget old manual stored");
            expectImmutable(result, "exact budget result");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }
    }

    private static void checkContentFailure(byte[] body, String contentType, String label)
            throws IOException {
        FakeConnection connection = new FakeConnection();
        connection.body = body;
        connection.contentType = contentType;
        FakeFactory factory = new FakeFactory().add(connection);
        RuleSubscriptions.setConnectionFactoryForTest(factory);
        try {
            Map<String, String> current = map("remote", "OLD", "manual", "MANUAL");
            expectFailure(() -> RuleSubscriptions.refresh(
                            map("remote", "https://rules.example/secret?token=TOKEN"),
                            current, candidate -> {
                            }),
                    label, "rules.example", "TOKEN");
            check("OLD".equals(current.get("remote")), label + " preserves old");
            check(connection.disconnected, label + " disconnects");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }
    }

    private static void testEncodingEmptyAndHtml() throws IOException {
        byte[][] invalidUtf8 = {
                new byte[]{(byte) 0xC3, 0x28},
                new byte[]{(byte) 0xC0, (byte) 0xAF},
                new byte[]{(byte) 0xE2, (byte) 0x82},
                new byte[]{(byte) 0xED, (byte) 0xA0, (byte) 0x80},
                new byte[]{(byte) 0xF0, (byte) 0x80, (byte) 0x80, (byte) 0x80},
                new byte[]{(byte) 0xFF}
        };
        for (byte[] bytes : invalidUtf8) {
            checkContentFailure(bytes, null, "strict UTF-8");
        }
        checkContentFailure(new byte[0], null, "empty body");
        checkContentFailure(utf8(" \n\t\r "), null, "whitespace body");
        checkContentFailure(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, null,
                "BOM-only body");
        checkContentFailure(utf8("<!DOCTYPE html><html><body>error</body></html>"), null,
                "HTML doctype");
        checkContentFailure(utf8("  \n<html>oops</html>"), null, "HTML tag");
        checkContentFailure(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '<', 'h', 't', 'm', 'l', '>'},
                null, "BOM HTML");
        checkContentFailure(utf8("<div>error</div>"), null, "HTML fragment");
        checkContentFailure(utf8("<!-- error -->"), null, "HTML comment");
        checkContentFailure(utf8("DOMAIN,example.com\n"), "text/html; charset=UTF-8",
                "HTML content type");
        checkContentFailure(utf8("DOMAIN,example.com\n"), "application/xhtml+xml",
                "XHTML content type");

        FakeConnection readFailure = new FakeConnection();
        readFailure.streamOverride = new FailingInputStream(utf8("DOMAIN,part"));
        FakeFactory factory = new FakeFactory().add(readFailure);
        RuleSubscriptions.setConnectionFactoryForTest(factory);
        try {
            Map<String, String> current = map("remote", "OLD", "manual", "MANUAL");
            expectFailure(() -> RuleSubscriptions.refresh(
                            map("remote", "https://rules.example/secret?token=TOKEN"),
                            current, candidate -> {
                            }),
                    "stream read failure", "rules.example", "TOKEN");
            check("OLD".equals(current.get("remote")), "read failure preserves old");
            check(readFailure.disconnected, "read failure disconnects");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }

        FakeConnection contentFailure = new FakeConnection();
        contentFailure.contentTypeFailure = new SocketTimeoutException(
                "content type timeout https://leak.example/token?secret=TOKEN");
        FakeFactory contentFactory = new FakeFactory().add(contentFailure);
        RuleSubscriptions.setConnectionFactoryForTest(contentFactory);
        try {
            Map<String, String> current = map("remote", "OLD");
            expectFailure(() -> RuleSubscriptions.refresh(
                            map("remote", "https://rules.example/r"),
                            current, candidate -> {
                            }),
                    "content type failure", "leak.example", "TOKEN");
            check(contentFailure.disconnected, "content type failure disconnects");
            check(contentFactory.lastConnectTimeout > 0
                            && contentFactory.lastConnectTimeout <= RuleSubscriptions.CONNECT_TIMEOUT_MS,
                    "timeout configured");
            check(contentFactory.lastReadTimeout > 0
                            && contentFactory.lastReadTimeout <= RuleSubscriptions.READ_TIMEOUT_MS,
                    "read timeout configured");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }
    }

    public static void main(String[] args) throws Exception {
        testSuccessAndImmutability();
        testEmptySourcesAndNullValidator();
        testFetchFailureKeepsOldSnapshot();
        testHttpStatusAndRedirects();
        testValidatorFailureKeepsOldSnapshot();
        testUrlAndInputValidation();
        testLimits();
        testEncodingEmptyAndHtml();
        System.out.println("java subscription tests passed");
    }
}
