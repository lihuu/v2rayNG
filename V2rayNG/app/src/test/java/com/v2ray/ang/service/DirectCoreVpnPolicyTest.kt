package com.v2ray.ang.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectCoreVpnPolicyTest {
    @Test
    fun directCoreRejectsUnsupportedPerAppAndHttpProxySettingsExplicitly() {
        assertEquals(
            "direct-core backend rejects per-app proxy settings",
            DirectCoreVpnPolicy.experimentalRequirementError(
                perAppProxyEnabled = true,
                appendHttpProxyEnabled = false,
            ),
        )
        assertEquals(
            "direct-core backend rejects local HTTP proxy",
            DirectCoreVpnPolicy.experimentalRequirementError(
                perAppProxyEnabled = false,
                appendHttpProxyEnabled = true,
            ),
        )
        assertNull(DirectCoreVpnPolicy.experimentalRequirementError(false, false))
    }

    @Test
    fun directCoreSkipsHevSocksTunnelWhileDefaultPathKeepsExistingSelection() {
        assertFalse(DirectCoreVpnPolicy.shouldStartHevSocksTunnel(directCoreMode = true, usingHevTun = true))
        assertFalse(DirectCoreVpnPolicy.shouldStartHevSocksTunnel(directCoreMode = true, usingHevTun = false))
        assertTrue(DirectCoreVpnPolicy.shouldStartHevSocksTunnel(directCoreMode = false, usingHevTun = true))
        assertFalse(DirectCoreVpnPolicy.shouldStartHevSocksTunnel(directCoreMode = false, usingHevTun = false))
    }
}
