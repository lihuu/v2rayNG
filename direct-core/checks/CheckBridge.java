package com.v2ray.ang.directcore;

public final class CheckBridge {
    public static void main(String[] args) {
        String rules = "direct-v1 1500 reject\nany 192.0.2.0/24 direct\n";
        if (DirectCore.validateConfig(rules) != null
                || DirectCore.validateConfig("direct-v1 1500 proxy\n") == null
                || DirectCore.validateConfig("direct-v1 1500 reject\nany ::ffff:7f00:1/128 direct\n") == null
                || DirectCore.start(rules, 9876)
                || DirectCore.startEngine("{}", 9876)
                || DirectCore.startFromFile("unused", 9876)
                || DirectCore.getLastError().isEmpty()
                || DirectCore.getStats().length != 16
                || !DirectCore.getDiagnostics().isEmpty()
                || DirectCore.isRunning()) {
            throw new AssertionError("JNI config or unregistered descriptor check failed");
        }
        DirectCore.setDiagnosticsEnabled(true);
        if (!DirectCore.getDiagnostics().contains("tun_in_packets=")
                || !DirectCore.getDiagnostics().contains("tcp_relay_open=")) {
            throw new AssertionError("native diagnostics missing");
        }
        DirectCore.setDiagnosticsEnabled(false);
        if (!DirectCore.getDiagnostics().isEmpty()
                || !DirectCore.stop()) {
            throw new AssertionError("diagnostics disable or stop failed");
        }
        if (DirectCorePolicy.choose("test.self", new String[0]) != DirectCorePolicy.Mode.DISALLOW_SELF
                || DirectCorePolicy.choose("test.self", new String[]{"test.peer"}) != DirectCorePolicy.Mode.ALLOWLIST) {
            throw new AssertionError("Incorrect app selection");
        }
        try {
            DirectCorePolicy.choose("test.self", new String[]{"test.self"});
            throw new AssertionError("VPN owner's traffic must be excluded");
        } catch (IllegalArgumentException expected) {
            System.out.println("JNI methods and self-exclusion checks passed");
        }
    }
}
