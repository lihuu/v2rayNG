package com.v2ray.ang.core

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CoreProxyChainSupportTest {
    private fun node(remarks: String, type: EConfigType = EConfigType.SHADOWSOCKS): ProfileItem {
        return ProfileItem(
            configType = type,
            remarks = remarks,
            server = "server-$remarks.example",
            serverPort = "443",
            password = "p",
            method = "aes-128-gcm",
        )
    }

    private fun chain(remarks: String, members: List<String>): ProfileItem {
        return ProfileItem(
            configType = EConfigType.PROXYCHAIN,
            remarks = remarks,
            proxyChainProfileList = members,
        )
    }

    private fun convert(profile: ProfileItem): V2rayConfig.OutboundBean {
        return V2rayConfig.OutboundBean(
            tag = "initial",
            protocol = profile.remarks,
        )
    }

    @Test
    fun chainOrderMatchesExistingCoreDialerProxySemantics() {
        val airport = node("Airport")
        val isp = node("ISP")
        val lookup = mapOf("Airport" to airport, "ISP" to isp)

        val savedMembers = CoreProxyChainSupport.resolveChainMembers(
            chainTag = "AirportISP",
            members = listOf("Airport", "ISP"),
            lookup = { lookup[it] },
        )
        assertEquals(listOf("Airport", "ISP"), savedMembers.map { it.remarks })
        assertEquals(
            listOf("ISP", "Airport"),
            CoreProxyChainSupport.dialerOrder(savedMembers).map { it.remarks },
        )

        val outbounds = CoreProxyChainSupport.buildChainOutbounds(
            chainTag = "AirportISP",
            savedMembers = savedMembers,
            convert = ::convert,
            existingTags = setOf("proxy", "direct", "block", "proxy1"),
        )

        assertEquals(2, outbounds.size)
        // Entry outbound is the last saved hop (ISP); it dials the airport first hop.
        assertEquals("AirportISP", outbounds[0].tag)
        assertEquals("ISP", outbounds[0].protocol)
        assertEquals("AirportISP#1", outbounds[1].tag)
        assertEquals("Airport", outbounds[1].protocol)
        assertEquals("AirportISP#1", outbounds[0].streamSettings?.sockopt?.dialerProxy)
        assertNull(outbounds[1].streamSettings?.sockopt?.dialerProxy)
    }

    @Test
    fun threeHopOrderKeepsFirstSavedHopAsOuterDials() {
        val lookup = mapOf(
            "A" to node("A"),
            "B" to node("B"),
            "C" to node("C"),
        )
        val saved = CoreProxyChainSupport.resolveChainMembers(
            chainTag = "ABC",
            members = listOf("A", "B", "C"),
            lookup = { lookup[it] },
        )
        val outbounds = CoreProxyChainSupport.buildChainOutbounds(
            chainTag = "ABC",
            savedMembers = saved,
            convert = ::convert,
            existingTags = setOf("proxy", "ABC#1"),
        )

        assertEquals(listOf("C", "B", "A"), outbounds.map { it.protocol })
        assertEquals(listOf("ABC", "ABC#1#", "ABC#2"), outbounds.map { it.tag })
        assertEquals("ABC#1#", outbounds[0].streamSettings?.sockopt?.dialerProxy)
        assertEquals("ABC#2", outbounds[1].streamSettings?.sockopt?.dialerProxy)
        assertNull(outbounds[2].streamSettings?.sockopt?.dialerProxy)
    }

    @Test
    fun ruleAChainAndRuleBNodeRemainIndependentAndMainProxyIsUntouched() {
        val airport = node("Airport")
        val isp = node("ISP")
        val nodeB = node("NodeB")
        val chainA = chain("ChainA", listOf("Airport", "ISP"))
        val lookup = mapOf(
            "Airport" to airport,
            "ISP" to isp,
            "NodeB" to nodeB,
        )

        val existingOutbounds = mutableListOf(
            V2rayConfig.OutboundBean(tag = AppConfig.TAG_PROXY, protocol = "vmess"),
            V2rayConfig.OutboundBean(tag = AppConfig.TAG_DIRECT, protocol = "freedom"),
            V2rayConfig.OutboundBean(tag = AppConfig.TAG_BLOCKED, protocol = "blackhole"),
        )

        val savedMembers = CoreProxyChainSupport.resolveChainMembers(
            chainTag = "ChainA",
            members = chainA.proxyChainProfileList,
            lookup = { lookup[it] },
        )
        val addedA = CoreProxyChainSupport.buildChainOutboundsFromDialerOrder(
            chainTag = "ChainA",
            dialerMembers = CoreProxyChainSupport.dialerOrder(savedMembers),
            convert = ::convert,
            existingTags = existingOutbounds.mapTo(mutableSetOf()) { it.tag },
        )
        existingOutbounds.addAll(addedA)
        val addedB = convert(nodeB).apply { tag = "NodeB" }
        existingOutbounds.add(addedB)

        assertEquals(listOf("ChainA", "ChainA#1"), addedA.map { it.tag })
        assertEquals("NodeB", addedB.tag)

        // Main proxy and built-ins are not polluted by custom behavior.
        val mainProxy = existingOutbounds.first { it.tag == AppConfig.TAG_PROXY }
        assertEquals("vmess", mainProxy.protocol)
        assertNull(mainProxy.streamSettings?.sockopt?.dialerProxy)
        val direct = existingOutbounds.first { it.tag == AppConfig.TAG_DIRECT }
        assertNull(direct.streamSettings?.sockopt?.dialerProxy)

        val chainEntry = existingOutbounds.first { it.tag == "ChainA" }
        val chainMemberTag = chainEntry.streamSettings?.sockopt?.dialerProxy
        assertEquals("ISP", chainEntry.protocol)
        assertTrue(chainMemberTag == "ChainA#1")
        assertEquals("Airport", existingOutbounds.first { it.tag == chainMemberTag }.protocol)

        val nodeOutbound = existingOutbounds.first { it.tag == "NodeB" }
        assertEquals("NodeB", nodeOutbound.protocol)
        assertNull(nodeOutbound.streamSettings?.sockopt?.dialerProxy)
    }

    @Test
    fun missingBlankAndInvalidMembersFailExplicitlyWithoutShortening() {
        val airport = node("Airport")
        val isp = node("ISP")
        val lookup = mapOf(
            "Airport" to airport,
            "ISP" to isp,
            "Group" to node("Group", EConfigType.POLICYGROUP),
            "Nested" to chain("Nested", listOf("Airport", "ISP")),
            "Raw" to node("Raw", EConfigType.CUSTOM),
            "RawOutbound" to node("RawOutbound", EConfigType.CUSTOM_OUTBOUND),
        )

        val missing = assertThrows(IllegalStateException::class.java) {
            CoreProxyChainSupport.resolveChainMembers(
                chainTag = "Broken",
                members = listOf("Airport", "Gone"),
                lookup = { lookup[it] },
            )
        }
        assertTrue(missing.message!!.contains("missing member 'Gone'"))

        val emptyMember = assertThrows(IllegalStateException::class.java) {
            CoreProxyChainSupport.resolveChainMembers(
                chainTag = "Broken",
                members = listOf("Airport", " ", "ISP"),
                lookup = { lookup[it] },
            )
        }
        assertTrue(emptyMember.message!!.contains("empty member"))

        val single = assertThrows(IllegalStateException::class.java) {
            CoreProxyChainSupport.resolveChainMembers(
                chainTag = "Broken",
                members = listOf("Airport"),
                lookup = { lookup[it] },
            )
        }
        assertTrue(single.message!!.contains("at least 2"))

        listOf("Group", "Nested", "Raw", "RawOutbound").forEach { invalidName ->
            val invalid = assertThrows(IllegalStateException::class.java) {
                CoreProxyChainSupport.resolveChainMembers(
                    chainTag = "Broken",
                    members = listOf("Airport", invalidName),
                    lookup = { lookup[it] },
                )
            }
            assertTrue(invalid.message!!.contains("invalid member '$invalidName'"))
        }
    }

    @Test
    fun conversionFailureAndTagConflictsFailWithoutPartialOutbounds() {
        val airport = node("Airport")
        val isp = node("ISP")
        val lookup = mapOf("Airport" to airport, "ISP" to isp)
        val saved = CoreProxyChainSupport.resolveChainMembers(
            chainTag = "ChainA",
            members = listOf("Airport", "ISP"),
            lookup = { lookup[it] },
        )

        val conversion = assertThrows(IllegalStateException::class.java) {
            CoreProxyChainSupport.buildChainOutbounds(
                chainTag = "ChainA",
                savedMembers = saved,
                convert = { profile -> if (profile.remarks == "ISP") null else convert(profile) },
                existingTags = setOf("proxy"),
            )
        }
        assertTrue(conversion.message!!.contains("Could not convert chain member 'ISP'"))

        val existing = mutableListOf(
            V2rayConfig.OutboundBean(tag = AppConfig.TAG_PROXY, protocol = "vmess"),
        )
        val conflict = assertThrows(IllegalStateException::class.java) {
            CoreProxyChainSupport.buildChainOutbounds(
                chainTag = AppConfig.TAG_PROXY,
                savedMembers = saved,
                convert = ::convert,
                existingTags = setOf(AppConfig.TAG_PROXY),
            )
        }
        assertTrue(conflict.message!!.contains("conflicts with an existing outbound or balancer"))
        assertEquals(1, existing.size)

        val balancerConflict = assertThrows(IllegalStateException::class.java) {
            CoreProxyChainSupport.buildChainOutbounds(
                chainTag = "ChainA",
                savedMembers = saved,
                convert = ::convert,
                existingTags = setOf("proxy"),
                existingBalancerTags = setOf("ChainA"),
            )
        }
        assertTrue(balancerConflict.message!!.contains("conflicts"))
    }

    @Test
    fun bareIpAndPlainDomainAreValidChainMembers() {
        val bareIp = node("BareIp").copy(server = "203.0.113.10")
        val bareIpv6 = node("BareIpv6").copy(server = "2001:db8::10")
        val domain = node("Domain").copy(server = "node.example.com")
        val lookup = mapOf(
            "BareIp" to bareIp,
            "BareIpv6" to bareIpv6,
            "Domain" to domain,
        )

        assertNull(CoreProxyChainSupport.defaultMemberError(bareIp))
        assertNull(CoreProxyChainSupport.defaultMemberError(bareIpv6))
        assertNull(CoreProxyChainSupport.defaultMemberError(domain))

        val saved = CoreProxyChainSupport.resolveChainMembers(
            chainTag = "Mixed",
            members = listOf("BareIp", "Domain", "BareIpv6"),
            lookup = { lookup[it] },
        )
        assertEquals(listOf("BareIp", "Domain", "BareIpv6"), saved.map { it.remarks })
        assertEquals(
            listOf("BareIpv6", "Domain", "BareIp"),
            CoreProxyChainSupport.dialerOrder(saved).map { it.remarks },
        )

        val blank = node("Blank").copy(server = "  ")
        assertTrue(CoreProxyChainSupport.defaultMemberError(blank)!!.contains("empty"))
    }

    @Test
    @Suppress("DEPRECATION")
    fun legacyProxyChainStringIsReadWhenListIsAbsent() {
        val airport = node("Airport")
        val isp = node("ISP")
        val legacy = ProfileItem(
            configType = EConfigType.PROXYCHAIN,
            remarks = "Legacy",
            proxyChainProfiles = "Airport,ISP",
        )
        val saved = CoreProxyChainSupport.resolveChainMembers(
            chainTag = legacy.remarks,
            members = legacy.proxyChainProfileList,
            legacyRaw = legacy.proxyChainProfiles,
            lookup = { mapOf("Airport" to airport, "ISP" to isp)[it] },
        )
        assertEquals(listOf("Airport", "ISP"), saved.map { it.remarks })
        assertEquals(listOf("ISP", "Airport"), CoreProxyChainSupport.dialerOrder(saved).map { it.remarks })
    }
}
