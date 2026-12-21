package com.v2ray.ang.directcore;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class CheckGeoSite {
    private interface ThrowingRunnable {
        void run() throws IOException;
    }

    private static final class FakeConnection implements RuleSubscriptions.Connection {
        int status = 200;
        byte[] body = new byte[0];
        String contentType;
        IOException responseFailure;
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
            return contentType;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            streamRequested = true;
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

        FakeFactory add(FakeConnection connection) {
            queue.addLast(connection);
            return this;
        }

        FakeFactory addOk(String body) {
            FakeConnection connection = new FakeConnection();
            connection.body = utf8(body);
            return add(connection);
        }

        FakeFactory addBytes(byte[] body) {
            FakeConnection connection = new FakeConnection();
            connection.body = body;
            return add(connection);
        }

        @Override
        public RuleSubscriptions.Connection open(
                URI uri, int connectTimeoutMs, int readTimeoutMs) throws IOException {
            openCalls++;
            openedUrls.add(uri.toString());
            if (openFailure != null) {
                throw openFailure;
            }
            FakeConnection connection = queue.pollFirst();
            if (connection == null) {
                throw new IOException("missing fake connection https://fixture.invalid/token?secret=TOKEN");
            }
            issued.add(connection);
            return connection;
        }
    }

    private static final class MemoryStore implements GeoSiteCatalog.Store {
        String data;
        boolean failWrite;
        int writes;

        @Override
        public String read() throws IOException {
            return data;
        }

        @Override
        public void write(String content) throws IOException {
            writes++;
            if (failWrite) {
                throw new IOException("disk failure https://fixture.invalid/token?secret=TOKEN");
            }
            data = content;
        }
    }

    private CheckGeoSite() {}

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String sha(String value) {
        return GeoSiteCatalog.sha256Hex(utf8(value));
    }

    private static String readFile(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static GeoSiteCatalog.Source source(
            String category, String version, String url, String body) {
        return new GeoSiteCatalog.Source(
                category,
                GeoSiteCatalog.FORMAT,
                version,
                url,
                sha(body),
                GeoSiteCatalog.MAX_SOURCE_BYTES);
    }

    private static IOException expectFailure(ThrowingRunnable action, String message,
            String... forbidden) {
        try {
            action.run();
        } catch (IOException expected) {
            String text = expected.getMessage();
            check(text != null && !text.isEmpty(), message + ": missing generic message");
            check(!text.contains("https://") && !text.contains("http://"),
                    message + ": error leaked URL: " + text);
            for (String value : forbidden) {
                check(!text.contains(value), message + ": error leaked secret/content: " + text);
            }
            return expected;
        }
        throw new AssertionError("expected IOException: " + message);
    }

    private static void expectConvertFailure(
            GeoSiteCatalog.Source spec, String body, String fragment, String... forbidden) {
        IOException error = expectFailure(
                () -> GeoSiteCatalog.convertSource(spec, body), "convert failure " + fragment,
                forbidden);
        check(error.getMessage().contains(fragment),
                "message should contain " + fragment + ", got: " + error.getMessage());
    }

    private static void testFixtureConversionAndLimits(String sourceFixture, String canonical)
            throws IOException {
        String sourceText = readFile(Paths.get(sourceFixture));
        String canonicalText = readFile(Paths.get(canonical));
        String url = "https://fixture.invalid/geosite-google.source.txt";
        GeoSiteCatalog.Source spec = source("google", "fixture-v1", url, sourceText);
        GeoSiteCatalog.validateSource(spec);
        String converted = GeoSiteCatalog.convertSource(spec, sourceText);
        check(canonicalText.equals(converted), "fixture conversion mismatch:\n" + converted);
        check("geosite:google".equals(GeoSiteCatalog.ruleSetKey("google")), "stable key");

        String withBom = "\uFEFF" + sourceText;
        GeoSiteCatalog.Source bomSpec = source("google", "fixture-bom", url, withBom);
        check(canonicalText.equals(GeoSiteCatalog.convertSource(bomSpec, withBom)),
                "BOM source conversion");

        String crlf = sourceText.replace("\n", "\r\n");
        GeoSiteCatalog.Source crlfSpec = source("google", "fixture-crlf", url, crlf);
        check(canonicalText.equals(GeoSiteCatalog.convertSource(crlfSpec, crlf)),
                "CRLF source conversion");

        // Bare domain is suffix; exact/full, keyword, regexp map to distinct rule lines.
        String small = "example.com\nfull:www.example.org\nkeyword:AdTracker\nregexp:^cdn[0-9]+[.]example[.]org$\n";
        GeoSiteCatalog.Source smallSpec = source("sample", "v1", url, small);
        String smallOut = GeoSiteCatalog.convertSource(smallSpec, small);
        check(smallOut.equals("DOMAIN-SUFFIX,example.com\n"
                        + "DOMAIN,www.example.org\n"
                        + "DOMAIN-KEYWORD,adtracker\n"
                        + "DOMAIN-REGEX,^cdn[0-9]+[.]example[.]org$\n"),
                "small conversion: " + smallOut);
    }

    private static void testStrictFormatRejections() throws IOException {
        String url = "https://fixture.invalid/source.txt";
        String[] cases = {
                "include:google",
                "domain:google.com@cn",
                "domain:google.com:@cn",
                "attr:cn:google.com",
                "!google.com",
                "domain:!google.com",
                "exclude:google.com",
                "cidr:10.0.0.0/8",
                "10.0.0.0/8",
                "1.2.3.4",
                "*.google.com",
                "domain:google.com\nbroken line",
                "# only comments\n\n",
                "full:",
                "domain:bad domain.com",
        };
        String[] fragments = {
                "include",
                "attributes",
                "attributes",
                "attributes",
                "exclusions",
                "exclusions",
                "unsupported entry type",
                "unsupported entry type",
                "cidr",
                "ip literal",
                "invalid domain",
                "line 2",
                "no entries",
                "invalid entry",
                "invalid domain",
        };
        for (int i = 0; i < cases.length; i++) {
            String body = cases[i] + (cases[i].endsWith("\n") ? "" : "\n");
            GeoSiteCatalog.Source spec = source("google", "v1", url, body);
            expectConvertFailure(spec, body, fragments[i], "google.com", "secret.example");
        }

        String invalidUtf16 = "domain:\uD800.example\n";
        GeoSiteCatalog.Source surrogateSpec = new GeoSiteCatalog.Source(
                "google", GeoSiteCatalog.FORMAT, "v1", url,
                GeoSiteCatalog.sha256Hex(new byte[]{1}), GeoSiteCatalog.MAX_SOURCE_BYTES);
        expectConvertFailure(surrogateSpec, invalidUtf16, "UTF-8", "D800");

        String valid = "domain:google.com\n";
        GeoSiteCatalog.Source okSource = source("google", "v1", url, valid);
        expectConvertFailure(okSource, "", "empty");
        String tooLarge = "domain:google.com\n" + repeat('a', 64) + "\n";
        GeoSiteCatalog.Source smallLimit = new GeoSiteCatalog.Source(
                "google", GeoSiteCatalog.FORMAT, "v1", url, sha(tooLarge), 32);
        expectConvertFailure(smallLimit, tooLarge, "too large");
        GeoSiteCatalog.Source wrongDigest = new GeoSiteCatalog.Source(
                "google", GeoSiteCatalog.FORMAT, "v1", url, repeat('0', 64),
                GeoSiteCatalog.MAX_SOURCE_BYTES);
        expectConvertFailure(wrongDigest, valid, "digest mismatch");

        expectFailure(() -> GeoSiteCatalog.validateSource(new GeoSiteCatalog.Source(
                "Google", GeoSiteCatalog.FORMAT, "v1", url, sha(valid),
                GeoSiteCatalog.MAX_SOURCE_BYTES)), "uppercase category");
        expectFailure(() -> GeoSiteCatalog.validateSource(new GeoSiteCatalog.Source(
                "goo gle", GeoSiteCatalog.FORMAT, "v1", url, sha(valid),
                GeoSiteCatalog.MAX_SOURCE_BYTES)), "space category");
        expectFailure(() -> GeoSiteCatalog.validateSource(new GeoSiteCatalog.Source(
                "google", "dat", "v1", url, sha(valid),
                GeoSiteCatalog.MAX_SOURCE_BYTES)), "format");
        expectFailure(() -> GeoSiteCatalog.validateSource(new GeoSiteCatalog.Source(
                "google", GeoSiteCatalog.FORMAT, "", url, sha(valid),
                GeoSiteCatalog.MAX_SOURCE_BYTES)), "version");
        expectFailure(() -> GeoSiteCatalog.validateSource(new GeoSiteCatalog.Source(
                "google", GeoSiteCatalog.FORMAT, "v 1", url, sha(valid),
                GeoSiteCatalog.MAX_SOURCE_BYTES)), "version");
        expectFailure(() -> GeoSiteCatalog.validateSource(new GeoSiteCatalog.Source(
                "google", GeoSiteCatalog.FORMAT, "v1", url, "abc",
                GeoSiteCatalog.MAX_SOURCE_BYTES)), "sha256");
        expectFailure(() -> GeoSiteCatalog.validateSource(new GeoSiteCatalog.Source(
                "google", GeoSiteCatalog.FORMAT, "v1", "http://fixture.invalid/a", sha(valid),
                GeoSiteCatalog.MAX_SOURCE_BYTES)), "URL");
        expectFailure(() -> GeoSiteCatalog.validateSource(new GeoSiteCatalog.Source(
                "google", GeoSiteCatalog.FORMAT, "v1",
                "https://user:pass@fixture.invalid/a?token=TOKEN", sha(valid),
                GeoSiteCatalog.MAX_SOURCE_BYTES)), "URL", "TOKEN", "pass");
        expectFailure(() -> GeoSiteCatalog.validateSource(new GeoSiteCatalog.Source(
                "google", GeoSiteCatalog.FORMAT, "v1", url, sha(valid), 0)), "size limit");
        expectFailure(() -> GeoSiteCatalog.validateSource(new GeoSiteCatalog.Source(
                "google", GeoSiteCatalog.FORMAT, "v1", url, sha(valid),
                GeoSiteCatalog.MAX_SOURCE_BYTES + 1)), "size limit");
    }

    private static void testRefreshCacheAtomicRollbackAndSourceChange(
            String sourceFixture, String canonicalPath) throws IOException {
        String sourceText = readFile(Paths.get(sourceFixture));
        String canonical = readFile(Paths.get(canonicalPath));
        String url = "https://fixture.invalid/geosite-google.source.txt";
        GeoSiteCatalog.Source spec1 = source("google", "fixture-v1", url, sourceText);
        MemoryStore store = new MemoryStore();
        FakeFactory factory = new FakeFactory().addOk(sourceText);
        RuleSubscriptions.setConnectionFactoryForTest(factory);
        try {
            final java.util.concurrent.atomic.AtomicReference<Map<String, String>> validated =
                    new java.util.concurrent.atomic.AtomicReference<Map<String, String>>();
            GeoSiteCatalog.State state = GeoSiteCatalog.refresh(
                    Collections.singletonList(spec1),
                    GeoSiteCatalog.State.empty(),
                    store,
                    candidate -> {
                        validated.set(candidate);
                    },
                    1234L);
            check(validated.get() != null && validated.get().size() == 1,
                    "validator should see complete candidate");
            check(canonical.equals(validated.get().get("geosite:google")),
                    "validator candidate body");
            check(factory.openCalls == 1 && factory.issued.size() == 1
                            && factory.issued.get(0).disconnected,
                    "reused RuleSubscriptions fetch/disconnect");
            check(factory.openedUrls.get(0).equals(url), "https url opened");
            check(store.writes == 1 && store.data != null, "persisted once");
            GeoSiteCatalog.ResolvedRuleSet resolved = GeoSiteCatalog.resolve(state, spec1);
            check("geosite:google".equals(resolved.ruleSetKey)
                            && canonical.equals(resolved.body),
                    "resolve materialized rule set");
            check("fixture-v1".equals(resolved.entry.version)
                            && resolved.entry.savedAtMillis == 1234L,
                    "metadata and saved time preserved");
            Map<String, String> materialized = GeoSiteCatalog.materializeRuleSets(
                    state, Collections.singletonList(spec1));
            check(materialized.size() == 1 && canonical.equals(materialized.get("geosite:google")),
                    "materializeRuleSets");

            // Second successful refresh moves last success to previous.
            String body2 = "domain:example.org\n";
            GeoSiteCatalog.Source spec2 = source("google", "fixture-v2", url, body2);
            FakeFactory factory2 = new FakeFactory().addOk(body2);
            RuleSubscriptions.setConnectionFactoryForTest(factory2);
            GeoSiteCatalog.State state2 = GeoSiteCatalog.refresh(
                    Collections.singletonList(spec2), state, store, candidate -> {
                        check("DOMAIN-SUFFIX,example.org\n".equals(
                                candidate.get("geosite:google")), "second body");
                    }, 2345L);
            check("DOMAIN-SUFFIX,example.org\n".equals(
                    GeoSiteCatalog.resolve(state2, spec2).body), "new current");
            check(state2.previousEntries().get("google") != null
                            && "fixture-v1".equals(
                                    state2.previousEntries().get("google").version),
                    "previous cache kept");
            String storeBeforeFailure = store.data;
            int writesBeforeFailure = store.writes;

            // Network failure keeps old current/previous and persisted bytes.
            FakeFactory offline = new FakeFactory();
            offline.openFailure = new SocketTimeoutException(
                    "timeout https://fixture.invalid/token?secret=TOKEN");
            RuleSubscriptions.setConnectionFactoryForTest(offline);
            expectFailure(() -> GeoSiteCatalog.refresh(
                            Collections.singletonList(spec2), state2, store, candidate -> {
                            }, 3000L),
                    "offline refresh", "fixture.invalid", "TOKEN");
            check(store.data.equals(storeBeforeFailure)
                            && store.writes == writesBeforeFailure,
                    "offline failure leaves persisted cache unchanged");
            check("fixture-v2".equals(GeoSiteCatalog.resolve(state2, spec2).entry.version),
                    "offline failure leaves resolved cache");

            // Digest mismatch fails before commit.
            String body3 = "domain:changed.example\n";
            GeoSiteCatalog.Source badDigest = new GeoSiteCatalog.Source(
                    "google", GeoSiteCatalog.FORMAT, "fixture-v3", url,
                    repeat('0', 64), GeoSiteCatalog.MAX_SOURCE_BYTES);
            RuleSubscriptions.setConnectionFactoryForTest(new FakeFactory().addOk(body3));
            expectFailure(() -> GeoSiteCatalog.refresh(
                            Collections.singletonList(badDigest), state2, store,
                            candidate -> {
                            }, 3001L), "digest mismatch refresh");
            check(store.data.equals(storeBeforeFailure), "digest failure preserves cache");

            // Complete candidate validator rejection preserves old cache.
            GeoSiteCatalog.Source spec3 = source("google", "fixture-v3", url, body3);
            RuleSubscriptions.setConnectionFactoryForTest(new FakeFactory().addOk(body3));
            expectFailure(() -> GeoSiteCatalog.refresh(
                            Collections.singletonList(spec3), state2, store, candidate -> {
                                throw new IOException("preflight rejected TOKEN");
                            }, 3002L), "validator rejection", "TOKEN");
            check(store.data.equals(storeBeforeFailure), "validator failure preserves cache");

            // Invalid UTF-8 and HTML from downloader preserve old cache.
            RuleSubscriptions.setConnectionFactoryForTest(
                    new FakeFactory().addBytes(new byte[]{(byte) 0xC3, 0x28}));
            expectFailure(() -> GeoSiteCatalog.refresh(
                            Collections.singletonList(spec3), state2, store,
                            candidate -> {
                            }, 3003L), "invalid utf8 refresh");
            check(store.data.equals(storeBeforeFailure), "invalid utf8 preserves cache");
            RuleSubscriptions.setConnectionFactoryForTest(
                    new FakeFactory().addOk("<!DOCTYPE html><html>err</html>"));
            expectFailure(() -> GeoSiteCatalog.refresh(
                            Collections.singletonList(spec3), state2, store,
                            candidate -> {
                            }, 3004L), "html refresh");
            check(store.data.equals(storeBeforeFailure), "html failure preserves cache");

            // Store write failure preserves old persisted cache.
            MemoryStore failingStore = new MemoryStore();
            failingStore.data = store.data;
            failingStore.failWrite = true;
            RuleSubscriptions.setConnectionFactoryForTest(new FakeFactory().addOk(body3));
            expectFailure(() -> GeoSiteCatalog.refresh(
                            Collections.singletonList(spec3), state2, failingStore,
                            candidate -> {
                            }, 3005L), "store write failure", "fixture.invalid", "TOKEN");
            check(store.data.equals(storeBeforeFailure)
                            && failingStore.data.equals(storeBeforeFailure),
                    "write failure preserves old store and input state");

            // Validator is required and prevents fetching without validation.
            FakeFactory untouched = new FakeFactory().addOk(body3);
            RuleSubscriptions.setConnectionFactoryForTest(untouched);
            expectFailure(() -> GeoSiteCatalog.refresh(
                            Collections.singletonList(spec3), state2, store, null, 3006L),
                    "null validator");
            check(untouched.openCalls == 0, "null validator must not fetch");

            // Source change offline rejects reference and keeps old cache.
            String otherUrl = "https://fixture.invalid/geosite-google-alt.source.txt";
            GeoSiteCatalog.Source changed = source("google", "fixture-v4", otherUrl, body3);
            expectFailure(() -> GeoSiteCatalog.resolve(state2, changed),
                    "source change offline", "fixture.invalid", "TOKEN");
            FakeFactory changedOffline = new FakeFactory();
            changedOffline.openFailure = new IOException("offline");
            RuleSubscriptions.setConnectionFactoryForTest(changedOffline);
            expectFailure(() -> GeoSiteCatalog.refresh(
                            Collections.singletonList(changed), state2, store,
                            candidate -> {
                            }, 3007L), "source change offline refresh");
            check(store.data.equals(storeBeforeFailure), "failed source change preserves cache");

            // Successful source change stores new current and previous; new source resolves.
            RuleSubscriptions.setConnectionFactoryForTest(new FakeFactory().addOk(body3));
            GeoSiteCatalog.State state4 = GeoSiteCatalog.refresh(
                    Collections.singletonList(changed), state2, store, candidate -> {
                        check("DOMAIN-SUFFIX,changed.example\n".equals(
                                candidate.get("geosite:google")), "source changed body");
                    }, 3008L);
            check("fixture-v4".equals(
                    GeoSiteCatalog.resolve(state4, changed).entry.version),
                    "new source resolves after success");
            check(state4.previousEntries().get("google") != null
                            && "fixture-v2".equals(
                                    state4.previousEntries().get("google").version),
                    "old source entry moved to previous");

            // Rollback promotes previous same-source artifact atomically.
            int writesBeforeRollback = store.writes;
            GeoSiteCatalog.State rolled = GeoSiteCatalog.rollback(state2, store, spec1);
            check("fixture-v1".equals(GeoSiteCatalog.resolve(rolled, spec1).entry.version),
                    "rollback current");
            check(rolled.previousEntries().get("google") != null
                            && "fixture-v2".equals(
                                    rolled.previousEntries().get("google").version),
                    "rollback swaps previous");
            check(store.writes == writesBeforeRollback + 1, "rollback persisted atomically");
            expectFailure(() -> GeoSiteCatalog.rollback(rolled, store, spec3),
                    "rollback unavailable when previous is foreign source");

            // Additional categories are retained when refreshing one target.
            String cnBody = "domain:cn.example\n";
            GeoSiteCatalog.Source cn = source("cn", "v1", url, cnBody);
            RuleSubscriptions.setConnectionFactoryForTest(new FakeFactory().addOk(cnBody));
            GeoSiteCatalog.State multi = GeoSiteCatalog.refresh(
                    Collections.singletonList(cn), state4, store, candidate -> {
                        check(candidate.size() == 1, "only requested category candidate");
                    }, 4000L);
            check(multi.currentEntries().containsKey("google")
                            && multi.currentEntries().containsKey("cn"),
                    "other category retained");
            check("fixture-v4".equals(
                    GeoSiteCatalog.resolve(multi, changed).entry.version),
                    "untouched google current retained");
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }
    }

    private static void testCorruptCacheOfflineAndFileStore(
            String sourceFixture, String canonicalPath) throws IOException {
        String sourceText = readFile(Paths.get(sourceFixture));
        String canonical = readFile(Paths.get(canonicalPath));
        String url = "https://fixture.invalid/geosite-google.source.txt";
        GeoSiteCatalog.Source spec = source("google", "fixture-v1", url, sourceText);

        // First offline with no cache rejects the reference.
        expectFailure(() -> GeoSiteCatalog.resolve(GeoSiteCatalog.State.empty(), spec),
                "no cache reference", "google.com");
        MemoryStore emptyStore = new MemoryStore();
        check(GeoSiteCatalog.loadState(emptyStore).currentEntries().isEmpty(),
                "missing cache is empty state");

        MemoryStore corruptStore = new MemoryStore();
        corruptStore.data = "corrupt old dat bytes";
        expectFailure(() -> GeoSiteCatalog.loadState(corruptStore), "corrupt cache");
        expectFailure(() -> GeoSiteCatalog.decodeState(corruptStore.data), "corrupt decode");

        // Prepare a valid persisted state then tamper with body hash.
        MemoryStore store = new MemoryStore();
        RuleSubscriptions.setConnectionFactoryForTest(new FakeFactory().addOk(sourceText));
        try {
            GeoSiteCatalog.State state = GeoSiteCatalog.refresh(
                    Collections.singletonList(spec), GeoSiteCatalog.State.empty(),
                    store, candidate -> {
                    }, 1000L);
            String encoded = GeoSiteCatalog.encodeState(state);
            check(GeoSiteCatalog.decodeState(encoded).currentEntries().size() == 1,
                    "state round trip");
            String tampered = encoded.replace(
                    state.currentEntries().get("google").bodySha256, repeat('0', 64));
            check(!tampered.equals(encoded), "tamper changed cache");
            expectFailure(() -> GeoSiteCatalog.decodeState(tampered), "tampered body hash");
            corruptStore.data = tampered;
            expectFailure(() -> GeoSiteCatalog.loadState(corruptStore),
                    "tampered load state");

            // Old dat-like binary is not accepted as text cache.
            MemoryStore binaryStore = new MemoryStore();
            binaryStore.data = "\u0000\u0001\u0002GEOSITE";
            expectFailure(() -> GeoSiteCatalog.loadState(binaryStore),
                    "binary cache rejected");

            // FileStore atomic write/read/replace and corruption.
            Path dir = Files.createTempDirectory("geosite-check-");
            try {
                Path file = dir.resolve("geosite-cache.txt");
                GeoSiteCatalog.Store fileStore = new GeoSiteCatalog.FileStore(file);
                check(GeoSiteCatalog.loadState(fileStore).currentEntries().isEmpty(),
                        "missing file load empty");
                fileStore.write(encoded);
                check(GeoSiteCatalog.decodeState(fileStore.read())
                                .currentEntries().get("google").body.equals(canonical),
                        "file store round trip");
                fileStore.write(encoded);
                long files;
                try (java.util.stream.Stream<Path> list = Files.list(dir)) {
                    files = list.count();
                }
                check(files == 1, "temporary files cleaned after atomic replace: " + files);
                Files.write(file, utf8("broken-cache"));
                expectFailure(() -> GeoSiteCatalog.loadState(fileStore),
                        "corrupt cache file");
                fileStore.write(encoded);
                check(GeoSiteCatalog.decodeState(fileStore.read())
                                .currentEntries().size() == 1,
                        "file store recovers after next valid write");
                // Writing over a directory path fails and leaves it intact.
                Path dirTarget = dir.resolve("target-dir");
                Files.createDirectory(dirTarget);
                GeoSiteCatalog.Store failingFile = new GeoSiteCatalog.FileStore(dirTarget);
                expectFailure(() -> failingFile.write(encoded), "directory target write");
                check(Files.isDirectory(dirTarget), "failed write leaves target intact");
            } finally {
                deleteRecursively(dir);
            }
        } finally {
            RuleSubscriptions.clearConnectionFactoryForTest();
        }
    }


    // ------------------------------------------------------------------
    // Official binary geosite.dat tests (synthetic protobuf; no network)
    // ------------------------------------------------------------------

    private static byte[] varint(long value) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        long v = value;
        while ((v & ~0x7fL) != 0) {
            out.write((int) ((v & 0x7f) | 0x80));
            v >>>= 7;
        }
        out.write((int) v);
        return out.toByteArray();
    }

    private static byte[] tag(int field, int wire) {
        return varint(((long) field << 3) | wire);
    }

    private static byte[] concat(byte[]... parts) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }

    private static byte[] fieldVarint(int field, long value) {
        return concat(tag(field, 0), varint(value));
    }

    private static byte[] fieldBytes(int field, byte[] value) {
        return concat(tag(field, 2), varint(value.length), value);
    }

    private static byte[] fieldString(int field, String value) {
        return fieldBytes(field, utf8(value));
    }

    private static byte[] attr(String key, int valueKind, long typedValue) {
        return concat(fieldString(1, key), fieldVarint(valueKind, typedValue));
    }

    private static byte[] domain(int type, String value, byte[]... attrs) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] head = concat(fieldVarint(1, type), fieldString(2, value));
        out.write(head, 0, head.length);
        for (byte[] a : attrs) {
            byte[] f = fieldBytes(3, a);
            out.write(f, 0, f.length);
        }
        return out.toByteArray();
    }

    private static byte[] geoSite(String category, byte[]... domains) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] name = fieldString(1, category);
        out.write(name, 0, name.length);
        for (byte[] d : domains) {
            byte[] f = fieldBytes(2, d);
            out.write(f, 0, f.length);
        }
        return out.toByteArray();
    }

    private static byte[] geoSiteList(byte[]... entries) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (byte[] e : entries) {
            byte[] f = fieldBytes(1, e);
            out.write(f, 0, f.length);
        }
        return out.toByteArray();
    }

    private static byte[] sampleDat() {
        return geoSiteList(
                geoSite("GOOGLE",
                        domain(2, "google.com", attr("cn", 2, 1)),
                        domain(3, "signin.gstatic.com", attr("cn", 2, 1)),
                        domain(0, "AdTracker", attr("ads", 2, 1)),
                        domain(1, "^cdn[0-9]+[.]example[.]org$", attr("!cn", 2, 1)),
                        domain(2, "alt1-mtalk.google.com", attr("!cn", 2, 1))),
                geoSite("GEOLOCATION-!CN",
                        domain(2, "example.org"),
                        domain(1, "(^|\\\\.)comma[0-9]{1,3}\\\\.buzz$"),
                        domain(3, "exact.example")));
    }

    private static final class FakeDatConnection implements GeoSiteCatalog.DatConnection {
        int status = 200;
        String location;
        byte[] body = new byte[0];
        String contentType = "application/octet-stream";
        boolean disconnected;
        IOException failure;

        @Override
        public int getResponseCode() throws IOException {
            if (failure != null) throw failure;
            return status;
        }

        @Override
        public String getHeaderField(String name) throws IOException {
            if (failure != null) throw failure;
            return "Location".equalsIgnoreCase(name) ? location : null;
        }

        @Override
        public String getContentType() throws IOException {
            return contentType;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            if (failure != null) throw failure;
            return new ByteArrayInputStream(body);
        }

        @Override
        public void disconnect() {
            disconnected = true;
        }
    }

    private static final class FakeDatFactory implements GeoSiteCatalog.DatConnectionFactory {
        final ArrayDeque<FakeDatConnection> queue = new ArrayDeque<FakeDatConnection>();
        final List<String> urls = new ArrayList<String>();
        final List<FakeDatConnection> issued = new ArrayList<FakeDatConnection>();
        IOException openFailure;

        FakeDatFactory redirect(String location) {
            FakeDatConnection c = new FakeDatConnection();
            c.status = 302;
            c.location = location;
            queue.addLast(c);
            return this;
        }

        FakeDatFactory ok(byte[] body) {
            FakeDatConnection c = new FakeDatConnection();
            c.body = body;
            queue.addLast(c);
            return this;
        }

        @Override
        public GeoSiteCatalog.DatConnection open(URI uri, int connectTimeoutMs,
                int readTimeoutMs) throws IOException {
            urls.add(uri.toString());
            if (openFailure != null) throw openFailure;
            FakeDatConnection c = queue.pollFirst();
            if (c == null) throw new IOException("missing fake dat connection");
            issued.add(c);
            return c;
        }
    }

    private static final class MemoryDatStore implements GeoSiteCatalog.DatStore {
        String state;
        final Map<String, byte[]> blobs = new LinkedHashMap<String, byte[]>();
        boolean failStateWrite;
        boolean failBlobWrite;
        int stateWrites;
        int blobWrites;

        @Override
        public String readState() throws IOException {
            return state;
        }

        @Override
        public void writeState(String content) throws IOException {
            stateWrites++;
            if (failStateWrite) throw new IOException("state disk failure TOKEN");
            state = content;
        }

        @Override
        public byte[] readBlob(String sha256) throws IOException {
            byte[] b = blobs.get(sha256.toLowerCase(java.util.Locale.ROOT));
            if (b == null) throw new IOException("missing blob");
            return b.clone();
        }

        @Override
        public void writeBlob(String sha256, byte[] data) throws IOException {
            blobWrites++;
            if (failBlobWrite) throw new IOException("blob disk failure TOKEN");
            blobs.put(sha256.toLowerCase(java.util.Locale.ROOT), data.clone());
        }
    }

    private static void testDatParserTypesAttributesAndRejections() throws IOException {
        byte[] raw = sampleDat();
        GeoSiteCatalog.GeoSiteDat dat = GeoSiteCatalog.GeoSiteDat.parse(raw);
        check(dat.categoryCount() == 2 && dat.domainCount() == 8, "dat counts");

        GeoSiteCatalog.ExtractedCategory all = dat.extract("google");
        check("GOOGLE".equals(all.originalCategory), "original category preserved");
        check("google".equals(all.token) && "geosite:google".equals(all.ruleSetKey),
                "canonical token/key");
        check(all.rules == 5, "google rules: " + all.rules);
        check(all.body.equals(
                "DOMAIN-SUFFIX,google.com\n"
                        + "DOMAIN,signin.gstatic.com\n"
                        + "DOMAIN-KEYWORD,adtracker\n"
                        + "DOMAIN-REGEX,^cdn[0-9]+[.]example[.]org$\n"
                        + "DOMAIN-SUFFIX,alt1-mtalk.google.com\n"),
                "canonical body types: " + all.body);

        GeoSiteCatalog.ExtractedCategory cn = dat.extract("GOOGLE@CN");
        check(cn.rules == 2 && cn.token.equals("google@cn")
                        && cn.ruleSetKey.equals("geosite:google@cn"),
                "cn attr filter");
        check(cn.body.contains("google.com") && cn.body.contains("signin.gstatic.com")
                        && !cn.body.contains("adtracker"),
                "cn attr membership");

        expectFailure(() -> dat.extract("google@cn@ads"),
                "no domain has both attributes");
    }

    private static void testDatAttributeAndTypeRejections() throws IOException {
        byte[] raw = sampleDat();
        GeoSiteCatalog.GeoSiteDat dat = GeoSiteCatalog.GeoSiteDat.parse(raw);
        expectFailure(() -> dat.extract("google@cn@ads"), "no domain has both attributes");
        expectFailure(() -> dat.extract("google@missing"), "unknown attribute");
        expectFailure(() -> dat.extract("google@"), "empty attribute");
        expectFailure(() -> dat.extract("google@@cn"), "double attribute separator");
        expectFailure(() -> dat.extract("missingcategory"), "unknown category");
        expectFailure(() -> dat.extract("google@" + repeat('a', 200)), "reference too long");

        byte[] notGoogle = geoSiteList(geoSite("GOOGLE", domain(2, "google.com")));
        check(GeoSiteCatalog.GeoSiteDat.parse(notGoogle).extract("google").rules == 1,
                "single suffix");
        expectFailure(() -> GeoSiteCatalog.GeoSiteDat.parse(
                geoSiteList(geoSite("GOOGLE", domain(4, "bad.example")))),
                "unsupported domain type");
        expectFailure(() -> GeoSiteCatalog.GeoSiteDat.parse(
                geoSiteList(geoSite("GOOGLE", domain(2, "bad example")))),
                "invalid domain");
        expectFailure(() -> GeoSiteCatalog.GeoSiteDat.parse(
                geoSiteList(geoSite("GOOGLE", domain(1, "")))),
                "empty regexp rejected");
        // Unknown field in Domain message is rejected.
        byte[] badDomain = concat(fieldVarint(1, 2), fieldString(2, "a.com"), fieldVarint(9, 1));
        byte[] badGeo = concat(fieldString(1, "GOOGLE"), fieldBytes(2, badDomain));
        expectFailure(() -> GeoSiteCatalog.GeoSiteDat.parse(geoSiteList(badGeo)),
                "unknown domain field");
        // Missing typed value or both bool/int typed values are rejected.
        byte[] attrNoValue = concat(fieldString(1, "cn"));
        byte[] attrBoth = concat(fieldString(1, "cn"), fieldVarint(2, 1), fieldVarint(3, 7));
        expectFailure(() -> GeoSiteCatalog.GeoSiteDat.parse(
                geoSiteList(geoSite("GOOGLE", domain(2, "a.com", attrNoValue)))),
                "attr missing typed value");
        expectFailure(() -> GeoSiteCatalog.GeoSiteDat.parse(
                geoSiteList(geoSite("GOOGLE", domain(2, "a.com", attrBoth)))),
                "attr both typed values");
        byte[] attrUnknown = concat(fieldString(1, "cn"), fieldVarint(4, 1));
        expectFailure(() -> GeoSiteCatalog.GeoSiteDat.parse(
                geoSiteList(geoSite("GOOGLE", domain(2, "a.com", attrUnknown)))),
                "attr unknown field");
        // Truncated protobuf and duplicate categories are rejected.
        byte[] valid = sampleDat();
        expectFailure(() -> GeoSiteCatalog.GeoSiteDat.parse(
                Arrays.copyOf(valid, valid.length - 1)), "truncated dat");
        expectFailure(() -> GeoSiteCatalog.GeoSiteDat.parse(
                geoSiteList(geoSite("GOOGLE", domain(2, "a.com")),
                        geoSite("google", domain(2, "b.com")))), "duplicate category");
        expectFailure(() -> GeoSiteCatalog.GeoSiteDat.parse(new byte[0]), "empty dat");
        // Int attribute and bool false are valid typed encodings (presence semantics).
        byte[] intAttr = geoSiteList(geoSite("GOOGLE",
                domain(2, "a.com", attr("cn", 3, 7)),
                domain(2, "b.com", attr("cn", 2, 0))));
        GeoSiteCatalog.GeoSiteDat intDat = GeoSiteCatalog.GeoSiteDat.parse(intAttr);
        check(intDat.extract("google@cn").rules == 2, "int/false attr presence");
    }

    private static void testDatRefreshCacheRollbackAndLimits() throws IOException {
        byte[] dat1 = sampleDat();
        String sum1 = GeoSiteCatalog.sha256Hex(dat1) + "  geosite.dat\n";
        String fixed = "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/download/fixture-tag/";
        String asset = "https://release-assets.githubusercontent.com/github-production-release-asset/1/geosite.dat?token=TOKEN";
        GeoSiteCatalog.DatSource source = GeoSiteCatalog.officialDatSource();
        GeoSiteCatalog.DatState empty = GeoSiteCatalog.DatState.empty();
        MemoryDatStore store = new MemoryDatStore();
        expectFailure(() -> GeoSiteCatalog.loadCurrentDat(empty, store),
                "first offline no cache");
        check(GeoSiteCatalog.loadDatState(store).current() == null,
                "missing state is empty");

        FakeDatFactory factory = new FakeDatFactory()
                .redirect(fixed + "geosite.dat.sha256sum")
                .ok(utf8(sum1))
                .redirect(fixed + "geosite.dat")
                .redirect(asset)
                .ok(dat1);
        GeoSiteCatalog.setDatConnectionFactoryForTest(factory);
        try {
            final java.util.concurrent.atomic.AtomicInteger validated =
                    new java.util.concurrent.atomic.AtomicInteger();
            GeoSiteCatalog.DatState state1 = GeoSiteCatalog.refreshDat(
                    source, empty, store, dat -> {
                        validated.incrementAndGet();
                        check(dat.extract("google@cn").rules == 2, "candidate validation");
                    }, 1000L);
            check(validated.get() == 1, "validator called once");
            check(state1.current() != null
                            && "fixture-tag".equals(state1.current().version)
                            && GeoSiteCatalog.sha256Hex(dat1).equals(state1.current().rawSha256)
                            && state1.current().size == dat1.length,
                    "official redirect tag/sha metadata: "
                            + (state1.current() == null ? "null" : state1.current().version));
            check(state1.previous() == null, "no previous first refresh");
            check(factory.urls.size() == 5
                            && factory.urls.get(0).endsWith("/releases/latest/download/geosite.dat.sha256sum")
                            && factory.urls.get(1).equals(fixed + "geosite.dat.sha256sum")
                            && factory.urls.get(2).equals("https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geosite.dat")
                            && factory.urls.get(3).equals(fixed + "geosite.dat")
                            && factory.urls.get(4).startsWith("https://release-assets.githubusercontent.com/"),
                    "redirect chain: " + factory.urls);
            for (FakeDatConnection c : factory.issued) check(c.disconnected, "connection disconnected");
            check(store.state != null && store.stateWrites == 1 && store.blobWrites == 1,
                    "state and blob persisted once");
            GeoSiteCatalog.GeoSiteDat loaded = GeoSiteCatalog.loadCurrentDat(state1, store);
            check(loaded.extract("geolocation-!cn").rules == 3, "reload current dat");

            // Second refresh with changed source generation keeps previous.
            byte[] dat2 = geoSiteList(geoSite("GOOGLE",
                    domain(2, "new.example", attr("cn", 2, 1))));
            String sum2 = GeoSiteCatalog.sha256Hex(dat2) + "  geosite.dat\n";
            String fixed2 = "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/download/fixture-v2/";
            FakeDatFactory factory2 = new FakeDatFactory()
                    .redirect(fixed2 + "geosite.dat.sha256sum").ok(utf8(sum2))
                    .redirect(fixed2 + "geosite.dat").redirect(asset).ok(dat2);
            GeoSiteCatalog.setDatConnectionFactoryForTest(factory2);
            GeoSiteCatalog.DatState state2 = GeoSiteCatalog.refreshDat(
                    source, state1, store, dat -> dat.extract("google@cn"), 2000L);
            check("fixture-v2".equals(state2.current().version)
                            && state2.previous() != null
                            && "fixture-tag".equals(state2.previous().version),
                    "second generation previous retained");
            check(state2.current().rawSha256.equals(GeoSiteCatalog.sha256Hex(dat2)),
                    "new current sha");

            // Digest mismatch, malformed checksum, HTML, network failure, validator failure keep state.
            String beforeState = store.state;
            Map<String, byte[]> beforeBlobs = new LinkedHashMap<String, byte[]>();
            for (Map.Entry<String, byte[]> e : store.blobs.entrySet()) {
                beforeBlobs.put(e.getKey(), e.getValue().clone());
            }
            GeoSiteCatalog.DatSource mismatch = new GeoSiteCatalog.DatSource(
                    fixed + "geosite.dat", fixed + "geosite.dat.sha256sum",
                    GeoSiteCatalog.MAX_DAT_BYTES);
            GeoSiteCatalog.setDatConnectionFactoryForTest(new FakeDatFactory()
                    .ok(utf8(repeat('0', 64) + "  geosite.dat\n"))
                    .ok(dat1));
            expectFailure(() -> GeoSiteCatalog.refreshDat(mismatch, state2, store, d -> {}, 3000L),
                    "digest mismatch");
            check(store.state.equals(beforeState) && store.blobs.size() == beforeBlobs.size(),
                    "digest mismatch preserves cache");
            GeoSiteCatalog.setDatConnectionFactoryForTest(new FakeDatFactory()
                    .ok(utf8("not-a-checksum")));
            expectFailure(() -> GeoSiteCatalog.refreshDat(mismatch, state2, store, d -> {}, 3001L),
                    "malformed checksum");
            GeoSiteCatalog.setDatConnectionFactoryForTest(new FakeDatFactory()
                    .ok(utf8("<!DOCTYPE html><html>err</html>")));
            expectFailure(() -> GeoSiteCatalog.refreshDat(mismatch, state2, store, d -> {}, 3002L),
                    "html checksum response");
            FakeDatFactory offline = new FakeDatFactory();
            offline.openFailure = new SocketTimeoutException("timeout TOKEN");
            GeoSiteCatalog.setDatConnectionFactoryForTest(offline);
            expectFailure(() -> GeoSiteCatalog.refreshDat(mismatch, state2, store, d -> {}, 3003L),
                    "network failure", "TOKEN");
            GeoSiteCatalog.setDatConnectionFactoryForTest(new FakeDatFactory()
                    .ok(utf8(sum1)).ok(dat1));
            expectFailure(() -> GeoSiteCatalog.refreshDat(mismatch, state2, store, d -> {
                throw new IOException("preflight rejected TOKEN");
            }, 3004L), "validator rejection", "TOKEN");
            check(store.state.equals(beforeState), "failed updates preserve state");
            check(store.state.equals(beforeState) && store.blobs.size() == beforeBlobs.size(),
                    "failed updates preserve blobs count");

            // Write failures preserve persisted state.
            MemoryDatStore failState = new MemoryDatStore();
            failState.state = store.state;
            failState.blobs.putAll(beforeBlobs);
            failState.failStateWrite = true;
            GeoSiteCatalog.setDatConnectionFactoryForTest(new FakeDatFactory()
                    .ok(utf8(sum1)).ok(dat1));
            expectFailure(() -> GeoSiteCatalog.refreshDat(mismatch, state2, failState, d -> {}, 3005L),
                    "state write failure", "TOKEN");
            check(failState.state.equals(beforeState), "state write failure keeps old state");
            MemoryDatStore failBlob = new MemoryDatStore();
            failBlob.state = store.state;
            failBlob.blobs.putAll(beforeBlobs);
            failBlob.failBlobWrite = true;
            GeoSiteCatalog.setDatConnectionFactoryForTest(new FakeDatFactory()
                    .ok(utf8(sum1)).ok(dat1));
            expectFailure(() -> GeoSiteCatalog.refreshDat(mismatch, state2, failBlob, d -> {}, 3006L),
                    "blob write failure", "TOKEN");
            check(failBlob.state.equals(beforeState), "blob write failure keeps old state");

            // Disallowed redirect host and redirect loop are rejected.
            GeoSiteCatalog.setDatConnectionFactoryForTest(new FakeDatFactory()
                    .ok(utf8(sum1)).redirect("https://evil.example/geosite.dat"));
            expectFailure(() -> GeoSiteCatalog.refreshDat(mismatch, state2, store, d -> {}, 3007L),
                    "disallowed redirect", "evil.example");
            FakeDatFactory loop = new FakeDatFactory().ok(utf8(sum1));
            for (int i = 0; i < 10; i++) {
                loop.redirect(fixed + "geosite.dat");
            }
            GeoSiteCatalog.setDatConnectionFactoryForTest(loop);
            expectFailure(() -> GeoSiteCatalog.refreshDat(mismatch, state2, store, d -> {}, 3008L),
                    "redirect loop");

            // Size limit: source maxBytes smaller than dat rejected.
            GeoSiteCatalog.DatSource tiny = new GeoSiteCatalog.DatSource(
                    fixed + "geosite.dat", fixed + "geosite.dat.sha256sum", 16);
            GeoSiteCatalog.setDatConnectionFactoryForTest(new FakeDatFactory()
                    .ok(utf8(sum1)).ok(dat1));
            expectFailure(() -> GeoSiteCatalog.refreshDat(tiny, state2, store, d -> {}, 3009L),
                    "source size limit");

            // Rollback promotes previous same source generation.
            GeoSiteCatalog.DatState rolled = GeoSiteCatalog.rollbackDat(state2, store);
            check("fixture-tag".equals(rolled.current().version)
                            && "fixture-v2".equals(rolled.previous().version),
                    "rollback swaps generations");
            check(GeoSiteCatalog.loadCurrentDat(rolled, store).extract("google").rules == 5,
                    "rollback dat readable");
            // No previous rollback fails.
            MemoryDatStore oneStore = new MemoryDatStore();
            GeoSiteCatalog.setDatConnectionFactoryForTest(new FakeDatFactory()
                    .ok(utf8(sum1)).ok(dat1));
            GeoSiteCatalog.DatState oneState = GeoSiteCatalog.refreshDat(
                    mismatch, GeoSiteCatalog.DatState.empty(), oneStore, d -> {}, 4001L);
            expectFailure(() -> GeoSiteCatalog.rollbackDat(oneState, oneStore),
                    "rollback unavailable without previous");

            // Corrupted state/blob rejected; file store atomic and corruption behavior.
            MemoryDatStore corrupt = new MemoryDatStore();
            corrupt.state = "corrupt dat bytes";
            expectFailure(() -> GeoSiteCatalog.loadDatState(corrupt), "corrupt state");
            expectFailure(() -> GeoSiteCatalog.decodeDatState("GEOSITE-DAT-CACHE-V1\nC\tbad"),
                    "corrupt state fields");
            MemoryDatStore corruptBlob = new MemoryDatStore();
            corruptBlob.state = store.state;
            for (Map.Entry<String, byte[]> e : beforeBlobs.entrySet()) {
                corruptBlob.blobs.put(e.getKey(), e.getValue().clone());
            }
            String currentSha = state2.current().rawSha256;
            corruptBlob.blobs.put(currentSha, new byte[]{1, 2, 3});
            expectFailure(() -> GeoSiteCatalog.loadCurrentDat(state2, corruptBlob),
                    "corrupt blob digest");
            Path dir = Files.createTempDirectory("geosite-dat-check-");
            try {
                GeoSiteCatalog.DatFileStore fileStore = new GeoSiteCatalog.DatFileStore(dir);
                check(GeoSiteCatalog.loadDatState(fileStore).current() == null,
                        "missing dat state empty");
                FakeDatFactory fileFactory = new FakeDatFactory()
                        .ok(utf8(sum1)).ok(dat1);
                GeoSiteCatalog.setDatConnectionFactoryForTest(fileFactory);
                GeoSiteCatalog.DatState fileState = GeoSiteCatalog.refreshDat(
                        mismatch, GeoSiteCatalog.DatState.empty(), fileStore, d -> {}, 6000L);
                check("fixture-tag".equals(fileState.current().version),
                        "fixed source version: " + fileState.current().version);
                check(GeoSiteCatalog.loadCurrentDat(fileState, fileStore).extract("google").rules == 5,
                        "file store reload");
                // Corrupt state file fails; restoring state file recovers.
                Files.write(dir.resolve("geosite-state.txt"), utf8("broken"));
                expectFailure(() -> GeoSiteCatalog.loadDatState(fileStore),
                        "corrupt file state");
                Files.write(dir.resolve("geosite-state.txt"),
                        utf8(GeoSiteCatalog.encodeDatState(fileState)));
                check(GeoSiteCatalog.loadCurrentDat(fileState, fileStore).categoryCount() == 2,
                        "file store recovers after state restore");
                // Corrupt blob fails.
                Path blob = dir.resolve("blobs").resolve(fileState.current().rawSha256 + ".dat");
                Files.write(blob, new byte[]{9, 9, 9});
                expectFailure(() -> GeoSiteCatalog.loadCurrentDat(fileState, fileStore),
                        "corrupt file blob");
                // Materialize immutable rule set and verify corruption/missing.
                Path mat = dir.resolve("materialized");
                String body = "DOMAIN-SUFFIX,google.com\n";
                String matPath = GeoSiteCatalog.materializeRuleSet(mat, body);
                String bodySha = GeoSiteCatalog.sha256Hex(utf8(body));
                check(matPath.equals(GeoSiteCatalog.verifyMaterializedRuleSet(mat, bodySha).toString()),
                        "materialized verify");
                Files.write(Paths.get(matPath), utf8("tampered\n"));
                expectFailure(() -> GeoSiteCatalog.verifyMaterializedRuleSet(mat, bodySha),
                        "materialized corruption");
                Files.delete(Paths.get(matPath));
                expectFailure(() -> GeoSiteCatalog.verifyMaterializedRuleSet(mat, bodySha),
                        "materialized missing");
                expectFailure(() -> GeoSiteCatalog.materializeRuleSet(mat,
                                repeat('a', GeoSiteCatalog.MAX_EXTRACTED_BYTES + 1)),
                        "materialized size limit");
            } finally {
                deleteRecursively(dir);
            }
            check(GeoSiteCatalog.loadDatState(fileStoreSafe(store)).current() != null,
                    "store retained");
        } finally {
            GeoSiteCatalog.clearDatConnectionFactoryForTest();
        }
    }

    private static GeoSiteCatalog.DatStore fileStoreSafe(GeoSiteCatalog.DatStore store) {
        return store;
    }

    private static void testRealDatIfProvided(Path path) throws IOException {
        byte[] raw = Files.readAllBytes(path);
        String digest = GeoSiteCatalog.sha256Hex(raw);
        check(digest.equals(GeoSiteCatalog.VERIFIED_GEOSITE_SHA256),
                "verified sha mismatch: " + digest);
        check(raw.length == GeoSiteCatalog.VERIFIED_GEOSITE_BYTES,
                "verified size mismatch: " + raw.length);
        GeoSiteCatalog.GeoSiteDat dat = GeoSiteCatalog.GeoSiteDat.parse(raw);
        check(dat.categoryCount() == 1569 && dat.domainCount() == 548045,
                "real dat counts: " + dat.categoryCount() + "/" + dat.domainCount());
        GeoSiteCatalog.ExtractedCategory google = dat.extract("google");
        check("GOOGLE".equals(google.originalCategory) && google.rules == 970,
                "real google category");
        GeoSiteCatalog.ExtractedCategory googleCn = dat.extract("google@cn");
        check(googleCn.rules == 126, "real google@cn");
        GeoSiteCatalog.ExtractedCategory googleBang = dat.extract("google@!cn");
        check(googleBang.rules == 7, "real google@!cn");
        expectFailure(() -> dat.extract("google@missing"),
                "real unsupported attribute");
        GeoSiteCatalog.ExtractedCategory cn = dat.extract("cn");
        check(cn.rules == 108260
                        && cn.body.getBytes(StandardCharsets.UTF_8).length == 2876870,
                "real cn size: " + cn.rules + "/" + cn.body.getBytes(StandardCharsets.UTF_8).length);
        GeoSiteCatalog.ExtractedCategory nonCn = dat.extract("geolocation-!cn");
        check(nonCn.rules == 26869
                        && nonCn.body.getBytes(StandardCharsets.UTF_8).length == 767475,
                "real geolocation-!cn size: " + nonCn.rules + "/"
                        + nonCn.body.getBytes(StandardCharsets.UTF_8).length);
        GeoSiteCatalog.ExtractedCategory ads = dat.extract("category-ads-all");
        check(ads.rules == 216795, "real category-ads-all: " + ads.rules);
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        if (Files.isDirectory(path)) {
            try (java.util.stream.Stream<Path> children = Files.list(path)) {
                for (Path child : (Iterable<Path>) children::iterator) {
                    deleteRecursively(child);
                }
            }
        }
        Files.deleteIfExists(path);
    }

    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("source and canonical fixture paths required");
        }
        testFixtureConversionAndLimits(args[0], args[1]);
        testStrictFormatRejections();
        testRefreshCacheAtomicRollbackAndSourceChange(args[0], args[1]);
        testCorruptCacheOfflineAndFileStore(args[0], args[1]);
        testDatParserTypesAttributesAndRejections();
        testDatAttributeAndTypeRejections();
        testDatRefreshCacheRollbackAndLimits();
        if (args.length >= 3) {
            testRealDatIfProvided(Paths.get(args[2]));
            System.out.println("java geosite real-source checks passed");
        }
        System.out.println("java geosite catalog tests passed");
    }
}
