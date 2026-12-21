package com.v2ray.ang.service

import com.v2ray.ang.directcore.DirectCorePolicy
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

    @Test
    fun independentPlanAlwaysCapturesDualStackFakePoolsAndTunnelDns() {
        val result = DirectCoreVpnPolicy.independentInterfacePlan(1500)
        assertTrue(result is DirectCoreVpnPlanResult.Success)
        val plan = (result as DirectCoreVpnPlanResult.Success).plan
        assertEquals(1500, plan.mtu)
        assertEquals("10.10.14.1", plan.ipv4Address)
        assertEquals(30, plan.ipv4Prefix)
        assertEquals("fc00::10:10:14:1", plan.ipv6Address)
        assertEquals(126, plan.ipv6Prefix)
        assertEquals(listOf(DirectCoreVpnRoute("0.0.0.0", 0)), plan.ipv4Routes)
        assertEquals(listOf(DirectCoreVpnRoute("::", 0)), plan.ipv6Routes)
        assertEquals(listOf("10.10.14.2", "fc00::10:10:14:2"), plan.dnsServers)
        // The plan does not accept legacy LAN bypass, per-app, IPv6, HTTP proxy or VPN DNS
        // inputs; with empty legacy DNS it still provides its own in-tunnel dual-stack DNS.
        assertEquals(DirectCoreVpnPolicy.FAKE_IPV4_CIDR, "198.18.0.0/15")
        assertEquals(DirectCoreVpnPolicy.FAKE_IPV6_CIDR, "fd00:198:18::/96")
    }

    @Test
    fun originalPresetLanBypassKeepsFakeIpAndTunnelDnsCaptured() {
        val p = (DirectCoreVpnPolicy.independentInterfacePlan(1500, bypassLan = true)
            as DirectCoreVpnPlanResult.Success).plan
        fun captures(ip: String): Boolean {
            val target = java.net.InetAddress.getByName(ip).address
            return (p.ipv4Routes + p.ipv6Routes).any { route ->
                val network = java.net.InetAddress.getByName(route.address).address
                network.size == target.size && (0 until route.prefix).all { bit ->
                    val mask = 128 shr (bit % 8)
                    (network[bit / 8].toInt() and mask) == (target[bit / 8].toInt() and mask)
                }
            }
        }
        assertTrue(p.bypassLan)
        listOf("192.168.1.10", "10.1.2.3", "172.16.0.9", "169.254.3.4", "224.0.0.251",
            "fd12::1", "fe80::1", "ff02::fb", "255.255.255.255").forEach {
            assertFalse(captures(it), it)
        }
        listOf("1.1.1.1", "198.18.0.1", "198.19.255.255", "fd00:198:18::1",
            "10.10.14.2", "fc00::10:10:14:2", "2001:db8::1").forEach {
            assertTrue(captures(it), it)
        }
    }

    @Test
    fun independentPlanRejectsOutOfRangeMtuExplicitly() {
        val low = DirectCoreVpnPolicy.independentInterfacePlan(1279)
        assertTrue(low is DirectCoreVpnPlanResult.Failure)
        assertEquals("direct-core: mtu out of range", (low as DirectCoreVpnPlanResult.Failure).message)
        val high = DirectCoreVpnPolicy.independentInterfacePlan(9001)
        assertTrue(high is DirectCoreVpnPlanResult.Failure)
        assertEquals("direct-core: mtu out of range", (high as DirectCoreVpnPlanResult.Failure).message)
    }

    @Test
    fun independentPlanSelfExclusionDisallowsOwnPackageOnly() {
        assertEquals(
            DirectCorePolicy.Mode.DISALLOW_SELF,
            DirectCorePolicy.choose("com.v2ray.ang.directtest", emptyArray()),
        )
        try {
            DirectCorePolicy.choose("com.v2ray.ang.directtest", arrayOf("com.v2ray.ang.directtest"))
            throw AssertionError("self must not be allowed in an allowlist")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
