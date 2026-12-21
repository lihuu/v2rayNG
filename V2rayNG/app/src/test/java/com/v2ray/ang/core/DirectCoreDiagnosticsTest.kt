package com.v2ray.ang.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DirectCoreDiagnosticsTest {
    @Test
    fun sanitizesOnlyPrivacySafeAggregateTokens() {
        val raw = "serve_tcp=2 route_tcp_proxy=1 proxy_udp_vision443_reject=3"
        assertEquals(raw, DirectCoreDiagnostics.sanitizeSnapshot(raw))
        assertEquals(
            "phase=periodic $raw",
            DirectCoreDiagnostics.formatLogLine("periodic", raw),
        )
    }

    @Test
    fun rejectsAddressesDomainsNamesAndMalformedSnapshots() {
        assertNull(DirectCoreDiagnostics.sanitizeSnapshot(""))
        assertNull(DirectCoreDiagnostics.sanitizeSnapshot("host=example.com"))
        assertNull(DirectCoreDiagnostics.sanitizeSnapshot("ip=1.2.3.4"))
        assertNull(DirectCoreDiagnostics.sanitizeSnapshot("node=primary"))
        assertNull(DirectCoreDiagnostics.sanitizeSnapshot("target=[2001:db8::1]:443"))
        assertNull(DirectCoreDiagnostics.sanitizeSnapshot("serve_tcp=-1"))
        assertNull(DirectCoreDiagnostics.sanitizeSnapshot("Serve_TCP=1"))
        assertNull(DirectCoreDiagnostics.sanitizeSnapshot("serve_tcp=1 serve_tcp=2"))
        assertNull(DirectCoreDiagnostics.sanitizeSnapshot("x".repeat(DirectCoreDiagnostics.MAX_SNAPSHOT_LENGTH + 1)))
        assertNull(DirectCoreDiagnostics.formatLogLine("debug", "serve_tcp=1"))
    }
}
