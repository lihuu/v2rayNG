package com.v2ray.ang.directcore;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class CheckPreflight {
    private static final String UUID = "00000000-0000-4000-8000-000000000001";
    private static final String PUBKEY = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA";

    private CheckPreflight() {}

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static String outbound(String server) {
        return "{\"name\":\"primary\",\"server\":\"" + server
                + "\",\"port\":443,\"uuid\":\"" + UUID
                + "\",\"serverName\":\"www.example.org\",\"publicKey\":\"" + PUBKEY
                + "\",\"shortId\":\"0123456789abcdef\",\"fingerprint\":\"chrome\","
                + "\"flow\":\"xtls-rprx-vision\"}";
    }

    private static String config(String server, String ruleText, String extra) {
        String text = ruleText.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
        return "{\"version\":2,\"mtu\":1500,"
                + "\"dns\":{\"upstream\":\"192.0.2.53:53\",\"ttl\":60},"
                + "\"outbounds\":[" + outbound(server) + "],"
                + "\"ruleText\":\"" + text + "\""
                + (extra == null || extra.isEmpty() ? "" : "," + extra) + "}";
    }

    public static void main(String[] args) throws Exception {
        String groups = "\"groups\":{\"\\ud83d\\ude80\\u4ee3\\u7406\":\"primary\"}";
        String ruleText = "# 中文注释 🚀\r\nDOMAIN,unicode.example,🚀代理\r\nFINAL,primary\r\n";
        String json = config("192.0.2.5", ruleText, groups);

        String pre = DirectCore.preflight(json);
        check(pre.contains("\"ok\":true"), "preflight ok missing: " + pre);
        check(pre.contains("\"status\":\"ready\""), "preflight status: " + pre);
        check(pre.contains("\"configReady\":true"), "configReady missing: " + pre);

        String explain = DirectCore.explain(json, "unicode.example", 443, "tcp");
        check(explain.contains("\"ok\":true"), "explain ok missing: " + explain);
        check(explain.contains("\"expectedAction\":\"proxy\""), "explain action: " + explain);
        check(explain.contains("\"policyAlias\":\"🚀代理\""), "emoji alias not preserved: " + explain);
        check(explain.contains("\"outboundId\":\"outbound-"), "redacted outbound id: " + explain);
        check(!explain.contains("192.0.2.5") && !explain.contains(UUID) && !explain.contains(PUBKEY),
                "explain leaked node or credential: " + explain);
        check(explain.contains("\"sourceId\":\"ruleText\""), "explain source: " + explain);

        byte[] utf8 = json.getBytes(StandardCharsets.UTF_8);
        String explainBytes = DirectCore.explain(utf8, "unicode.example", 443, "tcp");
        check(explainBytes.equals(explain), "byte explain differs from string explain");

        String pendingJson = config("node.example", ruleText, groups);
        String pending = DirectCore.preflight(pendingJson);
        check(pending.contains("\"ok\":true"), "pending preflight not ok: " + pending);
        check(pending.contains("\"status\":\"pending_resolution\""), "pending status: " + pending);
        check(pending.contains("\"pendingResolution\":true"), "pending flag: " + pending);
        check(pending.contains("\"configReady\":false"), "pending configReady: " + pending);
        check(pending.contains("\"pendingOutboundIds\":[\"outbound-"), "pending id: " + pending);
        check(!pending.contains("node.example"), "pending leaked node host: " + pending);
        check(DirectCore.startEngine(pendingJson, 9876) == false && !DirectCore.getLastError().isEmpty(),
                "activation must still reject unresolved node");
        String pendingExplain = DirectCore.explain(pendingJson, "unicode.example", 443, "tcp");
        check(pendingExplain.contains("\"pendingResolution\":true")
                && pendingExplain.contains("\"expectedAction\":\"proxy\""),
                "pending explain: " + pendingExplain);

        String badCreds = pendingJson.replace(UUID, "not-a-uuid");
        String badCredsResp = DirectCore.preflight(badCreds);
        check(badCredsResp.contains("\"ok\":false") && !badCredsResp.contains("not-a-uuid"),
                "pending must still validate credentials: " + badCredsResp);

        String badSetConfig = config("192.0.2.5",
                "RULE-SET,bad,DIRECT\r\nFINAL,primary\r\n",
                "\"ruleSets\":{\"bad\":\"# c\\nFINAL,SECRETVALUE\"}");
        String badSet = DirectCore.preflight(badSetConfig);
        check(badSet.contains("\"ok\":false"), "bad set accepted: " + badSet);
        check(badSet.contains("\"sourceId\":\"bad\"") && badSet.contains("\"topLine\":1")
                && badSet.contains("\"setLine\":2") && badSet.contains("\"errors\":1"),
                "bad set source/stats missing: " + badSet);
        check(!badSet.contains("SECRETVALUE"), "error leaked rule content: " + badSet);

        String badUtf8 = DirectCore.preflight(new byte[]{(byte) 0xff, '{', '}'});
        check(badUtf8.contains("\"ok\":false"), "invalid UTF-8 accepted: " + badUtf8);

        byte[] oversized = new byte[DirectCore.MAX_CONFIG_BYTES + 1];
        for (int i = 0; i < oversized.length; i++) {
            oversized[i] = ' ';
        }
        String over = DirectCore.preflight(oversized);
        check(over.contains("\"ok\":false") && over.contains("invalid v2 config size"),
                "oversized preflight not rejected: " + over);
        check(!DirectCore.startEngine(oversized, 9876)
                        && DirectCore.getLastError().contains("invalid v2 config size"),
                "oversized start limit differs from preflight");

        // Concurrent no-TUN calls must not affect active engine state.
        long[] statsBefore = DirectCore.getStats();
        boolean runningBefore = DirectCore.isRunning();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<String>> tasks = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                final int n = i;
                tasks.add(() -> {
                    String p = DirectCore.preflight(json);
                    check(p.contains("\"ok\":true"), "concurrent preflight: " + p);
                    String e = DirectCore.explain(utf8, "unicode.example", 443,
                            (n & 1) == 0 ? "tcp" : "udp");
                    check(e.contains("\"ok\":true"), "concurrent explain: " + e);
                    return e;
                });
            }
            for (Future<String> f : pool.invokeAll(tasks)) {
                check(f.get().contains("\"expectedAction\":\"proxy\""), "concurrent result");
            }
        } finally {
            pool.shutdownNow();
        }
        check(DirectCore.isRunning() == runningBefore, "preflight changed running state");
        long[] statsAfter = DirectCore.getStats();
        check(statsAfter.length == statsBefore.length, "stats length changed");
        for (int i = 0; i < statsAfter.length; i++) {
            check(statsAfter[i] == statsBefore[i], "preflight changed stats");
        }
        check(DirectCore.getDiagnostics().isEmpty(), "diagnostics unexpectedly enabled");

        System.out.println("JNI preflight/explain checks passed");
    }
}
