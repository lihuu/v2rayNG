package com.v2ray.ang.directcore;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Strict GeoSite text source catalog and local cache.
 *
 * <p>The only accepted source format is the strict text subset below, based on
 * V2Fly domain-list-community source text. This class converts source entries
 * into the canonical rule lines consumed by the existing Go route parser and
 * ruleSets/preflight path. It does not parse or route rules itself and never
 * reads Xray {@code geosite.dat}.
 *
 * <pre>
 * # full-line comment
 * domain:example.com      DOMAIN-SUFFIX,example.com (also bare example.com)
 * full:www.example.com    DOMAIN,www.example.com
 * keyword:tracker         DOMAIN-KEYWORD,tracker
 * regexp:^cdn[0-9]+\.x$   DOMAIN-REGEX,^cdn[0-9]+\.x$
 * </pre>
 *
 * include/recursive entries, attributes (@), exclusions (!), CIDR/IP entries,
 * unknown prefixes and malformed lines are rejected with a line number. The
 * downloader is reused from {@link RuleSubscriptions}; the returned candidate
 * is not persisted until a caller-supplied validator (for example the existing
 * Go preflight) accepts the complete ruleSets map.
 */
public final class GeoSiteCatalog {
    /** Strict V2Fly domain-list-community text subset, version 1. */
    public static final String FORMAT = "v2fly-domain-list-community-text-v1";
    public static final int MAX_SOURCE_BYTES = 1024 * 1024;
    public static final int MAX_CONVERTED_BYTES = 4 * 1024 * 1024;
    public static final int MAX_CATEGORIES = 64;
    public static final int MAX_ENTRIES = 100000;
    public static final int MAX_VERSION_LENGTH = 64;
    public static final int MAX_CATEGORY_LENGTH = 64;

    private static final String CACHE_HEADER = "GEOSITE-CACHE-V1";
    private static final int MAX_URL_LENGTH = 4096;
    private static final int MAX_DOMAIN_LENGTH = 253;
    private static final int MAX_KEYWORD_LENGTH = 253;
    private static final int MAX_REGEX_LENGTH = 4096;
    private static final Pattern CATEGORY_PATTERN =
            Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
    private static final Pattern VERSION_PATTERN =
            Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern SHA256_PATTERN =
            Pattern.compile("[0-9a-fA-F]{64}");

    private GeoSiteCatalog() {}

    /** Immutable source descriptor with a fixed HTTPS URL, version and digest. */
    public static final class Source {
        public final String category;
        public final String format;
        public final String version;
        public final String url;
        public final String sha256;
        public final int maxBytes;

        public Source(
                String category,
                String format,
                String version,
                String url,
                String sha256) {
            this(category, format, version, url, sha256, MAX_SOURCE_BYTES);
        }

        public Source(
                String category,
                String format,
                String version,
                String url,
                String sha256,
                int maxBytes) {
            this.category = category;
            this.format = format;
            this.version = version;
            this.url = url;
            this.sha256 = sha256;
            this.maxBytes = maxBytes;
        }
    }

    /** Validated cache artifact. {@code body} is canonical ruleSet text. */
    public static final class Entry {
        public final String category;
        public final String format;
        public final String version;
        public final String sourceDigest;
        public final String rawSha256;
        public final String bodySha256;
        public final long savedAtMillis;
        public final String body;

        Entry(
                String category,
                String format,
                String version,
                String sourceDigest,
                String rawSha256,
                String bodySha256,
                long savedAtMillis,
                String body) {
            this.category = category;
            this.format = format;
            this.version = version;
            this.sourceDigest = sourceDigest;
            this.rawSha256 = rawSha256;
            this.bodySha256 = bodySha256;
            this.savedAtMillis = savedAtMillis;
            this.body = body;
        }
    }

    /** Immutable cache state holding last successful and previous entries. */
    public static final class State {
        private final Map<String, Entry> current;
        private final Map<String, Entry> previous;

        State(Map<String, Entry> current, Map<String, Entry> previous) {
            this.current = new LinkedHashMap<String, Entry>(current);
            this.previous = new LinkedHashMap<String, Entry>(previous);
        }

        public static State empty() {
            return new State(Collections.<String, Entry>emptyMap(),
                    Collections.<String, Entry>emptyMap());
        }

        public Map<String, Entry> currentEntries() {
            return Collections.unmodifiableMap(current);
        }

        public Map<String, Entry> previousEntries() {
            return Collections.unmodifiableMap(previous);
        }
    }

    /** Resolved rule set for one stable category ID. */
    public static final class ResolvedRuleSet {
        public final String category;
        public final String ruleSetKey;
        public final String body;
        public final Entry entry;

        ResolvedRuleSet(String category, String ruleSetKey, String body, Entry entry) {
            this.category = category;
            this.ruleSetKey = ruleSetKey;
            this.body = body;
            this.entry = entry;
        }
    }

    /** Persistent raw string storage. Implementations must keep old data on write failure. */
    public interface Store {
        String read() throws IOException;

        void write(String content) throws IOException;
    }

    /** Validates the complete candidate ruleSets before any cache commit. */
    public interface CandidateValidator {
        void validate(Map<String, String> candidateRuleSets) throws IOException;
    }

    /**
     * Host/Android file store using a temporary sibling and atomic rename where
     * supported. A failed write removes the temporary file and leaves the old file.
     */
    public static final class FileStore implements Store {
        private final Path path;

        public FileStore(Path path) {
            if (path == null) {
                throw new IllegalArgumentException("path");
            }
            this.path = path;
        }

        @Override
        public String read() throws IOException {
            if (!Files.exists(path)) {
                return null;
            }
            byte[] bytes = Files.readAllBytes(path);
            return decodeUtf8(bytes, "geosite cache is not valid UTF-8");
        }

        @Override
        public void write(String content) throws IOException {
            if (content == null) {
                throw new IOException("geosite cache write failed");
            }
            byte[] bytes = strictUtf8Bytes(content, "geosite cache write failed");
            Path absolute = path.toAbsolutePath();
            Path parent = absolute.getParent();
            if (parent == null) {
                throw new IOException("geosite cache write failed");
            }
            Path temp = null;
            boolean moved = false;
            try {
                Files.createDirectories(parent);
                temp = Files.createTempFile(parent, ".geosite-cache-", ".tmp");
                Files.write(temp, bytes);
                try {
                    Files.move(temp, absolute, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING);
                }
                moved = true;
            } catch (IOException | RuntimeException e) {
                throw new IOException("geosite cache write failed");
            } finally {
                if (temp != null && !moved) {
                    try {
                        Files.deleteIfExists(temp);
                    } catch (IOException | RuntimeException ignored) {
                        // Best effort cleanup; the old cache file is left intact.
                    }
                }
            }
        }
    }

