package com.v2ray.ang.service

import com.v2ray.ang.core.DirectCoreProfileMapper
import java.net.InetAddress

internal data class DirectCoreVpnRoute(val address: String, val prefix: Int)

internal data class DirectCoreVpnInterfacePlan(
    val mtu: Int,
    val ipv4Address: String,
    val ipv4Prefix: Int,
    val ipv6Address: String,
    val ipv6Prefix: Int,
    val dnsServers: List<String>,
    val ipv4Routes: List<DirectCoreVpnRoute>,
    val ipv6Routes: List<DirectCoreVpnRoute>,
    val bypassLan: Boolean = false,
)

internal sealed interface DirectCoreVpnPlanResult {
    data class Success(val plan: DirectCoreVpnInterfacePlan) : DirectCoreVpnPlanResult
    data class Failure(val message: String) : DirectCoreVpnPlanResult
}

/**
 * Pure decisions for the optional direct-core VPN path. Keeping them outside the Android
 * service lets JVM tests cover the explicit rejection and TUN ownership choices.
 */
internal object DirectCoreVpnPolicy {
    const val INDEPENDENT_IPV4_ADDRESS = "10.10.14.1"
    const val INDEPENDENT_IPV4_PREFIX = 30
    const val INDEPENDENT_IPV6_ADDRESS = "fc00::10:10:14:1"
    const val INDEPENDENT_IPV6_PREFIX = 126
    const val INDEPENDENT_DNS_IPV4 = "10.10.14.2"
    const val INDEPENDENT_DNS_IPV6 = "fc00::10:10:14:2"
    const val FAKE_IPV4_CIDR = "198.18.0.0/15"
    const val FAKE_IPV6_CIDR = "fd00:198:18::/96"

    fun experimentalRequirementError(
        perAppProxyEnabled: Boolean,
        appendHttpProxyEnabled: Boolean,
    ): String? {
        if (perAppProxyEnabled) {
            return "direct-core backend rejects per-app proxy settings"
        }
        if (appendHttpProxyEnabled) {
            return "direct-core backend rejects local HTTP proxy"
        }
        return null
    }

    fun shouldStartHevSocksTunnel(directCoreMode: Boolean, usingHevTun: Boolean): Boolean =
        !directCoreMode && usingHevTun

    /**
     * Independent test-mode builder parameters. Legacy LAN bypass, per-app proxy, IPv6 and
     * append-HTTP preferences are intentionally not inputs: both address families, both
     * FakeIP pools and the tunnel DNS addresses are always captured.
     */
    // Complement of the LAN IP ranges; multicast is left on the physical link.
    // Explicit tunnel DNS and FakeIP routes are re-added below.
    private val bypassV4 = listOf(
        "0.0.0.0/5",
        "8.0.0.0/7",
        "11.0.0.0/8",
        "12.0.0.0/6",
        "16.0.0.0/4",
        "32.0.0.0/3",
        "64.0.0.0/2",
        "128.0.0.0/3",
        "160.0.0.0/5",
        "168.0.0.0/8",
        "169.0.0.0/9",
        "169.128.0.0/10",
        "169.192.0.0/11",
        "169.224.0.0/12",
        "169.240.0.0/13",
        "169.248.0.0/14",
        "169.252.0.0/15",
        "169.255.0.0/16",
        "170.0.0.0/7",
        "172.0.0.0/12",
        "172.32.0.0/11",
        "172.64.0.0/10",
        "172.128.0.0/9",
        "173.0.0.0/8",
        "174.0.0.0/7",
        "176.0.0.0/4",
        "192.0.0.0/9",
        "192.128.0.0/11",
        "192.160.0.0/13",
        "192.169.0.0/16",
        "192.170.0.0/15",
        "192.172.0.0/14",
        "192.176.0.0/12",
        "192.192.0.0/10",
        "193.0.0.0/8",
        "194.0.0.0/7",
        "196.0.0.0/6",
        "200.0.0.0/5",
        "208.0.0.0/4",
        "240.0.0.0/5",
        "248.0.0.0/6",
        "252.0.0.0/7",
        "254.0.0.0/8",
        "255.0.0.0/9",
        "255.128.0.0/10",
        "255.192.0.0/11",
        "255.224.0.0/12",
        "255.240.0.0/13",
        "255.248.0.0/14",
        "255.252.0.0/15",
        "255.254.0.0/16",
        "255.255.0.0/17",
        "255.255.128.0/18",
        "255.255.192.0/19",
        "255.255.224.0/20",
        "255.255.240.0/21",
        "255.255.248.0/22",
        "255.255.252.0/23",
        "255.255.254.0/24",
        "255.255.255.0/25",
        "255.255.255.128/26",
        "255.255.255.192/27",
        "255.255.255.224/28",
        "255.255.255.240/29",
        "255.255.255.248/30",
        "255.255.255.252/31",
        "255.255.255.254/32"
    )
    private val bypassV6 = listOf(
        "::/1",
        "8000::/2",
        "c000::/3",
        "e000::/4",
        "f000::/5",
        "f800::/6",
        "fe00::/9",
        "fec0::/10"
    )

