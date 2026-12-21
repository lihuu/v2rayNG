package com.v2ray.ang.core

import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.RulesetItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectCoreProfileMapperTest {
    private val uuid = "00000000-0000-4000-8000-000000000001"
    private val publicKey = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"

    private fun profile(
        remarks: String = "synthetic-node",
        server: String = "192.0.2.5",
        port: String = "443",
        serverName: String = "www.example.org",
    ) = ProfileItem.create(EConfigType.VLESS).apply {
        this.remarks = remarks
        this.server = server
        serverPort = port
        password = uuid
        method = "none"
        security = AppConfig.REALITY
        network = "tcp"
        headerType = "none"
        sni = serverName
        this.publicKey = this@DirectCoreProfileMapperTest.publicKey
        shortId = "0123456789abcdef"
        fingerPrint = "chrome"
        flow = "xtls-rprx-vision"
    }

    private class FakeEndpointResolver(
        private val handler: (String, Long, () -> Boolean) -> DirectCoreResolveResult =
            { _, _, _ -> DirectCoreResolveResult.Success("192.0.2.9") },
    ) : DirectCoreEndpointResolver {
        var calls = 0
        val hosts = mutableListOf<String>()
        val timeouts = mutableListOf<Long>()

        override fun resolve(
            host: String,
            timeoutMillis: Long,
            isCancelled: () -> Boolean,
        ): DirectCoreResolveResult {
            calls++
            hosts.add(host)
            timeouts.add(timeoutMillis)
            return handler(host, timeoutMillis, isCancelled)
        }
    }

    private fun buildResult(
        profile: ProfileItem,
        rules: List<RulesetItem> = emptyList(),
        profiles: Map<String, ProfileItem> = emptyMap(),
        dns: String = "192.0.2.53:53",
        mtu: Int = 1500,
        resolver: DirectCoreEndpointResolver? = null,
        isCancelled: () -> Boolean = { false },
    ): DirectCoreProfileMapper.Result = DirectCoreProfileMapper.buildConfig(
        profile = profile,
        rules = rules,
        outboundProfiles = profiles,
        dnsUpstream = dns,
        mtu = mtu,
        endpointResolver = resolver,
        isCancelled = isCancelled,
    )

    private fun success(
        profile: ProfileItem,
        rules: List<RulesetItem> = emptyList(),
        profiles: Map<String, ProfileItem> = emptyMap(),
        dns: String = "192.0.2.53:53",
        mtu: Int = 1500,
        resolver: DirectCoreEndpointResolver? = null,
        isCancelled: () -> Boolean = { false },
    ): String {
        val result = buildResult(profile, rules, profiles, dns, mtu, resolver, isCancelled)
        assertTrue(result is DirectCoreProfileMapper.Result.Success, (result as? DirectCoreProfileMapper.Result.Failure)?.message)
        return (result as DirectCoreProfileMapper.Result.Success).json
    }

    private fun failure(
        profile: ProfileItem,
        rules: List<RulesetItem> = emptyList(),
        profiles: Map<String, ProfileItem> = emptyMap(),
        dns: String = "192.0.2.53:53",
        mtu: Int = 1500,
        resolver: DirectCoreEndpointResolver? = null,
        isCancelled: () -> Boolean = { false },
    ): String {
        val result = buildResult(profile, rules, profiles, dns, mtu, resolver, isCancelled)
        assertTrue(result is DirectCoreProfileMapper.Result.Failure)
        val message = (result as DirectCoreProfileMapper.Result.Failure).message
        assertFalse(message.contains(uuid), "error leaked uuid")
        assertFalse(message.contains(publicKey), "error leaked public key")
        assertFalse(message.contains("www.example.org"), "error leaked server name")
        return message
    }

    @Test
    fun blankRulesBuilderProducesOnlyPrimaryOutboundAndFinalRule() {
        val result = DirectCoreProfileMapper.buildBlankRulesConfig(
            profile = profile(),
            dnsUpstream = "192.0.2.53:53",
            mtu = 1500,
        )
        assertTrue(result is DirectCoreProfileMapper.Result.Success, (result as? DirectCoreProfileMapper.Result.Failure)?.message)
        val root = JsonParser.parseString((result as DirectCoreProfileMapper.Result.Success).json).asJsonObject
        assertEquals(1, root.getAsJsonArray("outbounds").size())
        assertEquals("primary", root.getAsJsonArray("outbounds").single().asJsonObject.get("name").asString)
        assertEquals("[Rule]\nFINAL,primary\n", root.get("ruleText").asString)
    }

    @Test
    fun mapsSupportedVlessRealityVisionProfileToStrictV2Json() {
        val json = success(profile())
        val root = JsonParser.parseString(json).asJsonObject
        assertEquals(2, root.get("version").asInt)
        assertEquals(1500, root.get("mtu").asInt)
        assertEquals("192.0.2.53:53", root.getAsJsonObject("dns").get("upstream").asString)
        assertEquals(60, root.getAsJsonObject("dns").get("ttl").asInt)
        val outbound = root.getAsJsonArray("outbounds").single().asJsonObject
        assertEquals("primary", outbound.get("name").asString)
        assertEquals("192.0.2.5", outbound.get("server").asString)
        assertEquals(443, outbound.get("port").asInt)
        assertEquals(uuid, outbound.get("uuid").asString)
        assertEquals("www.example.org", outbound.get("serverName").asString)
        assertEquals(publicKey, outbound.get("publicKey").asString)
        assertEquals("0123456789abcdef", outbound.get("shortId").asString)
        assertEquals("chrome", outbound.get("fingerprint").asString)
        assertEquals("xtls-rprx-vision", outbound.get("flow").asString)
        assertEquals("[Rule]\nFINAL,primary\n", root.get("ruleText").asString)
    }

    @Test
    fun bareFlowAndBlankFingerprintMapToContractDefaults() {
        val p = profile().apply {
            flow = ""
            fingerPrint = null
            network = null
            headerType = null
            method = null
            security = "REALITY"
        }
        val root = JsonParser.parseString(success(p)).asJsonObject
        val outbound = root.getAsJsonArray("outbounds").single().asJsonObject
        assertEquals("", outbound.get("flow").asString)
        assertEquals("chrome", outbound.get("fingerprint").asString)
    }

    @Test
    fun rejectsUnsupportedProtocolSecurityTransportAndOptionsWithoutLeakingSecrets() {
        val cases = listOf(
            profile().copy(configType = EConfigType.VMESS) to "unsupported profile type",
            profile().apply { security = AppConfig.TLS } to "unsupported security",
            profile().apply { network = "ws" } to "unsupported transport",
            profile().apply { headerType = "http" } to "unsupported tcp header",
            profile().apply { method = "mlkem768x25519plus.native.0rtt.key" } to "unsupported encryption",
            profile().apply { flow = "xtls-rprx-vision-udp443" } to "unsupported flow",
            profile().apply { insecure = true } to "insecure",
            profile().apply { alpn = "h2" } to "unsupported node option",
            profile().apply { finalMask = "{}" } to "unsupported node option",
            profile().apply { spiderX = "/" } to "unsupported node option",
            profile().apply { echConfigList = "AA==" } to "unsupported node option",
            profile().apply { mldsa65Verify = "AA==" } to "unsupported node option",
            profile().apply { host = "cdn.example.org" } to "unsupported node option",
            profile().apply { path = "/ws" } to "unsupported node option",
            profile().apply { server = "proxy.example.org" } to "literal IP",
            profile().apply { serverPort = "0" } to "invalid node port",
            profile().apply { password = "not-a-uuid" } to "invalid uuid",
            profile().apply { sni = "192.0.2.1" } to "invalid serverName",
            profile().apply { publicKey = "AAAA" } to "invalid publicKey",
            profile().apply { shortId = "abc" } to "invalid shortId",
            profile().apply { fingerPrint = "unknown" } to "unsupported fingerprint",
        )
        for ((p, expected) in cases) {
            val message = failure(p)
            assertTrue(message.contains(expected), "message=$message expected=$expected")
        }
        val ipv6 = JsonParser.parseString(success(profile().apply { server = "2001:db8::1" })).asJsonObject
        assertEquals("2001:db8::1", ipv6.getAsJsonArray("outbounds").single().asJsonObject.get("server").asString)
        assertTrue(failure(profile(), mtu = 1279).contains("mtu"))
        assertTrue(failure(profile(), dns = "dns.example:53").contains("dns upstream"))
        assertTrue(failure(profile(), dns = "192.0.2.53:0").contains("dns upstream"))
    }

    @Test
    fun mapsOrderedRulesAndNamedOutboundsWithoutSilentFallback() {
        val second = profile(remarks = "second-node", server = "198.51.100.7", serverName = "second.example.net")
        val rules = listOf(
            RulesetItem(enabled = true, domain = listOf("full:Exact.Example."), outboundTag = AppConfig.TAG_DIRECT),
            RulesetItem(enabled = true, domain = listOf("domain:example.org"), outboundTag = AppConfig.TAG_BLOCKED),
            RulesetItem(enabled = true, ip = listOf("192.0.2.0/24", "2001:db8::/32"), outboundTag = AppConfig.TAG_PROXY),
            RulesetItem(enabled = true, domain = listOf("keyword:ads", "regexp:^ad[0-9]+\\.test$"), outboundTag = "synthetic-node"),
            RulesetItem(enabled = true, domain = listOf("domain:other.example"), outboundTag = "second-node"),
            RulesetItem(enabled = false, domain = listOf("domain:disabled.example"), outboundTag = AppConfig.TAG_DIRECT),
        )
        val root = JsonParser.parseString(
            success(profile(), rules = rules, profiles = mapOf("second-node" to second))
        ).asJsonObject
        val outbounds = root.getAsJsonArray("outbounds")
        assertEquals(2, outbounds.size())
        assertEquals("primary", outbounds[0].asJsonObject.get("name").asString)
        assertEquals("node-1", outbounds[1].asJsonObject.get("name").asString)
        assertEquals("198.51.100.7", outbounds[1].asJsonObject.get("server").asString)

        val ruleText = root.get("ruleText").asString
        val expectedLines = listOf(
            "[Rule]",
            "DOMAIN,exact.example,direct",
            "DOMAIN-SUFFIX,example.org,reject",
            "IP-CIDR,192.0.2.0/24,primary,no-resolve",
            "IP-CIDR6,2001:db8::/32,primary,no-resolve",
            "DOMAIN-KEYWORD,ads,primary",
            "DOMAIN-REGEX,^ad[0-9]+\\.test$,primary",
            "DOMAIN-SUFFIX,other.example,node-1",
            "FINAL,primary",
            "",
        )
        assertEquals(expectedLines, ruleText.split('\n'))
    }

    @Test
    fun mapsPortAndNetworkConditionsWithAndOrSemanticsWithoutSplittingRule() {
        val rules = listOf(
            RulesetItem(
                enabled = true,
                domain = listOf("full:exact.example", "domain:example.org", "keyword:ads", "regexp:^ad[0-9]+\\.test$"),
                port = "443, 8443-8444",
                network = "UDP, tcp",
                outboundTag = AppConfig.TAG_BLOCKED,
            ),
            RulesetItem(
                enabled = true,
                ip = listOf("192.0.2.0/24", "2001:db8::/32"),
                port = "0-65535",
                outboundTag = AppConfig.TAG_DIRECT,
            ),
            RulesetItem(
                enabled = true,
                port = "443",
                network = "udp",
                outboundTag = AppConfig.TAG_BLOCKED,
            ),
            RulesetItem(
                enabled = true,
                domain = listOf("domain:both.example"),
                ip = listOf("198.51.100.0/24"),
                outboundTag = AppConfig.TAG_DIRECT,
            ),
            RulesetItem(
                enabled = true,
                network = "tcp",
                outboundTag = AppConfig.TAG_PROXY,
            ),
        )
        val root = JsonParser.parseString(success(profile(), rules = rules)).asJsonObject
        val lines = root.get("ruleText").asString.split('\n')
        assertEquals(
            listOf(
                "[Rule]",
                "MATCH,{\"domains\":[\"full:exact.example\",\"domain:example.org\",\"keyword:ads\",\"regexp:^ad[0-9]+\\\\.test$\"],\"port\":\"443, 8443-8444\",\"network\":\"tcp,udp\"},reject",
                "MATCH,{\"cidrs\":[\"192.0.2.0/24\",\"2001:db8::/32\"],\"port\":\"0-65535\"},direct",
                "MATCH,{\"port\":\"443\",\"network\":\"udp\"},reject",
                "MATCH,{\"domains\":[\"domain:both.example\"],\"cidrs\":[\"198.51.100.0/24\"]},direct",
                "MATCH,{\"network\":\"tcp\"},primary",
                "FINAL,primary",
                "",
            ),
            lines,
        )
    }

    @Test
    fun rejectsUnsupportedRuleConditionsAndTargetsExplicitly() {
        val cases = listOf(
            RulesetItem(enabled = true, domain = listOf("domain:a.example"), outboundTag = AppConfig.TAG_DIRECT, process = listOf("app.one")) to "per-app",
            RulesetItem(enabled = true, domain = listOf("domain:a.example"), outboundTag = AppConfig.TAG_DIRECT, protocol = listOf("tls")) to "protocol",
            RulesetItem(enabled = true, domain = listOf("domain:a.example"), outboundTag = AppConfig.TAG_DIRECT, port = "443,") to "invalid port condition",
            RulesetItem(enabled = true, domain = listOf("domain:a.example"), outboundTag = AppConfig.TAG_DIRECT, port = "443-80") to "invalid port condition",
            RulesetItem(enabled = true, domain = listOf("domain:a.example"), outboundTag = AppConfig.TAG_DIRECT, port = "65536") to "invalid port condition",
            RulesetItem(enabled = true, domain = listOf("domain:a.example"), outboundTag = AppConfig.TAG_DIRECT, port = "abc") to "invalid port condition",
            RulesetItem(enabled = true, domain = listOf("domain:a.example"), outboundTag = AppConfig.TAG_DIRECT, network = "icmp") to "invalid network condition",
            RulesetItem(enabled = true, domain = listOf("domain:a.example"), outboundTag = AppConfig.TAG_DIRECT, network = "tcp,") to "invalid network condition",
            RulesetItem(enabled = true, outboundTag = AppConfig.TAG_DIRECT) to "no supported condition",
            RulesetItem(enabled = true, domain = listOf("geosite:cn"), outboundTag = AppConfig.TAG_DIRECT) to "unsupported or invalid domain",
            RulesetItem(enabled = true, domain = listOf("domain:a.example@cn"), outboundTag = AppConfig.TAG_DIRECT) to "unsupported or invalid domain",
            RulesetItem(enabled = true, domain = listOf("full:bad domain"), outboundTag = AppConfig.TAG_DIRECT) to "unsupported or invalid domain",
            RulesetItem(enabled = true, ip = listOf("192.0.2.1/24"), outboundTag = AppConfig.TAG_DIRECT) to "invalid cidr",
            RulesetItem(enabled = true, ip = listOf("10.0.0.0/33"), outboundTag = AppConfig.TAG_DIRECT) to "invalid cidr",
            RulesetItem(enabled = true, ip = listOf("2001:db8::1/32"), outboundTag = AppConfig.TAG_DIRECT) to "invalid cidr",
            RulesetItem(enabled = true, domain = listOf("domain:a.example"), outboundTag = "missing-node") to "rule outbound is unsupported",
            RulesetItem(enabled = true, domain = listOf("domain:a.example"), outboundTag = "custom-node") to "unsupported profile type",
        )
        val custom = RulesetItem(enabled = true, domain = listOf("domain:a.example"), outboundTag = "custom-node")
        for ((rule, expected) in cases) {
            val message = if (rule == custom) {
                failure(profile(), rules = listOf(rule), profiles = mapOf("custom-node" to ProfileItem.create(EConfigType.CUSTOM)))
            } else {
                failure(profile(), rules = listOf(rule))
            }
            assertTrue(message.contains(expected), "message=$message expected=$expected")
        }
    }

    @Test
    fun normalizesLiteralDnsUpstreamAndRejectsNonLiteralValues() {
        assertEquals("192.0.2.53:53", DirectCoreProfileMapper.normalizeUpstreamOrNull("192.0.2.53"))
        assertEquals("192.0.2.53:5353", DirectCoreProfileMapper.normalizeUpstreamOrNull("192.0.2.53:5353"))
        assertEquals("[2001:db8::53]:53", DirectCoreProfileMapper.normalizeUpstreamOrNull("2001:db8::53"))
        assertEquals("[2001:db8::53]:5353", DirectCoreProfileMapper.normalizeUpstreamOrNull("[2001:db8::53]:5353"))
        assertEquals(null, DirectCoreProfileMapper.normalizeUpstreamOrNull("dns.example:53"))
        assertEquals(null, DirectCoreProfileMapper.normalizeUpstreamOrNull("https://dns.example/dns-query"))
        assertEquals(null, DirectCoreProfileMapper.normalizeUpstreamOrNull("192.0.2.53:0"))
        assertEquals(null, DirectCoreProfileMapper.normalizeUpstreamOrNull("192.0.2.53:65536"))
        assertEquals(null, DirectCoreProfileMapper.normalizeUpstreamOrNull("2001:db8:::53"))
        assertEquals(null, DirectCoreProfileMapper.normalizeUpstreamOrNull("[2001:db8::53"))
    }

    @Test
    fun resolvesDomainEndpointWithInjectedResolverPreservingTlsAndIdentity() {
        val resolver = FakeEndpointResolver()
        val p = profile(server = "Proxy.Example.ORG.", serverName = "www.example.org")
        val root = JsonParser.parseString(success(p, resolver = resolver)).asJsonObject
        val outbound = root.getAsJsonArray("outbounds").single().asJsonObject
        assertEquals("192.0.2.9", outbound.get("server").asString)
        assertEquals("www.example.org", outbound.get("serverName").asString)
        assertEquals(443, outbound.get("port").asInt)
        assertEquals(uuid, outbound.get("uuid").asString)
        assertEquals(publicKey, outbound.get("publicKey").asString)
        assertEquals("0123456789abcdef", outbound.get("shortId").asString)
        assertEquals("chrome", outbound.get("fingerprint").asString)
        assertEquals("xtls-rprx-vision", outbound.get("flow").asString)
        assertEquals("192.0.2.53:53", root.getAsJsonObject("dns").get("upstream").asString)
        assertEquals(listOf("proxy.example.org"), resolver.hosts)
        assertEquals(1, resolver.calls)
        assertTrue(resolver.timeouts.single() in 1..DirectCoreProfileMapper.DNS_RESOLUTION_TIMEOUT_MS)
    }

    @Test
    fun resolvesIpv6DomainResultAndReusesResolvedHostWithinOneBuild() {
        val resolver = FakeEndpointResolver { _, _, _ -> DirectCoreResolveResult.Success("2001:db8::9") }
        val second = profile(
            remarks = "second-node",
            server = "PROXY.example.org",
            serverName = "second.example.net",
        )
        val rules = listOf(
            RulesetItem(enabled = true, domain = listOf("domain:other.example"), outboundTag = "second-node"),
        )
        val root = JsonParser.parseString(
            success(profile(server = "proxy.example.org"), rules = rules, profiles = mapOf("second-node" to second), resolver = resolver)
        ).asJsonObject
        val outbounds = root.getAsJsonArray("outbounds")
        assertEquals(2, outbounds.size())
        assertEquals("2001:db8::9", outbounds[0].asJsonObject.get("server").asString)
        assertEquals("2001:db8::9", outbounds[1].asJsonObject.get("server").asString)
        assertEquals("www.example.org", outbounds[0].asJsonObject.get("serverName").asString)
        assertEquals("second.example.net", outbounds[1].asJsonObject.get("serverName").asString)
        assertEquals(listOf("proxy.example.org"), resolver.hosts)
        assertEquals(1, resolver.calls)
    }

    @Test
    fun literalIpEndpointsNeverInvokeResolver() {
        val resolver = FakeEndpointResolver { _, _, _ -> throw AssertionError("resolver must not be called for literal IP") }
        val v4Root = JsonParser.parseString(success(profile(server = "192.0.2.5"), resolver = resolver)).asJsonObject
        assertEquals("192.0.2.5", v4Root.getAsJsonArray("outbounds").single().asJsonObject.get("server").asString)
        val v6Root = JsonParser.parseString(success(profile(server = "2001:db8::1"), resolver = resolver)).asJsonObject
        assertEquals("2001:db8::1", v6Root.getAsJsonArray("outbounds").single().asJsonObject.get("server").asString)
        assertEquals(0, resolver.calls)
    }

    @Test
    fun resolutionErrorsTimeoutCancellationAndNetworkChangesAreExplicitWithoutNodeInfo() {
        val domain = "proxy.example.org"
        val cases = listOf(
            DirectCoreResolveFailure.NO_NETWORK to "no authorized network",
            DirectCoreResolveFailure.NO_DNS_SERVER to "no DNS server",
            DirectCoreResolveFailure.TIMEOUT to "timed out",
            DirectCoreResolveFailure.CANCELLED to "cancelled",
            DirectCoreResolveFailure.NETWORK_CHANGED to "network changed",
            DirectCoreResolveFailure.FAILED to "resolution failed",
        )
        for ((reason, expected) in cases) {
            val resolver = FakeEndpointResolver { _, _, _ -> DirectCoreResolveResult.Failure(reason) }
            val p = profile(remarks = "private-node", server = domain, serverName = "www.example.org")
            val message = failure(p, resolver = resolver)
            assertTrue(message.contains(expected), "message=$message expected=$expected")
            assertFalse(message.contains(domain), "error leaked node host: $message")
            assertFalse(message.contains("192.0.2"), "error leaked address: $message")
            assertFalse(message.contains("private-node"), "error leaked profile name: $message")
            assertEquals(1, resolver.calls)
        }

        val cancelledResolver = FakeEndpointResolver()
        val cancelled = failure(
            profile(server = domain),
            resolver = cancelledResolver,
            isCancelled = { true },
        )
        assertTrue(cancelled.contains("cancelled"), cancelled)
        assertEquals(0, cancelledResolver.calls)

        val throwingResolver = FakeEndpointResolver { _, _, _ -> throw IllegalStateException("proxy.example.org 192.0.2.9") }
        val thrown = failure(profile(server = domain), resolver = throwingResolver)
        assertTrue(thrown.contains("resolution failed"), thrown)
        assertFalse(thrown.contains(domain), "error leaked thrown host: $thrown")
        assertFalse(thrown.contains("192.0.2.9"), "error leaked thrown address: $thrown")
    }

    @Test
    fun rejectsInvalidResolverAddressesAndInvalidDomainsWithoutNetworkOrLeaks() {
        val invalidAddresses = listOf(
            "",
            "not-an-ip",
            "0.0.0.0",
            "::",
            "[192.0.2.1]",
            "192.0.2.1%wlan0",
            "192.0.2.256",
            "proxy.example.org",
        )
        for (address in invalidAddresses) {
            val resolver = FakeEndpointResolver { _, _, _ -> DirectCoreResolveResult.Success(address) }
            val message = failure(profile(server = "proxy.example.org"), resolver = resolver)
            assertTrue(message.contains("invalid address"), "address=$address message=$message")
            if (address.isNotEmpty()) {
                assertFalse(message.contains(address), "error leaked resolved value: $message")
            }
            assertFalse(message.contains("proxy.example.org"), "error leaked host: $message")
            assertEquals(1, resolver.calls)
        }

        val invalidDomains = listOf(
            "",
            "bad..example",
            "-bad.example",
            "bad-.example",
            "bad_host.example",
            "bad host.example",
            "192.0.2.1:443",
            "[2001:db8::1]",
            "bad.example..",
        )
        for (domain in invalidDomains) {
            val resolver = FakeEndpointResolver()
            val message = failure(profile(server = domain), resolver = resolver)
            assertTrue(message.contains("invalid node server"), "domain=$domain message=$message")
            assertEquals(0, resolver.calls)
            if (domain.isNotBlank()) {
                assertFalse(message.contains(domain), "error leaked invalid domain: $message")
            }
        }
    }

    @Test
    fun resolverIsNotInvokedWhenOtherProfileValidationFails() {
        val resolver = FakeEndpointResolver()
        val message = failure(
            profile(server = "proxy.example.org").apply { password = "not-a-uuid" },
            resolver = resolver,
        )
        assertTrue(message.contains("invalid uuid"), message)
        assertEquals(0, resolver.calls)
        val badSni = failure(
            profile(server = "proxy.example.org").apply { sni = "192.0.2.1" },
            resolver = resolver,
        )
        assertTrue(badSni.contains("invalid serverName"), badSni)
        assertEquals(0, resolver.calls)
    }
}