    public static String ruleSetKey(String category) throws IOException {
        validateCategory(category);
        return "geosite:" + category;
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] out = digest.digest(data);
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) {
                sb.append(Character.forDigit((b >>> 4) & 0x0f, 16));
                sb.append(Character.forDigit(b & 0x0f, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    public static String sha256Hex(String value) throws IOException {
        return sha256Hex(strictUtf8Bytes(value, "geosite input is invalid"));
    }

    public static void validateSource(Source source) throws IOException {
        if (source == null) {
            throw new IOException("geosite: invalid source");
        }
        validateCategory(source.category);
        if (!FORMAT.equals(source.format)) {
            throw new IOException("geosite: unsupported source format");
        }
        if (source.version == null
                || !VERSION_PATTERN.matcher(source.version).matches()) {
            throw new IOException("geosite: invalid source version");
        }
        validateSourceUrl(source.url);
        if (source.sha256 == null
                || !SHA256_PATTERN.matcher(source.sha256).matches()) {
            throw new IOException("geosite: invalid source sha256");
        }
        if (source.maxBytes < 1 || source.maxBytes > MAX_SOURCE_BYTES) {
            throw new IOException("geosite: invalid source size limit");
        }
    }

    /** Computes a non-reversible identifier for the configured source URL. */
    public static String sourceDigest(Source source) throws IOException {
        validateSource(source);
        return sha256Hex(source.url);
    }

    /**
     * Validates digest, size, strict UTF-8, non-empty entries and converts a
     * domain-list-community text subset into canonical rule lines.
     */
    public static String convertSource(Source source, String rawBody) throws IOException {
        validateSource(source);
        if (rawBody == null) {
            throw new IOException("geosite: empty source body");
        }
        byte[] rawBytes = strictUtf8Bytes(rawBody, "geosite: source is not valid UTF-8");
        if (rawBytes.length == 0) {
            throw new IOException("geosite: empty source body");
        }
        if (rawBytes.length > source.maxBytes || rawBytes.length > MAX_SOURCE_BYTES) {
            throw new IOException("geosite: source body too large");
        }
        String actualRaw = sha256Hex(rawBytes);
        if (!actualRaw.equals(source.sha256.toLowerCase(Locale.ROOT))) {
            throw new IOException("geosite: source digest mismatch");
        }
        String text = rawBody;
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        List<String> lines = splitLines(text);
        StringBuilder out = new StringBuilder();
        int entries = 0;
        int outBytes = 0;
        for (int i = 0; i < lines.size(); i++) {
            int lineNo = i + 1;
            String line = lines.get(i).trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            for (int j = 0; j < line.length(); j++) {
                char c = line.charAt(j);
                if (c < 0x20 || c == 0x7f) {
                    throw lineError(lineNo, "invalid control character");
                }
            }
            if (line.indexOf('@') >= 0) {
                throw lineError(lineNo, "attributes are not supported");
            }
            if (line.startsWith("!")) {
                throw lineError(lineNo, "exclusions are not supported");
            }
            String kind;
            String value;
            int colon = line.indexOf(':');
            if (colon >= 0) {
                String prefix = line.substring(0, colon).toLowerCase(Locale.ROOT);
                value = line.substring(colon + 1);
                if ("include".equals(prefix)) {
                    throw lineError(lineNo, "include is not supported");
                }
                if ("attr".equals(prefix) || "attribute".equals(prefix)) {
                    throw lineError(lineNo, "attributes are not supported");
                }
                if (!"domain".equals(prefix)
                        && !"full".equals(prefix)
                        && !"keyword".equals(prefix)
                        && !"regexp".equals(prefix)) {
                    throw lineError(lineNo, "unsupported entry type");
                }
                kind = prefix;
            } else {
                if (line.indexOf('/') >= 0) {
                    throw lineError(lineNo, "cidr is not supported");
                }
                if (looksLikeIpv4(line)) {
                    throw lineError(lineNo, "ip literal is not supported");
                }
                kind = "domain";
                value = line;
            }
            if (value.isEmpty() || !value.equals(value.trim())) {
                throw lineError(lineNo, "invalid entry");
            }
            if (value.startsWith("!")) {
                throw lineError(lineNo, "exclusions are not supported");
            }
            String rendered;
            if ("full".equals(kind)) {
                String domain = normalizeDomain(value);
                if (domain == null) {
                    throw lineError(lineNo, "invalid domain");
                }
                rendered = "DOMAIN," + domain;
            } else if ("domain".equals(kind)) {
                if (value.indexOf('/') >= 0) {
                    throw lineError(lineNo, "cidr is not supported");
                }
                if (looksLikeIpv4(value)) {
                    throw lineError(lineNo, "ip literal is not supported");
                }
                String domain = normalizeDomain(value);
                if (domain == null) {
                    throw lineError(lineNo, "invalid domain");
                }
                rendered = "DOMAIN-SUFFIX," + domain;
            } else if ("keyword".equals(kind)) {
                String keyword = normalizeKeyword(value);
                if (keyword == null) {
                    throw lineError(lineNo, "invalid keyword");
                }
                rendered = "DOMAIN-KEYWORD," + keyword;
            } else {
                validateRegexp(value, lineNo);
                rendered = "DOMAIN-REGEX," + value;
            }
            entries++;
            if (entries > MAX_ENTRIES) {
                throw lineError(lineNo, "too many entries");
            }
            out.append(rendered).append('\n');
            outBytes += utf8Length(rendered) + 1;
            if (outBytes > MAX_CONVERTED_BYTES) {
                throw new IOException("geosite: converted rule set too large");
            }
        }
        if (entries == 0) {
            throw new IOException("geosite: source has no entries");
        }
        String body = out.toString();
        validateCanonicalBody(body);
        return body;
    }

    public static String encodeState(State state) throws IOException {
        if (state == null) {
            throw new IOException("geosite cache is invalid");
        }
        StringBuilder out = new StringBuilder();
        out.append(CACHE_HEADER).append('\n');
        appendEntries(out, 'C', state.current);
        appendEntries(out, 'P', state.previous);
        return out.toString();
    }

    public static State decodeState(String raw) throws IOException {
        if (raw == null || raw.isEmpty()) {
            throw new IOException("geosite cache is corrupt");
        }
        String[] lines = raw.split("\n", -1);
        if (lines.length == 0 || !CACHE_HEADER.equals(lines[0])) {
            throw new IOException("geosite cache is corrupt");
        }
        Map<String, Entry> current = new LinkedHashMap<String, Entry>();
        Map<String, Entry> previous = new LinkedHashMap<String, Entry>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty() && i == lines.length - 1) {
                break;
            }
            if (line.isEmpty()) {
                throw new IOException("geosite cache is corrupt");
            }
            String[] fields = line.split("\t", -1);
            if (fields.length != 9
                    || fields[0].length() != 1
                    || (fields[0].charAt(0) != 'C' && fields[0].charAt(0) != 'P')) {
                throw new IOException("geosite cache is corrupt");
            }
            String marker = fields[0];
            String category = fields[1];
            String format = fields[2];
            String version = fields[3];
            String sourceDigest = fields[4];
            String rawSha256 = fields[5];
            String bodySha256 = fields[6];
            long savedAt;
            try {
                savedAt = Long.parseLong(fields[7]);
            } catch (NumberFormatException e) {
                throw new IOException("geosite cache is corrupt");
            }
            byte[] bodyBytes;
            try {
                bodyBytes = Base64.getDecoder().decode(fields[8]);
            } catch (IllegalArgumentException e) {
                throw new IOException("geosite cache is corrupt");
            }
            String body = decodeUtf8(bodyBytes, "geosite cache is corrupt");
            Entry entry = new Entry(category, format, version, sourceDigest,
                    rawSha256, bodySha256, savedAt, body);
            validateEntry(entry);
            Map<String, Entry> target = marker.equals("C") ? current : previous;
            if (target.containsKey(category)) {
                throw new IOException("geosite cache is corrupt");
            }
            target.put(category, entry);
        }
        return new State(current, previous);
    }

    /** Reads cache state; a missing file is empty, corrupt data throws. */
    public static State loadState(Store store) throws IOException {
        if (store == null) {
            throw new IOException("geosite cache read failed");
        }
        String raw;
        try {
            raw = store.read();
        } catch (IOException | RuntimeException e) {
            throw new IOException("geosite cache read failed");
        }
        if (raw == null) {
            return State.empty();
        }
        try {
            return decodeState(raw);
        } catch (IOException | RuntimeException e) {
            throw new IOException("geosite cache is corrupt");
        }
    }

    /**
     * Downloads all requested HTTPS sources through RuleSubscriptions, validates
     * metadata, format, size, UTF-8, digest, non-empty entries and the complete
     * candidate ruleSets via {@code validator}, then atomically commits the new
     * state. Any failure leaves {@code state} and {@code store} unchanged.
     */
    public static State refresh(
            List<Source> sources,
            State state,
            Store store,
            CandidateValidator validator,
            long nowMillis) throws IOException {
        if (sources == null || sources.isEmpty()
                || sources.size() > MAX_CATEGORIES
                || state == null || store == null || validator == null
                || nowMillis < 0L) {
            throw new IOException("geosite: invalid refresh request");
        }
        final Map<String, Source> byCategory = new LinkedHashMap<String, Source>();
        final Map<String, String> fetchSources = new LinkedHashMap<String, String>();
        for (Source source : sources) {
            validateSource(source);
            if (byCategory.containsKey(source.category)) {
                throw new IOException("geosite: duplicate source category");
            }
            byCategory.put(source.category, source);
            fetchSources.put(source.category, source.url);
        }

        final Map<String, Entry> prepared = new LinkedHashMap<String, Entry>();
        final Map<String, String> candidateRuleSets = new LinkedHashMap<String, String>();
        RuleSubscriptions.refresh(fetchSources,
                Collections.<String, String>emptyMap(),
                new RuleSubscriptions.Validator() {
                    @Override
                    public void validate(Map<String, String> candidate) throws IOException {
                        if (candidate == null || candidate.size() != byCategory.size()) {
                            throw new IOException("geosite candidate mismatch");
                        }
                        for (Map.Entry<String, Source> item : byCategory.entrySet()) {
                            String category = item.getKey();
                            Source source = item.getValue();
                            String raw = candidate.get(category);
                            if (raw == null) {
                                throw new IOException("geosite candidate mismatch");
                            }
                            String body = convertSource(source, raw);
                            Entry entry = new Entry(
                                    category,
                                    source.format,
                                    source.version,
                                    sourceDigest(source),
                                    source.sha256.toLowerCase(Locale.ROOT),
                                    sha256Hex(strictUtf8Bytes(body,
                                            "geosite: converted body is invalid")),
                                    nowMillis,
                                    body);
                            validateEntry(entry);
                            prepared.put(category, entry);
                            candidateRuleSets.put(ruleSetKey(category), body);
                        }
                        validator.validate(Collections.unmodifiableMap(candidateRuleSets));
                    }
                });

        if (prepared.size() != byCategory.size()) {
            throw new IOException("geosite: candidate incomplete");
        }
        State next = new State(state.current, state.previous);
        for (Map.Entry<String, Entry> item : prepared.entrySet()) {
            Entry old = next.current.get(item.getKey());
            if (old != null && !sameArtifact(old, item.getValue())) {
                next.previous.put(item.getKey(), old);
            }
            next.current.put(item.getKey(), item.getValue());
        }
        String encoded = encodeState(next);
        try {
            store.write(encoded);
        } catch (IOException | RuntimeException e) {
            throw new IOException("geosite cache write failed");
        }
        return next;
    }

    /**
     * Resolves a category for ruleSets materialization. Only an entry matching
     * the exact source format, version, URL digest and expected content digest
     * is accepted; missing/corrupt/foreign caches fail closed.
     */
    public static ResolvedRuleSet resolve(State state, Source source) throws IOException {
        if (state == null) {
            throw new IOException("geosite cache is invalid");
        }
        validateSource(source);
        String digest = sourceDigest(source);
        Entry current = state.current.get(source.category);
        ResolvedRuleSet matched = matchEntry(current, source, digest);
        if (matched != null) {
            return matched;
        }
        Entry previous = state.previous.get(source.category);
        matched = matchEntry(previous, source, digest);
        if (matched != null) {
            return matched;
        }
        throw new IOException("geosite: no valid cached source for category " + source.category);
    }

    /** Materializes complete ruleSets for the requested categories or fails closed. */
    public static Map<String, String> materializeRuleSets(
            State state, List<Source> sources) throws IOException {
        if (state == null || sources == null || sources.size() > MAX_CATEGORIES) {
            throw new IOException("geosite: invalid materialize request");
        }
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (Source source : sources) {
            ResolvedRuleSet resolved = resolve(state, source);
            if (out.containsKey(resolved.ruleSetKey)) {
                throw new IOException("geosite: duplicate source category");
            }
            out.put(resolved.ruleSetKey, resolved.body);
        }
        return Collections.unmodifiableMap(out);
    }

    /** Promotes the previous same-source artifact back to current atomically. */
    public static State rollback(State state, Store store, Source source) throws IOException {
        if (state == null || store == null) {
            throw new IOException("geosite rollback unavailable");
        }
        validateSource(source);
        String digest = sourceDigest(source);
        Entry previous = state.previous.get(source.category);
        if (matchEntry(previous, source, digest) == null) {
            throw new IOException("geosite rollback unavailable");
        }
        State next = new State(state.current, state.previous);
        Entry current = next.current.get(source.category);
        next.current.put(source.category, previous);
        if (current != null) {
            try {
                validateEntry(current);
                next.previous.put(source.category, current);
            } catch (IOException e) {
                next.previous.remove(source.category);
            }
        } else {
            next.previous.remove(source.category);
        }
        String encoded = encodeState(next);
        try {
            store.write(encoded);
        } catch (IOException | RuntimeException e) {
            throw new IOException("geosite cache write failed");
        }
        return next;
    }

    private static ResolvedRuleSet matchEntry(Entry entry, Source source, String digest)
            throws IOException {
        if (entry == null) {
            return null;
        }
        if (!entry.category.equals(source.category)
                || !entry.format.equals(source.format)
                || !entry.version.equals(source.version)
                || !entry.sourceDigest.equals(digest)
                || !entry.rawSha256.equals(source.sha256.toLowerCase(Locale.ROOT))) {
            return null;
        }
        validateEntry(entry);
        return new ResolvedRuleSet(entry.category, "geosite:" + entry.category, entry.body, entry);
    }

    private static boolean sameArtifact(Entry a, Entry b) {
        return a.category.equals(b.category)
                && a.format.equals(b.format)
                && a.version.equals(b.version)
                && a.sourceDigest.equals(b.sourceDigest)
                && a.rawSha256.equals(b.rawSha256)
                && a.bodySha256.equals(b.bodySha256);
    }

    private static void appendEntries(StringBuilder out, char marker, Map<String, Entry> entries)
            throws IOException {
        for (Entry entry : entries.values()) {
            validateEntry(entry);
            String encodedBody = Base64.getEncoder().encodeToString(
                    strictUtf8Bytes(entry.body, "geosite cache is invalid"));
            out.append(marker).append('\t')
                    .append(entry.category).append('\t')
                    .append(entry.format).append('\t')
                    .append(entry.version).append('\t')
                    .append(entry.sourceDigest).append('\t')
                    .append(entry.rawSha256).append('\t')
                    .append(entry.bodySha256).append('\t')
                    .append(entry.savedAtMillis).append('\t')
                    .append(encodedBody).append('\n');
        }
    }

    private static void validateEntry(Entry entry) throws IOException {
        if (entry == null) {
            throw new IOException("geosite cache is corrupt");
        }
        validateCategory(entry.category);
        if ((!FORMAT.equals(entry.format))
                || entry.version == null
                || !VERSION_PATTERN.matcher(entry.version).matches()
                || entry.sourceDigest == null
                || !SHA256_PATTERN.matcher(entry.sourceDigest).matches()
                || entry.rawSha256 == null
                || !SHA256_PATTERN.matcher(entry.rawSha256).matches()
                || entry.bodySha256 == null
                || !SHA256_PATTERN.matcher(entry.bodySha256).matches()
                || entry.savedAtMillis < 0L
                || entry.body == null) {
            throw new IOException("geosite cache is corrupt");
        }
        byte[] bodyBytes = strictUtf8Bytes(entry.body, "geosite cache is corrupt");
        if (bodyBytes.length == 0 || bodyBytes.length > MAX_CONVERTED_BYTES) {
            throw new IOException("geosite cache is corrupt");
        }
        if (!sha256Hex(bodyBytes).equals(entry.bodySha256.toLowerCase(Locale.ROOT))) {
            throw new IOException("geosite cache is corrupt");
        }
        validateCanonicalBody(entry.body);
    }

    private static void validateCanonicalBody(String body) throws IOException {
        if (!body.endsWith("\n")) {
            throw new IOException("geosite: invalid converted rule set");
        }
        String[] lines = body.split("\n", -1);
        int rules = 0;
        for (int i = 0; i < lines.length - 1; i++) {
            String line = lines[i];
            if (line.isEmpty() || !isCanonicalRuleLine(line)) {
                throw new IOException("geosite: invalid converted rule set");
            }
            rules++;
        }
        if (rules == 0) {
            throw new IOException("geosite: empty converted rule set");
        }
    }

    private static boolean isCanonicalRuleLine(String line) {
        String[] prefixes = {
                "DOMAIN,",
                "DOMAIN-SUFFIX,",
                "DOMAIN-KEYWORD,",
                "DOMAIN-REGEX,"
        };
        boolean matched = false;
        for (String prefix : prefixes) {
            if (line.startsWith(prefix)) {
                matched = true;
                break;
            }
        }
        if (!matched) {
            return false;
        }
        int comma = line.indexOf(',');
        if (comma < 0 || comma == line.length() - 1) {
            return false;
        }
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        return true;
    }

    private static void validateCategory(String category) throws IOException {
        if (category == null
                || category.length() > MAX_CATEGORY_LENGTH
                || !CATEGORY_PATTERN.matcher(category).matches()) {
            throw new IOException("geosite: invalid source category");
        }
    }

    private static void validateSourceUrl(String raw) throws IOException {
        if (raw == null || raw.isEmpty() || raw.length() > MAX_URL_LENGTH) {
            throw new IOException("geosite: invalid source URL");
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '\\'
                    || Character.isWhitespace(c)
                    || Character.isSpaceChar(c)
                    || Character.isISOControl(c)) {
                throw new IOException("geosite: invalid source URL");
            }
        }
        try {
            URI uri = new URI(raw);
            if (uri.isOpaque()
                    || uri.getScheme() == null
                    || !"https".equalsIgnoreCase(uri.getScheme())
                    || uri.getRawAuthority() == null
                    || uri.getRawAuthority().isEmpty()
                    || uri.getRawAuthority().indexOf('@') >= 0
                    || uri.getRawUserInfo() != null
                    || uri.getUserInfo() != null
                    || uri.getHost() == null
                    || uri.getHost().isEmpty()
                    || uri.getPort() == 0
                    || uri.getPort() > 65535) {
                throw new IOException("geosite: invalid source URL");
            }
        } catch (URISyntaxException e) {
            throw new IOException("geosite: invalid source URL");
        }
    }

    private static int utf8Length(String value) {
        int total = 0;
        for (int i = 0; i < value.length(); ) {
            char c = value.charAt(i);
            if (c <= 0x7f) {
                total += 1;
                i++;
            } else if (c <= 0x7ff) {
                total += 2;
                i++;
            } else if (Character.isHighSurrogate(c)) {
                total += 4;
                i += 2;
            } else {
                total += 3;
                i++;
            }
        }
        return total;
    }

    private static String normalizeDomain(String raw) {
        String value = raw.toLowerCase(Locale.ROOT);
        if (value.endsWith(".")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.isEmpty() || value.length() > MAX_DOMAIN_LENGTH) {
            return null;
        }
        if (looksLikeIpv4(value) || value.indexOf(':') >= 0) {
            return null;
        }
        String[] labels = value.split("\\.", -1);
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63) {
                return null;
            }
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                if ((c >= 'a' && c <= 'z')
                        || (c >= '0' && c <= '9')
                        || c == '-'
                        || c == '_') {
                    continue;
                }
                return null;
            }
        }
        return value;
    }

    private static String normalizeKeyword(String raw) {
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty() || value.length() > MAX_KEYWORD_LENGTH) {
            return null;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == ',' || c == '#' || c == '@') {
                return null;
            }
        }
        return value;
    }

    private static void validateRegexp(String value, int lineNo) throws IOException {
        if (value.isEmpty()
                || strictUtf8Bytes(value, "geosite: invalid regexp").length > MAX_REGEX_LENGTH) {
            throw lineError(lineNo, "invalid regexp");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw lineError(lineNo, "invalid regexp");
            }
        }
    }

    private static boolean looksLikeIpv4(String value) {
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3
                    || (part.length() > 1 && part.charAt(0) == '0')) {
                return false;
            }
            int number = 0;
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
                number = number * 10 + (c - '0');
            }
            if (number > 255) {
                return false;
            }
        }
        return true;
    }

    private static IOException lineError(int lineNo, String message) {
        return new IOException("geosite source line " + lineNo + ": " + message);
    }

    private static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<String>();
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                int end = i;
                if (end > start && text.charAt(end - 1) == '\r') {
                    end--;
                }
                lines.add(text.substring(start, end));
                start = i + 1;
            }
        }
        if (start < text.length()) {
            int end = text.length();
            if (end > start && text.charAt(end - 1) == '\r') {
                end--;
            }
            lines.add(text.substring(start, end));
        } else if (text.endsWith("\n")) {
            lines.add("");
        }
        return lines;
    }

    private static byte[] strictUtf8Bytes(String value, String error) throws IOException {
        if (value == null) {
            throw new IOException(error);
        }
        try {
            CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            ByteBuffer buffer = encoder.encode(CharBuffer.wrap(value));
            byte[] out = new byte[buffer.remaining()];
            buffer.get(out);
            return out;
        } catch (CharacterCodingException e) {
            throw new IOException(error);
        }
    }

    private static String decodeUtf8(byte[] bytes, String error) throws IOException {
        try {
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new IOException(error);
        }
    }

    // ---------------------------------------------------------------------
    // Official Loyalsoldier/v2ray-rules-dat binary geosite.dat support.
    //
    // The source format is the v2fly routercommon GeoSiteList protobuf from
    // app/router/routercommon/common.proto. This decoder implements only that
    // bounded schema (no protobuf runtime and no Xray/v2ray runtime). Unknown
    // fields, unsupported domain types and unsupported attribute encodings are
    // rejected instead of being dropped.
    // ---------------------------------------------------------------------

    public static final String FORMAT_GEOSITE_DAT = "v2fly-geosite-dat-v1";
    public static final String OFFICIAL_GEOSITE_URL =
            "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geosite.dat";
    public static final String OFFICIAL_GEOSITE_SHA256SUM_URL =
            "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geosite.dat.sha256sum";
    /** Release verified against the official .sha256sum on 2026-12-20. */
    public static final String VERIFIED_RELEASE_TAG = "202612192203";
    public static final String VERIFIED_GEOSITE_SHA256 =
            "5432e15b638ea2a1166afe87ffe14deacec2ad221871a1a1aab2594da56bf28b";
    public static final int VERIFIED_GEOSITE_BYTES = 11860592;

    public static final int MAX_DAT_BYTES = 64 * 1024 * 1024;
    public static final int MAX_DAT_CATEGORIES = 4096;
    public static final int MAX_DAT_DOMAINS = 2000000;
    public static final int MAX_DAT_DOMAINS_PER_CATEGORY = 500000;
    public static final int MAX_GEOSITE_REFERENCE_LENGTH = 192;
    public static final int MAX_EXTRACTED_RULES = 300000;
    public static final int MAX_EXTRACTED_BYTES = 16 * 1024 * 1024;

    private static final String DAT_CACHE_HEADER = "GEOSITE-DAT-CACHE-V1";
    private static final int MAX_DAT_SUM_BYTES = 4096;
    private static final int DAT_CONNECT_TIMEOUT_MS = 10_000;
    private static final int DAT_READ_TIMEOUT_MS = 15_000;
    private static final int DAT_TOTAL_TIMEOUT_MS = 120_000;
    private static final int DAT_MAX_REDIRECTS = 5;
    private static final Pattern DAT_CATEGORY_PATTERN =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9!_-]{0,127}");
    private static final Pattern DAT_ATTR_PATTERN =
            Pattern.compile("[A-Za-z0-9!_-]{1,64}");

    /** Fixed official binary source. URLs must be the verified GitHub release paths. */
    public static final class DatSource {
        public final String geositeUrl;
        public final String checksumUrl;
        public final int maxBytes;

        public DatSource(String geositeUrl, String checksumUrl) {
            this(geositeUrl, checksumUrl, MAX_DAT_BYTES);
        }

        public DatSource(String geositeUrl, String checksumUrl, int maxBytes) {
            this.geositeUrl = geositeUrl;
            this.checksumUrl = checksumUrl;
            this.maxBytes = maxBytes;
        }
    }

    public static DatSource officialDatSource() {
        return new DatSource(OFFICIAL_GEOSITE_URL, OFFICIAL_GEOSITE_SHA256SUM_URL,
                MAX_DAT_BYTES);
    }

    public static DatSource datSourceForTag(String tag) throws IOException {
        validateVersion(tag);
        return new DatSource(
                "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/download/" + tag + "/geosite.dat",
                "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/download/" + tag
                        + "/geosite.dat.sha256sum",
                MAX_DAT_BYTES);
    }

    public static final class DatEntry {
        public final String format;
        public final String version;
        public final String rawSha256;
        public final String sourceDigest;
        public final int size;
        public final long savedAtMillis;

        public DatEntry(
                String format,
                String version,
                String rawSha256,
                String sourceDigest,
                int size,
                long savedAtMillis) {
            this.format = format;
            this.version = version;
            this.rawSha256 = rawSha256;
            this.sourceDigest = sourceDigest;
            this.size = size;
            this.savedAtMillis = savedAtMillis;
        }
    }

    public static final class DatState {
        private final DatEntry current;
        private final DatEntry previous;

        DatState(DatEntry current, DatEntry previous) {
            this.current = current;
            this.previous = previous;
        }

        public static DatState empty() {
            return new DatState(null, null);
        }

        public DatEntry current() {
            return current;
        }

        public DatEntry previous() {
            return previous;
        }
    }

    /** Persistent binary dat generation store; old generations are kept on failure. */
    public interface DatStore {
        String readState() throws IOException;

        void writeState(String content) throws IOException;

        byte[] readBlob(String sha256) throws IOException;

        void writeBlob(String sha256, byte[] data) throws IOException;
    }

    public interface DatValidator {
        void validate(GeoSiteDat dat) throws IOException;
    }

    /**
     * File-backed generation store. The state file is replaced atomically and only
     * references content-addressed immutable dat blobs.
     */
    public static final class DatFileStore implements DatStore {
        private final Path root;
        private final Path statePath;
        private final Path blobDir;

        public DatFileStore(Path root) {
            if (root == null) {
                throw new IllegalArgumentException("root");
            }
            this.root = root.toAbsolutePath();
            this.statePath = this.root.resolve("geosite-state.txt");
            this.blobDir = this.root.resolve("blobs");
        }

        @Override
        public String readState() throws IOException {
            try {
                if (!Files.exists(statePath)) {
                    return null;
                }
                long size = Files.size(statePath);
                if (size < 0 || size > 65536L) {
                    throw new IOException("geosite dat cache invalid");
                }
                return decodeUtf8(Files.readAllBytes(statePath), "geosite dat cache invalid");
            } catch (IOException e) {
                if ("geosite dat cache invalid".equals(e.getMessage())) {
                    throw e;
                }
                throw new IOException("geosite dat cache read failed");
            } catch (RuntimeException e) {
                throw new IOException("geosite dat cache read failed");
            }
        }

        @Override
        public void writeState(String content) throws IOException {
            if (content == null) {
                throw new IOException("geosite dat cache write failed");
            }
            writeAtomic(statePath, strictUtf8Bytes(content, "geosite dat cache write failed"));
        }

        @Override
        public byte[] readBlob(String sha256) throws IOException {
            validateDigest(sha256, "geosite dat cache invalid");
            Path file = blobDir.resolve(sha256.toLowerCase(Locale.ROOT) + ".dat");
            try {
                if (!Files.isRegularFile(file)) {
                    throw new IOException("geosite dat cache missing");
                }
                long size = Files.size(file);
                if (size < 1 || size > MAX_DAT_BYTES) {
                    throw new IOException("geosite dat cache invalid");
                }
                return Files.readAllBytes(file);
            } catch (IOException e) {
                if ("geosite dat cache missing".equals(e.getMessage())
                        || "geosite dat cache invalid".equals(e.getMessage())) {
                    throw e;
                }
                throw new IOException("geosite dat cache read failed");
            } catch (RuntimeException e) {
                throw new IOException("geosite dat cache read failed");
            }
        }

        @Override
        public void writeBlob(String sha256, byte[] data) throws IOException {
            validateDigest(sha256, "geosite dat cache invalid");
            validateDatBytes(data, "geosite dat cache invalid");
            if (!sha256Hex(data).equals(sha256.toLowerCase(Locale.ROOT))) {
                throw new IOException("geosite dat cache invalid");
            }
            writeAtomic(blobDir.resolve(sha256.toLowerCase(Locale.ROOT) + ".dat"), data);
        }

        private static void writeAtomic(Path target, byte[] bytes) throws IOException {
            Path parent = target.getParent();
            if (parent == null) {
                throw new IOException("geosite dat cache write failed");
            }
            Path temp = null;
            boolean moved = false;
            try {
                Files.createDirectories(parent);
                temp = Files.createTempFile(parent, ".geosite-dat-", ".tmp");
                Files.write(temp, bytes);
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                moved = true;
            } catch (IOException | RuntimeException e) {
                throw new IOException("geosite dat cache write failed");
            } finally {
                if (temp != null && !moved) {
                    try {
                        Files.deleteIfExists(temp);
                    } catch (IOException | RuntimeException ignored) {
                        // Best effort cleanup; the old generation stays intact.
                    }
                }
            }
        }
    }

    public static final class ExtractedCategory {
        public final String token;
        public final String originalCategory;
        public final List<String> attributes;
        public final String ruleSetKey;
        public final String body;
        public final int rules;

        ExtractedCategory(
                String token,
                String originalCategory,
                List<String> attributes,
                String ruleSetKey,
                String body,
                int rules) {
            this.token = token;
            this.originalCategory = originalCategory;
            this.attributes = attributes;
            this.ruleSetKey = ruleSetKey;
            this.body = body;
            this.rules = rules;
        }
    }

    private static final class ParsedDomain {
        final int type;
        final String value;
        final String normalized;
        final List<String> attrKeysLower;

        ParsedDomain(int type, String value, String normalized, List<String> attrKeysLower) {
            this.type = type;
            this.value = value;
            this.normalized = normalized;
            this.attrKeysLower = attrKeysLower;
        }
    }

    private static final class CategoryMeta {
        final String originalName;
        final String lowerName;
        final int offset;
        final int length;
        final int domainCount;
        final List<String> attrKeysLower;

        CategoryMeta(
                String originalName,
                String lowerName,
                int offset,
                int length,
                int domainCount,
                List<String> attrKeysLower) {
            this.originalName = originalName;
            this.lowerName = lowerName;
            this.offset = offset;
            this.length = length;
            this.domainCount = domainCount;
            this.attrKeysLower = attrKeysLower;
        }
    }

    /**
     * Bounded parsed v2fly GeoSiteList. Construction validates the complete
     * protobuf schema, all domain types and all attribute encodings; extraction
     * reparses only the requested category.
     */
    public static final class GeoSiteDat {
        private final byte[] raw;
        private final Map<String, CategoryMeta> categories;
        private final int domainCount;

        private GeoSiteDat(byte[] raw, Map<String, CategoryMeta> categories, int domainCount) {
            this.raw = raw;
            this.categories = categories;
            this.domainCount = domainCount;
        }

        public static GeoSiteDat parse(byte[] raw) throws IOException {
            validateDatBytes(raw, "geosite dat invalid");
            Map<String, CategoryMeta> categories = new LinkedHashMap<String, CategoryMeta>();
            int totalDomains = 0;
            Cursor root = new Cursor(raw, 0, raw.length);
            while (!root.eof()) {
                int tag = root.readTag();
                if ((tag >>> 3) != 1 || (tag & 7) != 2) {
                    throw new IOException("geosite dat invalid");
                }
                int[] bounds = root.readMessageBounds();
                String[] holderName = new String[1];
                int[] domainStartCount = new int[1];
                List<String> attrKeys = new ArrayList<String>();
                parseGeoSite(raw, bounds[0], bounds[1], holderName, attrKeys,
                        domainStartCount);
                if (categories.size() >= MAX_DAT_CATEGORIES) {
                    throw new IOException("geosite dat too many categories");
                }
                String name = holderName[0];
                String lower = name.toLowerCase(Locale.ROOT);
                if (categories.containsKey(lower)) {
                    throw new IOException("geosite dat duplicate category");
                }
                int count = domainStartCount[0];
                totalDomains += count;
                if (totalDomains > MAX_DAT_DOMAINS) {
                    throw new IOException("geosite dat too many domains");
                }
                categories.put(lower, new CategoryMeta(
                        name, lower, bounds[0], bounds[1] - bounds[0], count, attrKeys));
            }
            if (categories.isEmpty()) {
                throw new IOException("geosite dat has no categories");
            }
            return new GeoSiteDat(raw, categories, totalDomains);
        }

        public int categoryCount() {
            return categories.size();
        }

        public int domainCount() {
            return domainCount;
        }

        public ExtractedCategory extract(String reference) throws IOException {
            String token = canonicalReference(reference);
            String[] parts = token.split("@", -1);
            String categoryLower = parts[0];
            List<String> attrs = new ArrayList<String>();
            for (int i = 1; i < parts.length; i++) {
                attrs.add(parts[i]);
            }
            CategoryMeta meta = categories.get(categoryLower);
            if (meta == null) {
                throw new IOException("geosite unknown category");
            }
            for (String attr : attrs) {
                if (!meta.attrKeysLower.contains(attr)) {
                    throw new IOException("geosite unsupported attribute");
                }
            }
            StringBuilder out = new StringBuilder();
            int rules = 0;
            int outBytes = 0;
            Cursor category = new Cursor(raw, meta.offset, meta.offset + meta.length);
            while (!category.eof()) {
                int tag = category.readTag();
                int field = tag >>> 3;
                int wire = tag & 7;
                if (field == 2 && wire == 2) {
                    int[] bounds = category.readMessageBounds();
                    ParsedDomain domain = parseDomain(raw, bounds[0], bounds[1]);
                    if (!attrs.isEmpty()) {
                        boolean matched = true;
                        for (String attr : attrs) {
                            if (!domain.attrKeysLower.contains(attr)) {
                                matched = false;
                                break;
                            }
                        }
                        if (!matched) {
                            continue;
                        }
                    }
                    if (rules >= MAX_EXTRACTED_RULES) {
                        throw new IOException("geosite extracted category too large");
                    }
                    String prefix;
                    switch (domain.type) {
                        case 0:
                            prefix = "DOMAIN-KEYWORD,";
                            break;
                        case 1:
                            prefix = "DOMAIN-REGEX,";
                            break;
                        case 2:
                            prefix = "DOMAIN-SUFFIX,";
                            break;
                        case 3:
                            prefix = "DOMAIN,";
                            break;
                        default:
                            throw new IOException("geosite unsupported domain type");
                    }
                    String rendered = prefix + domain.normalized;
                    out.append(rendered).append('\n');
                    outBytes += utf8Length(rendered) + 1;
                    if (outBytes > MAX_EXTRACTED_BYTES) {
                        throw new IOException("geosite extracted category too large");
                    }
                    rules++;
                } else if ((field == 1 && wire == 2)
                        || (field == 3 && wire == 2)
                        || (field == 4 && wire == 2)) {
                    category.readLengthDelimited();
                } else {
                    throw new IOException("geosite dat invalid");
                }
            }
            if (rules == 0) {
                throw new IOException("geosite no domains match attribute");
            }
            String ruleSetKey = "geosite:" + token;
            return new ExtractedCategory(token, meta.originalName,
                    Collections.unmodifiableList(attrs), ruleSetKey, out.toString(), rules);
        }
    }

    private static final class Cursor {
        private final byte[] data;
        private final int end;
        private int pos;

        Cursor(byte[] data, int start, int end) {
            this.data = data;
            this.pos = start;
            this.end = end;
        }

        boolean eof() {
            return pos >= end;
        }

        int readTag() throws IOException {
            long value = readVarint();
            if (value < 0 || value > 0xffffffffL) {
                throw new IOException("geosite dat invalid");
            }
            int tag = (int) value;
            if ((tag >>> 3) == 0) {
                throw new IOException("geosite dat invalid");
            }
            int wire = tag & 7;
            if (wire != 0 && wire != 1 && wire != 2 && wire != 5) {
                throw new IOException("geosite dat invalid");
            }
            return tag;
        }

        long readVarint() throws IOException {
            long result = 0;
            int shift = 0;
            for (int i = 0; i < 10; i++) {
                if (pos >= end) {
                    throw new IOException("geosite dat invalid");
                }
                int b = data[pos++] & 0xff;
                if (shift == 63 && (b & 0xfe) != 0) {
                    throw new IOException("geosite dat invalid");
                }
                result |= (long) (b & 0x7f) << shift;
                if ((b & 0x80) == 0) {
                    return result;
                }
                shift += 7;
            }
            throw new IOException("geosite dat invalid");
        }

        int[] readMessageBounds() throws IOException {
            long length = readVarint();
            if (length < 0 || length > end - pos) {
                throw new IOException("geosite dat invalid");
            }
            int start = pos;
            pos += (int) length;
            return new int[]{start, pos};
        }

        byte[] readLengthDelimited() throws IOException {
            int[] bounds = readMessageBounds();
            byte[] out = new byte[bounds[1] - bounds[0]];
            System.arraycopy(data, bounds[0], out, 0, out.length);
            return out;
        }

        String readString() throws IOException {
            return decodeUtf8(readLengthDelimited(), "geosite dat invalid");
        }
    }

    private static void parseGeoSite(
            byte[] raw,
            int start,
            int end,
            String[] nameHolder,
            List<String> attrKeys,
            int[] domainCount) throws IOException {
        Cursor cursor = new Cursor(raw, start, end);
        java.util.HashSet<String> seenAttrs = new java.util.HashSet<String>();
        while (!cursor.eof()) {
            int tag = cursor.readTag();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 1 && wire == 2) {
                if (nameHolder[0] != null) {
                    throw new IOException("geosite dat invalid");
                }
                String name = cursor.readString();
                if (!DAT_CATEGORY_PATTERN.matcher(name).matches()) {
                    throw new IOException("geosite dat invalid category");
                }
                nameHolder[0] = name;
            } else if (field == 2 && wire == 2) {
                int[] bounds = cursor.readMessageBounds();
                ParsedDomain domain = parseDomain(raw, bounds[0], bounds[1]);
                domainCount[0]++;
                if (domainCount[0] > MAX_DAT_DOMAINS_PER_CATEGORY) {
                    throw new IOException("geosite dat category too large");
                }
                for (String attr : domain.attrKeysLower) {
                    if (seenAttrs.add(attr)) {
                        attrKeys.add(attr);
                    }
                }
            } else if (field == 3 && wire == 2) {
                cursor.readLengthDelimited();
            } else if (field == 4 && wire == 2) {
                String code = cursor.readString();
                if (code.length() > 256) {
                    throw new IOException("geosite dat invalid");
                }
            } else {
                throw new IOException("geosite dat invalid");
            }
        }
        if (nameHolder[0] == null) {
            throw new IOException("geosite dat invalid category");
        }
    }

    private static ParsedDomain parseDomain(byte[] raw, int start, int end) throws IOException {
        Cursor cursor = new Cursor(raw, start, end);
        boolean hasType = false;
        int type = 0;
        boolean hasValue = false;
        String value = null;
        List<String> attrKeys = new ArrayList<String>();
        java.util.HashSet<String> seenAttr = new java.util.HashSet<String>();
        while (!cursor.eof()) {
            int tag = cursor.readTag();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 1 && wire == 0) {
                if (hasType) {
                    throw new IOException("geosite dat invalid");
                }
                long rawType = cursor.readVarint();
                if (rawType < 0 || rawType > 3) {
                    throw new IOException("geosite unsupported domain type");
                }
                type = (int) rawType;
                hasType = true;
            } else if (field == 2 && wire == 2) {
                if (hasValue) {
                    throw new IOException("geosite dat invalid");
                }
                value = cursor.readString();
                hasValue = true;
            } else if (field == 3 && wire == 2) {
                int[] bounds = cursor.readMessageBounds();
                String attrKey = parseAttribute(raw, bounds[0], bounds[1]);
                if (!seenAttr.add(attrKey)) {
                    throw new IOException("geosite dat duplicate attribute");
                }
                attrKeys.add(attrKey);
            } else {
                throw new IOException("geosite dat invalid");
            }
        }
        if (!hasType || !hasValue || value.isEmpty()) {
            throw new IOException("geosite dat invalid domain");
        }
        String normalized;
        if (type == 0) {
            normalized = normalizeKeyword(value);
            if (normalized == null) {
                throw new IOException("geosite dat invalid keyword");
            }
        } else if (type == 1) {
            validateRegexpDat(value);
            normalized = value;
        } else {
            normalized = normalizeDomain(value);
            if (normalized == null) {
                throw new IOException("geosite dat invalid domain");
            }
        }
        return new ParsedDomain(type, value, normalized,
                Collections.unmodifiableList(attrKeys));
    }

    private static String parseAttribute(byte[] raw, int start, int end) throws IOException {
        Cursor cursor = new Cursor(raw, start, end);
        String key = null;
        int typedCount = 0;
        while (!cursor.eof()) {
            int tag = cursor.readTag();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 1 && wire == 2) {
                if (key != null) {
                    throw new IOException("geosite dat invalid attribute");
                }
                key = cursor.readString();
                if (!DAT_ATTR_PATTERN.matcher(key).matches()) {
                    throw new IOException("geosite dat invalid attribute");
                }
            } else if ((field == 2 || field == 3) && wire == 0) {
                cursor.readVarint();
                typedCount++;
            } else {
                throw new IOException("geosite unsupported attribute");
            }
        }
        if (key == null || typedCount != 1) {
            throw new IOException("geosite unsupported attribute");
        }
        return key.toLowerCase(Locale.ROOT);
    }

    private static void validateRegexpDat(String value) throws IOException {
        if (value.isEmpty() || value.length() > MAX_REGEX_LENGTH
                || strictUtf8Bytes(value, "geosite dat invalid regexp").length > MAX_REGEX_LENGTH
                || !value.equals(value.trim())) {
            throw new IOException("geosite dat invalid regexp");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw new IOException("geosite dat invalid regexp");
            }
        }
    }

    private static String canonicalReference(String reference) throws IOException {
        if (reference == null || reference.isEmpty()
                || reference.length() > MAX_GEOSITE_REFERENCE_LENGTH) {
            throw new IOException("geosite invalid reference");
        }
        for (int i = 0; i < reference.length(); i++) {
            char c = reference.charAt(i);
            if (c <= 0x20 || c == 0x7f || Character.isISOControl(c)) {
                throw new IOException("geosite invalid reference");
            }
        }
        String[] parts = reference.split("@", -1);
        if (parts.length == 0 || parts[0].isEmpty()
                || !DAT_CATEGORY_PATTERN.matcher(parts[0]).matches()) {
            throw new IOException("geosite invalid reference");
        }
        StringBuilder token = new StringBuilder(parts[0].toLowerCase(Locale.ROOT));
        for (int i = 1; i < parts.length; i++) {
            String attr = parts[i];
            if (attr.isEmpty() || !DAT_ATTR_PATTERN.matcher(attr).matches()) {
                throw new IOException("geosite invalid attribute");
            }
            token.append('@').append(attr.toLowerCase(Locale.ROOT));
        }
        return token.toString();
    }

    private static void validateDatSource(DatSource source) throws IOException {
        if (source == null) {
            throw new IOException("geosite dat invalid source");
        }
        if (source.maxBytes < 1 || source.maxBytes > MAX_DAT_BYTES) {
            throw new IOException("geosite dat invalid source size limit");
        }
        String tag1 = validateOfficialReleaseUrl(source.geositeUrl, "geosite.dat");
        String tag2 = validateOfficialReleaseUrl(source.checksumUrl, "geosite.dat.sha256sum");
        if (!tag1.equals(tag2)) {
            throw new IOException("geosite dat invalid source");
        }
    }

    private static String validateOfficialReleaseUrl(String raw, String filename)
            throws IOException {
        validateSourceUrl(raw);
        URI uri;
        try {
            uri = new URI(raw);
        } catch (URISyntaxException e) {
            throw new IOException("geosite dat invalid source URL");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getHost() == null
                || !"github.com".equalsIgnoreCase(uri.getHost())
                || uri.getPort() != -1 && uri.getPort() != 443) {
            throw new IOException("geosite dat invalid source URL");
        }
        String path = uri.getRawPath();
        String prefix = "/Loyalsoldier/v2ray-rules-dat/releases/";
        if (path == null || !path.startsWith(prefix)) {
            throw new IOException("geosite dat invalid source URL");
        }
        String rest = path.substring(prefix.length());
        String latest = "latest/download/" + filename;
        if (latest.equals(rest)) {
            return "latest";
        }
        String marker = "download/";
        if (!rest.startsWith(marker) || !rest.endsWith("/" + filename)) {
            throw new IOException("geosite dat invalid source URL");
        }
        String tag = rest.substring(marker.length(), rest.length() - filename.length() - 1);
        validateVersion(tag);
        return tag;
    }

    private static void validateVersion(String tag) throws IOException {
        if (tag == null || !VERSION_PATTERN.matcher(tag).matches()) {
            throw new IOException("geosite dat invalid version");
        }
    }

    private static void validateDigest(String digest, String message) throws IOException {
        if (digest == null || !SHA256_PATTERN.matcher(digest).matches()) {
            throw new IOException(message);
        }
    }

    private static void validateDatBytes(byte[] data, String message) throws IOException {
        if (data == null || data.length == 0 || data.length > MAX_DAT_BYTES) {
            throw new IOException(message);
        }
    }

    public static String encodeDatState(DatState state) throws IOException {
        if (state == null) {
            throw new IOException("geosite dat cache invalid");
        }
        StringBuilder out = new StringBuilder();
        out.append(DAT_CACHE_HEADER).append('\n');
        appendDatEntry(out, 'C', state.current());
        appendDatEntry(out, 'P', state.previous());
        return out.toString();
    }

    private static void appendDatEntry(StringBuilder out, char marker, DatEntry entry)
            throws IOException {
        if (entry == null) {
            return;
        }
        validateDatEntry(entry);
        out.append(marker).append('\t')
                .append(entry.format).append('\t')
                .append(entry.version).append('\t')
                .append(entry.rawSha256).append('\t')
                .append(entry.size).append('\t')
                .append(entry.savedAtMillis).append('\t')
                .append(entry.sourceDigest).append('\n');
    }

    public static DatState decodeDatState(String raw) throws IOException {
        if (raw == null || raw.isEmpty()) {
            throw new IOException("geosite dat cache corrupt");
        }
        String[] lines = raw.split("\n", -1);
        if (lines.length == 0 || !DAT_CACHE_HEADER.equals(lines[0])) {
            throw new IOException("geosite dat cache corrupt");
        }
        DatEntry current = null;
        DatEntry previous = null;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty() && i == lines.length - 1) {
                break;
            }
            if (line.isEmpty()) {
                throw new IOException("geosite dat cache corrupt");
            }
            String[] f = line.split("\t", -1);
            if (f.length != 7 || f[0].length() != 1
                    || (f[0].charAt(0) != 'C' && f[0].charAt(0) != 'P')) {
                throw new IOException("geosite dat cache corrupt");
            }
            int size;
            long savedAt;
            try {
                size = Integer.parseInt(f[4]);
                savedAt = Long.parseLong(f[5]);
            } catch (NumberFormatException e) {
                throw new IOException("geosite dat cache corrupt");
            }
            DatEntry entry = new DatEntry(f[1], f[2], f[3], f[6], size, savedAt);
            validateDatEntry(entry);
            if (f[0].charAt(0) == 'C') {
                if (current != null) {
                    throw new IOException("geosite dat cache corrupt");
                }
                current = entry;
            } else {
                if (previous != null) {
                    throw new IOException("geosite dat cache corrupt");
                }
                previous = entry;
            }
        }
        if (previous != null && current == null) {
            throw new IOException("geosite dat cache corrupt");
        }
        return new DatState(current, previous);
    }

    private static void validateDatEntry(DatEntry entry) throws IOException {
        if (entry == null
                || !FORMAT_GEOSITE_DAT.equals(entry.format)
                || entry.version == null
                || !VERSION_PATTERN.matcher(entry.version).matches()
                || entry.rawSha256 == null
                || !SHA256_PATTERN.matcher(entry.rawSha256).matches()
                || entry.sourceDigest == null
                || !SHA256_PATTERN.matcher(entry.sourceDigest).matches()
                || entry.size < 1
                || entry.size > MAX_DAT_BYTES
                || entry.savedAtMillis < 0L) {
            throw new IOException("geosite dat cache corrupt");
        }
    }

    public static DatState loadDatState(DatStore store) throws IOException {
        if (store == null) {
            throw new IOException("geosite dat cache read failed");
        }
        String raw;
        try {
            raw = store.readState();
        } catch (IOException | RuntimeException e) {
            throw new IOException("geosite dat cache read failed");
        }
        if (raw == null) {
            return DatState.empty();
        }
        try {
            return decodeDatState(raw);
        } catch (IOException | RuntimeException e) {
            throw new IOException("geosite dat cache corrupt");
        }
    }

    public static GeoSiteDat loadDatEntry(DatState state, DatStore store, DatEntry entry)
            throws IOException {
        if (state == null || store == null || entry == null) {
            throw new IOException("geosite dat cache invalid");
        }
        validateDatEntry(entry);
        byte[] raw;
        try {
            raw = store.readBlob(entry.rawSha256);
        } catch (IOException | RuntimeException e) {
            throw new IOException("geosite dat cache corrupt");
        }
        if (raw == null || raw.length != entry.size
                || !sha256Hex(raw).equals(entry.rawSha256.toLowerCase(Locale.ROOT))) {
            throw new IOException("geosite dat cache corrupt");
        }
        return GeoSiteDat.parse(raw);
    }

    public static GeoSiteDat loadCurrentDat(DatState state, DatStore store) throws IOException {
        if (state == null || state.current() == null) {
            throw new IOException("geosite dat cache missing");
        }
        return loadDatEntry(state, store, state.current());
    }

    public static DatState refreshDat(
            DatSource source,
            DatState state,
            DatStore store,
            DatValidator validator,
            long nowMillis) throws IOException {
        if (state == null || store == null || validator == null || nowMillis < 0L) {
            throw new IOException("geosite dat invalid refresh request");
        }
        validateDatSource(source);
        if (state.current() != null) {
            validateDatEntry(state.current());
        }
        if (state.previous() != null) {
            validateDatEntry(state.previous());
        }
        long nowNanos = System.nanoTime();
        long deadlineSum = nowNanos + (long) DAT_TOTAL_TIMEOUT_MS * 1_000_000L;
        byte[] sumBytes = downloadDatUrl(source.checksumUrl, MAX_DAT_SUM_BYTES,
                deadlineSum, false)[0];
        String expected = parseChecksum(sumBytes);
        long deadlineDat = System.nanoTime() + (long) DAT_TOTAL_TIMEOUT_MS * 1_000_000L;
        DownloadResult result = downloadDatUrlResult(source.geositeUrl, source.maxBytes,
                deadlineDat, true);
        if (result.bytes.length > source.maxBytes) {
            throw new IOException("geosite dat source too large");
        }
        String actual = sha256Hex(result.bytes);
        if (!actual.equals(expected)) {
            throw new IOException("geosite dat digest mismatch");
        }
        GeoSiteDat parsed = GeoSiteDat.parse(result.bytes);
        try {
            validator.validate(parsed);
        } catch (IOException | RuntimeException e) {
            throw new IOException("geosite dat validation failed");
        }
        String version = result.tag;
        if (version == null || version.isEmpty()) {
            version = "sha256-" + actual.substring(0, 12);
        }
        validateVersion(version);
        DatEntry nextEntry = new DatEntry(
                FORMAT_GEOSITE_DAT,
                version,
                actual,
                sha256Hex(source.geositeUrl),
                result.bytes.length,
                nowMillis);
        DatState next;
        if (state.current() != null
                && state.current().rawSha256.equals(nextEntry.rawSha256)
                && state.current().sourceDigest.equals(nextEntry.sourceDigest)
                && state.current().version.equals(nextEntry.version)) {
            next = new DatState(state.current(), state.previous());
        } else {
            DatEntry nextPrevious = state.current() == null
                    ? state.previous()
                    : state.current();
            next = new DatState(nextEntry, nextPrevious);
        }
        try {
            store.writeBlob(actual, result.bytes);
            if (next != state) {
                store.writeState(encodeDatState(next));
            }
        } catch (IOException | RuntimeException e) {
            throw new IOException("geosite dat cache write failed");
        }
        return next;
    }

    public static DatState rollbackDat(DatState state, DatStore store) throws IOException {
        if (state == null || store == null || state.previous() == null) {
            throw new IOException("geosite dat rollback unavailable");
        }
        validateDatEntry(state.previous());
        loadDatEntry(state, store, state.previous());
        DatState next = new DatState(state.previous(), state.current());
        try {
            store.writeState(encodeDatState(next));
        } catch (IOException | RuntimeException e) {
            throw new IOException("geosite dat cache write failed");
        }
        return next;
    }

    private static String parseChecksum(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_DAT_SUM_BYTES) {
            throw new IOException("geosite dat checksum invalid");
        }
        String text = decodeUtf8(bytes, "geosite dat checksum invalid");
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        String[] lines = text.split("\n", -1);
        String found = null;
        for (String rawLine : lines) {
            String line = rawLine.endsWith("\r")
                    ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
            if (line.isEmpty()) {
                continue;
            }
            if (found != null) {
                throw new IOException("geosite dat checksum invalid");
            }
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^([0-9a-fA-F]{64})[ \\t]+\\*?geosite\\.dat$")
                    .matcher(line);
            if (!m.matches()) {
                throw new IOException("geosite dat checksum invalid");
            }
            found = m.group(1).toLowerCase(Locale.ROOT);
        }
        if (found == null) {
            throw new IOException("geosite dat checksum invalid");
        }
        return found;
    }

    private static final class DownloadResult {
        final byte[] bytes;
        final String tag;

        DownloadResult(byte[] bytes, String tag) {
            this.bytes = bytes;
            this.tag = tag;
        }
    }

    private static byte[][] downloadDatUrl(
            String url, int maxBytes, long deadlineNanos, boolean trackTag)
            throws IOException {
        return new byte[][]{downloadDatUrlResult(url, maxBytes, deadlineNanos, trackTag).bytes};
    }

    private static DownloadResult downloadDatUrlResult(
            String url, int maxBytes, long deadlineNanos, boolean trackTag)
            throws IOException {
        if (maxBytes <= 0 || maxBytes > MAX_DAT_BYTES) {
            throw new IOException("geosite dat invalid source size limit");
        }
        DatConnectionFactory factory = datTestFactory;
        if (factory == null) {
            factory = DEFAULT_DAT_FACTORY;
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new IOException("geosite dat invalid source URL");
        }
        String tag = null;
        for (int hop = 0; hop <= DAT_MAX_REDIRECTS; hop++) {
            validateDownloadUri(uri);
            if (trackTag) {
                String hopTag = tagFromReleaseUrl(uri);
                if (hopTag != null) {
                    tag = hopTag;
                }
            }
            DatConnection conn;
            try {
                conn = factory.open(uri, boundedTimeout(deadlineNanos, DAT_CONNECT_TIMEOUT_MS),
                        boundedTimeout(deadlineNanos, DAT_READ_TIMEOUT_MS));
            } catch (IOException | RuntimeException e) {
                throw new IOException("geosite dat source connection failed");
            }
            if (conn == null) {
                throw new IOException("geosite dat source connection failed");
            }
            try {
                int code;
                try {
                    code = conn.getResponseCode();
                } catch (IOException | RuntimeException e) {
                    throw new IOException("geosite dat source response failed");
                }
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location;
                    try {
                        location = conn.getHeaderField("Location");
                    } catch (IOException | RuntimeException e) {
                        throw new IOException("geosite dat source response failed");
                    }
                    if (location == null || location.isEmpty() || hop == DAT_MAX_REDIRECTS) {
                        throw new IOException("geosite dat redirect rejected");
                    }
                    try {
                        uri = uri.resolve(location);
                    } catch (IllegalArgumentException e) {
                        throw new IOException("geosite dat redirect rejected");
                    }
                    continue;
                }
                if (code != 200) {
                    throw new IOException("geosite dat source response failed");
                }
                String contentType;
                try {
                    contentType = conn.getContentType();
                } catch (IOException | RuntimeException e) {
                    throw new IOException("geosite dat source response failed");
                }
                if (contentType != null && contentType.toLowerCase(Locale.ROOT)
                        .contains("text/html")) {
                    throw new IOException("geosite dat HTML response rejected");
                }
                InputStream in;
                try {
                    in = conn.getInputStream();
                } catch (IOException | RuntimeException e) {
                    throw new IOException("geosite dat source response failed");
                }
                if (in == null) {
                    throw new IOException("geosite dat source response failed");
                }
                byte[] bytes;
                try {
                    bytes = readBounded(in, maxBytes, deadlineNanos);
                } finally {
                    try {
                        in.close();
                    } catch (IOException | RuntimeException ignored) {
                        // Best effort cleanup.
                    }
                }
                return new DownloadResult(bytes, tag);
            } finally {
                try {
                    conn.disconnect();
                } catch (RuntimeException ignored) {
                    // Best effort cleanup.
                }
            }
        }
        throw new IOException("geosite dat redirect rejected");
    }

    private static void validateDownloadUri(URI uri) throws IOException {
        if (uri == null || uri.getScheme() == null
                || !"https".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null
                || uri.getRawUserInfo() != null
                || uri.getPort() != -1 && uri.getPort() != 443) {
            throw new IOException("geosite dat redirect rejected");
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if ("github.com".equals(host)) {
            String path = uri.getRawPath();
            if (path == null || !path.startsWith(
                    "/Loyalsoldier/v2ray-rules-dat/releases/")) {
                throw new IOException("geosite dat redirect rejected");
            }
            return;
        }
        if ("release-assets.githubusercontent.com".equals(host)) {
            String path = uri.getRawPath();
            if (path == null || !path.startsWith("/github-production-release-asset/")) {
                throw new IOException("geosite dat redirect rejected");
            }
            return;
        }
        throw new IOException("geosite dat redirect rejected");
    }

    private static String tagFromReleaseUrl(URI uri) {
        if (uri == null || uri.getRawPath() == null) {
            return null;
        }
        String path = uri.getRawPath();
        String marker = "/Loyalsoldier/v2ray-rules-dat/releases/download/";
        if (!path.startsWith(marker)) {
            return null;
        }
        String rest = path.substring(marker.length());
        int slash = rest.indexOf('/');
        if (slash <= 0) {
            return null;
        }
        String tag = rest.substring(0, slash);
        try {
            validateVersion(tag);
            return tag;
        } catch (IOException e) {
            return null;
        }
    }

    private static byte[] readBounded(InputStream in, int maxBytes, long deadlineNanos)
            throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(
                Math.min(maxBytes, 8192));
        byte[] buffer = new byte[8192];
        int total = 0;
        while (true) {
            checkDeadline(deadlineNanos);
            int request = Math.min(buffer.length, maxBytes - total + 1);
            if (request <= 0) {
                throw new IOException("geosite dat source too large");
            }
            int read;
            try {
                read = in.read(buffer, 0, request);
            } catch (IOException | RuntimeException e) {
                throw new IOException("geosite dat source read failed");
            }
            if (read < 0) {
                break;
            }
            if (read == 0) {
                throw new IOException("geosite dat source read failed");
            }
            total += read;
            if (total > maxBytes) {
                throw new IOException("geosite dat source too large");
            }
            out.write(buffer, 0, read);
        }
        byte[] bytes = out.toByteArray();
        if (bytes.length == 0) {
            throw new IOException("geosite dat source empty");
        }
        return bytes;
    }

    private static int boundedTimeout(long deadlineNanos, int preferredMs) throws IOException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw new IOException("geosite dat source timed out");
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
            throw new IOException("geosite dat source timed out");
        }
    }

    interface DatConnection {
        int getResponseCode() throws IOException;

        String getHeaderField(String name) throws IOException;

        String getContentType() throws IOException;

        InputStream getInputStream() throws IOException;

        void disconnect();
    }

    interface DatConnectionFactory {
        DatConnection open(URI uri, int connectTimeoutMs, int readTimeoutMs)
                throws IOException;
    }

    private static volatile DatConnectionFactory datTestFactory;

    static void setDatConnectionFactoryForTest(DatConnectionFactory factory) {
        datTestFactory = factory;
    }

    static void clearDatConnectionFactoryForTest() {
        datTestFactory = null;
    }

    private static final DatConnectionFactory DEFAULT_DAT_FACTORY =
            new DatConnectionFactory() {
                @Override
                public DatConnection open(URI uri, int connectTimeoutMs, int readTimeoutMs)
                        throws IOException {
                    if (uri == null || uri.getScheme() == null
                            || !"https".equalsIgnoreCase(uri.getScheme())) {
                        throw new IOException("geosite dat source connection failed");
                    }
                    java.net.URL url;
                    try {
                        url = uri.toURL();
                    } catch (IOException | RuntimeException e) {
                        throw new IOException("geosite dat source connection failed");
                    }
                    java.net.URLConnection raw;
                    try {
                        raw = url.openConnection();
                    } catch (IOException | RuntimeException e) {
                        throw new IOException("geosite dat source connection failed");
                    }
                    if (!(raw instanceof javax.net.ssl.HttpsURLConnection)) {
                        if (raw instanceof java.net.HttpURLConnection) {
                            try {
                                ((java.net.HttpURLConnection) raw).disconnect();
                            } catch (RuntimeException ignored) {
                                // Best effort cleanup.
                            }
                        }
                        throw new IOException("geosite dat source connection failed");
                    }
                    final javax.net.ssl.HttpsURLConnection conn =
                            (javax.net.ssl.HttpsURLConnection) raw;
                    try {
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
                            // Best effort cleanup.
                        }
                        throw new IOException("geosite dat source connection failed");
                    }
                    return new DatConnection() {
                        @Override
                        public int getResponseCode() throws IOException {
                            try {
                                return conn.getResponseCode();
                            } catch (IOException | RuntimeException e) {
                                throw new IOException("geosite dat source response failed");
                            }
                        }

                        @Override
                        public String getHeaderField(String name) throws IOException {
                            try {
                                return conn.getHeaderField(name);
                            } catch (RuntimeException e) {
                                throw new IOException("geosite dat source response failed");
                            }
                        }

                        @Override
                        public String getContentType() throws IOException {
                            try {
                                return conn.getContentType();
                            } catch (RuntimeException e) {
                                throw new IOException("geosite dat source response failed");
                            }
                        }

                        @Override
                        public InputStream getInputStream() throws IOException {
                            try {
                                InputStream in = conn.getInputStream();
                                if (in == null) {
                                    throw new IOException("geosite dat source response failed");
                                }
                                return in;
                            } catch (IOException | RuntimeException e) {
                                throw new IOException("geosite dat source response failed");
                            }
                        }

                        @Override
                        public void disconnect() {
                            try {
                                conn.disconnect();
                            } catch (RuntimeException ignored) {
                                // Best effort cleanup.
                            }
                        }
                    };
                }
            };

    // Immutable materialized rule-set text file helpers for large categories.
    public static String materializeRuleSet(Path dir, String body) throws IOException {
        if (dir == null || body == null || body.isEmpty()) {
            throw new IOException("geosite materialized rule set invalid");
        }
        byte[] bytes = strictUtf8Bytes(body, "geosite materialized rule set invalid");
        if (bytes.length > MAX_EXTRACTED_BYTES) {
            throw new IOException("geosite materialized rule set too large");
        }
        String digest = sha256Hex(bytes);
        Path target = dir.toAbsolutePath().resolve(digest + ".rules");
        Path parent = target.getParent();
        if (parent == null) {
            throw new IOException("geosite materialized rule set write failed");
        }
        try {
            Files.createDirectories(parent);
        } catch (IOException | RuntimeException e) {
            throw new IOException("geosite materialized rule set write failed");
        }
        if (Files.exists(target)) {
            verifyMaterializedRuleSet(dir, digest);
            return target.toString();
        }
        Path temp = null;
        boolean moved = false;
        try {
            temp = Files.createTempFile(parent, ".geosite-rules-", ".tmp");
            Files.write(temp, bytes);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            return target.toString();
        } catch (IOException | RuntimeException e) {
            throw new IOException("geosite materialized rule set write failed");
        } finally {
            if (temp != null && !moved) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException | RuntimeException ignored) {
                    // Best effort cleanup.
                }
            }
        }
    }

    public static Path verifyMaterializedRuleSet(Path dir, String bodySha256) throws IOException {
        validateDigest(bodySha256, "geosite materialized rule set invalid");
        if (dir == null) {
            throw new IOException("geosite materialized rule set invalid");
        }
        Path target = dir.toAbsolutePath().resolve(
                bodySha256.toLowerCase(Locale.ROOT) + ".rules");
        try {
            if (!Files.isRegularFile(target)) {
                throw new IOException("geosite materialized rule set missing");
            }
            long size = Files.size(target);
            if (size < 1 || size > MAX_EXTRACTED_BYTES) {
                throw new IOException("geosite materialized rule set corrupt");
            }
            byte[] bytes = Files.readAllBytes(target);
            if (!sha256Hex(bytes).equals(bodySha256.toLowerCase(Locale.ROOT))) {
                throw new IOException("geosite materialized rule set corrupt");
            }
            decodeUtf8(bytes, "geosite materialized rule set corrupt");
            return target;
        } catch (IOException e) {
            if (e.getMessage() != null
                    && e.getMessage().startsWith("geosite materialized rule set ")) {
                throw e;
            }
            throw new IOException("geosite materialized rule set read failed");
        } catch (RuntimeException e) {
            throw new IOException("geosite materialized rule set read failed");
        }
    }
}