    fun independentInterfacePlan(mtu: Int, bypassLan: Boolean = false): DirectCoreVpnPlanResult {
        if (mtu !in DirectCoreProfileMapper.MIN_MTU..DirectCoreProfileMapper.MAX_MTU) {
            return DirectCoreVpnPlanResult.Failure("direct-core: mtu out of range")
        }
        val plan = DirectCoreVpnInterfacePlan(
            mtu = mtu,
            ipv4Address = INDEPENDENT_IPV4_ADDRESS,
            ipv4Prefix = INDEPENDENT_IPV4_PREFIX,
            ipv6Address = INDEPENDENT_IPV6_ADDRESS,
            ipv6Prefix = INDEPENDENT_IPV6_PREFIX,
            dnsServers = listOf(INDEPENDENT_DNS_IPV4, INDEPENDENT_DNS_IPV6),
            ipv4Routes = if (bypassLan) (bypassV4 + "$INDEPENDENT_DNS_IPV4/32")
                .map { DirectCoreVpnRoute(it.substringBefore('/'), it.substringAfter('/').toInt()) }
            else listOf(DirectCoreVpnRoute("0.0.0.0", 0)),
            ipv6Routes = if (bypassLan) (bypassV6 + FAKE_IPV6_CIDR + "$INDEPENDENT_DNS_IPV6/128")
                .map { DirectCoreVpnRoute(it.substringBefore('/'), it.substringAfter('/').toInt()) }
            else listOf(DirectCoreVpnRoute("::", 0)),
            bypassLan = bypassLan,
        )
        validateIndependentPlan(plan)?.let { return DirectCoreVpnPlanResult.Failure(it) }
        return DirectCoreVpnPlanResult.Success(plan)
    }

    private fun validateIndependentPlan(plan: DirectCoreVpnInterfacePlan): String? {
        val clientV4 = parseAddress(plan.ipv4Address) ?: return "direct-core: invalid independent IPv4 address"
        val clientV6 = parseAddress(plan.ipv6Address) ?: return "direct-core: invalid independent IPv6 address"
        if (clientV4.address.size != 4 || clientV6.address.size != 16) {
            return "direct-core: independent address family mismatch"
        }
        val fakeV4 = parseCidr(FAKE_IPV4_CIDR) ?: return "direct-core: invalid fake IPv4 pool"
        val fakeV6 = parseCidr(FAKE_IPV6_CIDR) ?: return "direct-core: invalid fake IPv6 pool"
        val routesV4 = plan.ipv4Routes.map { parseCidr("${it.address}/${it.prefix}") ?: return "direct-core: invalid IPv4 route" }
        val routesV6 = plan.ipv6Routes.map { parseCidr("${it.address}/${it.prefix}") ?: return "direct-core: invalid IPv6 route" }
        if (!plan.bypassLan && (routesV4.singleOrNull()?.second != 0 || routesV6.singleOrNull()?.second != 0)) {
            return "direct-core: independent routes must capture both families"
        }
        if (routesV4.none { prefixContains(it, fakeV4) } || routesV6.none { prefixContains(it, fakeV6) }) {
            return "direct-core: independent routes must capture both FakeIP pools"
        }
        if (insidePrefix(clientV4, fakeV4) || insidePrefix(clientV6, fakeV6)) {
            return "direct-core: independent client address conflicts with FakeIP pool"
        }
        val dnsV4 = plan.dnsServers.filter { parseAddress(it)?.address?.size == 4 }
        val dnsV6 = plan.dnsServers.filter { parseAddress(it)?.address?.size == 16 }
        if (dnsV4.isEmpty() || dnsV6.isEmpty()) {
            return "direct-core: independent tunnel DNS must be dual-stack"
        }
        for (raw in plan.dnsServers) {
            val dns = parseAddress(raw) ?: return "direct-core: invalid independent tunnel DNS"
            if (dns.address.contentEquals(clientV4.address) || dns.address.contentEquals(clientV6.address)) {
                return "direct-core: independent tunnel DNS conflicts with client address"
            }
            if (insidePrefix(dns, fakeV4) || insidePrefix(dns, fakeV6)) {
                return "direct-core: independent tunnel DNS conflicts with FakeIP pool"
            }
            val routes = if (dns.address.size == 4) routesV4 else routesV6
            if (routes.none { insidePrefix(dns, it) }) {
                return "direct-core: independent tunnel DNS is outside captured routes"
            }
        }
        return null
    }

    private fun parseCidr(cidr: String): Pair<InetAddress, Int>? {
        val slash = cidr.indexOf('/')
        if (slash <= 0 || slash != cidr.lastIndexOf('/')) return null
        val address = parseAddress(cidr.substring(0, slash)) ?: return null
        val prefix = cidr.substring(slash + 1).toIntOrNull() ?: return null
        val max = if (address.address.size == 4) 32 else 128
        if (prefix !in 0..max) return null
        return address to prefix
    }

    private fun parseAddress(raw: String): InetAddress? {
        if (raw.isBlank() || raw.contains('%')) return null
        return try {
            InetAddress.getByName(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun prefixContains(outer: Pair<InetAddress, Int>, inner: Pair<InetAddress, Int>): Boolean {
        val outerBytes = outer.first.address
        val innerBytes = inner.first.address
        if (outerBytes.size != innerBytes.size || outer.second > inner.second) return false
        return matchesPrefix(outerBytes, outer.second, innerBytes)
    }

    private fun insidePrefix(address: InetAddress, prefix: Pair<InetAddress, Int>): Boolean {
        val bytes = address.address
        if (bytes.size != prefix.first.address.size) return false
        return matchesPrefix(prefix.first.address, prefix.second, bytes)
    }

    private fun matchesPrefix(network: ByteArray, prefix: Int, target: ByteArray): Boolean {
        val fullBytes = prefix / 8
        val remainingBits = prefix % 8
        for (i in 0 until fullBytes) {
            if (network[i] != target[i]) return false
        }
        if (remainingBits != 0) {
            val mask = (0xFF shl (8 - remainingBits)) and 0xFF
            if (((network[fullBytes].toInt() and 0xFF) and mask) !=
                ((target[fullBytes].toInt() and 0xFF) and mask)
            ) return false
        }
        return true
    }
}
