package com.v2ray.ang.directcore;

import java.nio.charset.StandardCharsets;

/**
 * Independent JNI surface for the direct-core native module.
 *
 * Library: {@code libdirectcore.so}. The tun fd remains owned by the caller
 * (VpnService/ParcelFileDescriptor): direct-core never closes it. Before
 * {@link #start(String, int)} the fd must be registered through
 * {@link DirectCoreVpn#establishGuarded}, which applies self-exclusion (or a
 * test-app allowlist) to VpnService.Builder. Raw start rejects unregistered
 * fds so an app cannot accidentally route its own direct sockets back into the
 * VPN.
 */
public final class DirectCore {
    /** Serialized UTF-8 JSON size limit shared by start, preflight and explain. */
    public static final int MAX_CONFIG_BYTES = 1024 * 1024;

    private DirectCore() {}

    static {
        System.loadLibrary("directcore");
    }

    private static native boolean nativeStart(String config, int tunFd);

    private static native boolean nativeStartEngine(byte[] jsonUtf8, int tunFd);

    private static native boolean nativeStartFile(String path, int tunFd);

    private static native boolean nativeStop();

    private static native boolean nativePrepareReload(boolean enabled);

    private static native boolean nativeIsRunning();

    private static native long[] nativeGetStats();

    private static native void nativeSetDiagnosticsEnabled(boolean enabled);

    private static native String nativeGetDiagnostics();

    private static native String nativeValidateConfig(String config);

    private static native String nativePreflight(byte[] jsonUtf8);

    private static native String nativeExplain(byte[] jsonUtf8, String host, int port,
            String network);

    private static native String nativeLastError();

    private static native boolean nativeMarkTunFdExcluded(int fd);

    private static native void nativeClearTunFdExcluded(int fd);

    private static native boolean nativeIsTunFdExcluded(int fd);

    /** Starts the tunnel using a UTF-8 direct-v1 config string. */
    public static boolean start(String config, int tunFd) {
        return nativeStart(config, tunFd);
    }

    /** Starts the optional VLESS engine with strict v2 JSON. No Direct fallback. */
    public static boolean startEngine(String json, int tunFd) {
        return startEngine(json == null ? null : json.getBytes(StandardCharsets.UTF_8), tunFd);
    }

    /** Starts using explicit standard UTF-8 JSON bytes; same byte limit as preflight. */
    public static boolean startEngine(byte[] jsonUtf8, int tunFd) {
        return nativeStartEngine(jsonUtf8, tunFd);
    }

    /** Starts the tunnel using a direct-v1 config file. */
    public static boolean startFromFile(String path, int tunFd) {
        return nativeStartFile(path, tunFd);
    }

    /** Stops and joins the tunnel worker; the caller still owns tunFd. */
    public static boolean stop() {
        return nativeStop();
    }

    /** Brackets a controlled network reload; ordinary stop does not retain DNS state. */
    public static boolean prepareReload(boolean enabled) {
        return nativePrepareReload(enabled);
    }

    public static boolean isRunning() {
        return nativeIsRunning();
    }

    /**
     * Returns 16 counters:
     * [0] tx_packets [1] tx_bytes [2] rx_packets [3] rx_bytes
     * [4] tcp_direct [5] tcp_reject [6] tcp_connect_fail
     * [7] tcp_bytes_up [8] tcp_bytes_down
     * [9] udp_direct [10] udp_reject [11] udp_drop [12] udp_reply
     * [13] udp_bytes_up [14] udp_bytes_down [15] udp_targets_active
     */
    public static long[] getStats() {
        return nativeGetStats();
    }

    /**
     * Toggles privacy-safe aggregate diagnostics. Disabled by default; only the
     * standalone debug package should enable it explicitly. No destination,
     * domain, node, credential, or payload data is included.
     */
    public static void setDiagnosticsEnabled(boolean enabled) {
        nativeSetDiagnosticsEnabled(enabled);
    }

    /** Returns an empty string while diagnostics are disabled. */
    public static String getDiagnostics() {
        String value = nativeGetDiagnostics();
        return value != null ? value : "";
    }

    /** Returns null when valid, otherwise a strict parser error message. */
    public static String validateConfig(String config) {
        return nativeValidateConfig(config);
    }

    /**
     * Compiles rules and policy symbols without a TUN descriptor, DNS resolution,
     * dialing, or active-engine side effects. Returns a JSON envelope with status
     * ready, pending_resolution (node endpoint not resolved yet), or error plus
     * privacy-safe source id/line and rule-set statistics.
     */
    public static String preflight(String json) {
        return preflight(json == null ? null : json.getBytes(StandardCharsets.UTF_8));
    }

    /** Preflight with explicit standard UTF-8 JSON bytes. */
    public static String preflight(byte[] jsonUtf8) {
        return nativePreflight(jsonUtf8);
    }

    /**
     * Predicts the same route winner that Serve uses for a domain/IP, port and
     * tcp/udp. Returns a JSON envelope with expected action, policy alias,
     * redacted stable outbound id, rule source and version. This is a prediction,
     * not an observed actual outbound.
     */
    public static String explain(String json, String host, int port, String network) {
        return explain(json == null ? null : json.getBytes(StandardCharsets.UTF_8),
                host, port, network);
    }

    /** Explain with explicit standard UTF-8 JSON bytes. */
    public static String explain(byte[] jsonUtf8, String host, int port, String network) {
        return nativeExplain(jsonUtf8, host, port, network);
    }

    public static String getLastError() {
        return nativeLastError();
    }

    static boolean markTunFdExcluded(int fd) {
        return nativeMarkTunFdExcluded(fd);
    }

    static void clearTunFdExcluded(int fd) {
        nativeClearTunFdExcluded(fd);
    }

    static boolean isTunFdExcluded(int fd) {
        return nativeIsTunFdExcluded(fd);
    }
}
