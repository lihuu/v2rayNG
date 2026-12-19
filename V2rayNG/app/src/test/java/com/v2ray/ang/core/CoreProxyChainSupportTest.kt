package com.v2ray.ang.core

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.RulesetItem
import com.v2ray.ang.enums.EConfigType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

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

    private fun chain(remarks: String, members: String): ProfileItem {
        return ProfileItem(
            configType = EConfigType.PROXYCHAIN,
            remarks = remarks,
            proxyChainProfiles = members,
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
            raw = "Airport,ISP",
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
            raw = "A,B,C",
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
        val chainA = chain("ChainA", "Airport,ISP")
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

        val addedA = CoreCustomOutboundBuilder.appendCustomOutbound(
            existingOutbounds = existingOutbounds,
            existingBalancerTags = emptySet(),
            tag = "ChainA",
            profile = chainA,
            lookup = { lookup[it] },
            convert = ::convert,
        )
        val addedB = CoreCustomOutboundBuilder.appendCustomOutbound(
            existingOutbounds = existingOutbounds,
            existingBalancerTags = emptySet(),
            tag = "NodeB",
            profile = nodeB,
            lookup = { lookup[it] },
            convert = ::convert,
        )

        assertEquals(listOf("ChainA", "ChainA#1"), addedA.map { it.tag })
        assertEquals(listOf("NodeB"), addedB.map { it.tag })

        // Main proxy and built-ins are not polluted by custom behavior.
        val mainProxy = existingOutbounds.first { it.tag == AppConfig.TAG_PROXY }
        assertEquals("vmess", mainProxy.protocol)
        assertNull(mainProxy.streamSettings?.sockopt?.dialerProxy)
        val direct = existingOutbounds.first { it.tag == AppConfig.TAG_DIRECT }
        assertNull(direct.streamSettings?.sockopt?.dialerProxy)

        val ruleA = CoreRoutingRuleMapper.map(
            RulesetItem(
                remarks = "Rule A",
                domain = listOf("domain:a.example"),
                outboundTag = "ChainA",
            )
        )
        val ruleB = CoreRoutingRuleMapper.map(
            RulesetItem(
                remarks = "Rule B",
                domain = listOf("domain:b.example"),
                outboundTag = "NodeB",
            )
        )
        val outboundTags = existingOutbounds.mapTo(mutableSetOf()) { it.tag }
        CoreRoutingRuleMapper.resolveOutbound(
            ruleA,
            AppConfig.BUILTIN_OUTBOUND_TAGS,
            outboundTags,
            emptySet(),
        )
        CoreRoutingRuleMapper.resolveOutbound(
            ruleB,
            AppConfig.BUILTIN_OUTBOUND_TAGS,
            outboundTags,
            emptySet(),
        )

        assertEquals("ChainA", ruleA.outboundTag)
        assertEquals("NodeB", ruleB.outboundTag)
        assertNull(ruleA.balancerTag)
        assertNull(ruleB.balancerTag)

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
            "Nested" to chain("Nested", "Airport,ISP"),
            "Raw" to node("Raw", EConfigType.CUSTOM),
        )

        val missing = assertThrows(IllegalStateException::class.java) {
            CoreProxyChainSupport.resolveChainMembers(
                chainTag = "Broken",
                raw = "Airport,Gone",
                lookup = { lookup[it] },
            )
        }
        assertTrue(missing.message!!.contains("missing member 'Gone'"))

        val emptyMember = assertThrows(IllegalStateException::class.java) {
            CoreProxyChainSupport.resolveChainMembers(
                chainTag = "Broken",
                raw = "Airport,,ISP",
                lookup = { lookup[it] },
            )
        }
        assertTrue(emptyMember.message!!.contains("empty member"))

        val single = assertThrows(IllegalStateException::class.java) {
            CoreProxyChainSupport.resolveChainMembers(
                chainTag = "Broken",
                raw = "Airport",
                lookup = { lookup[it] },
            )
        }
        assertTrue(single.message!!.contains("at least 2"))

        listOf("Group", "Nested", "Raw").forEach { invalidName ->
            val invalid = assertThrows(IllegalStateException::class.java) {
                CoreProxyChainSupport.resolveChainMembers(
                    chainTag = "Broken",
                    raw = "Airport,$invalidName",
                    lookup = { lookup[it] },
                )
            }
            assertTrue(invalid.message!!.contains("invalid member '$invalidName'"))
        }

        val existing = mutableListOf(
            V2rayConfig.OutboundBean(tag = AppConfig.TAG_PROXY, protocol = "vmess"),
        )
        val failed = assertThrows(IllegalStateException::class.java) {
            CoreCustomOutboundBuilder.appendCustomOutbound(
                existingOutbounds = existing,
                existingBalancerTags = emptySet(),
                tag = "ChainA",
                profile = chain("ChainA", "Airport,Gone"),
                lookup = { lookup[it] },
                convert = ::convert,
            )
        }
        assertTrue(failed.message!!.contains("missing member 'Gone'"))
        assertEquals(listOf(AppConfig.TAG_PROXY), existing.map { it.tag })
    }

    @Test
    fun conversionFailureAndTagConflictsFailWithoutPartialOutbounds() {
        val airport = node("Airport")
        val isp = node("ISP")
        val lookup = mapOf("Airport" to airport, "ISP" to isp)
        val saved = CoreProxyChainSupport.resolveChainMembers(
            chainTag = "ChainA",
            raw = "Airport,ISP",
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
            V2rayConfig.OutboundBean(tag = "ChainA", protocol = "shadowsocks"),
        )
        val conflict = assertThrows(IllegalStateException::class.java) {
            CoreCustomOutboundBuilder.appendCustomOutbound(
                existingOutbounds = existing,
                existingBalancerTags = emptySet(),
                tag = "ChainA",
                profile = chain("ChainA", "Airport,ISP"),
                lookup = { lookup[it] },
                convert = ::convert,
            )
        }
        assertTrue(conflict.message!!.contains("conflicts with an existing outbound or balancer"))
        assertEquals(2, existing.size)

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

        val builtinConflict = assertThrows(IllegalStateException::class.java) {
            CoreCustomOutboundBuilder.validateTagAvailable(
                tag = AppConfig.TAG_DIRECT,
                existingOutboundTags = setOf("proxy"),
                existingBalancerTags = emptySet(),
            )
        }
        assertTrue(builtinConflict.message!!.contains("built-in"))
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
            raw = "BareIp,Domain,BareIpv6",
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
    fun normalOutboundConflictIsBlockedAndRenameRecovers() {
        val existing = mutableListOf(
            V2rayConfig.OutboundBean(tag = AppConfig.TAG_PROXY, protocol = "vmess"),
            V2rayConfig.OutboundBean(tag = "NodeB", protocol = "shadowsocks"),
        )
        val profile = node("NodeB")

        val conflict = assertThrows(IllegalStateException::class.java) {
            CoreCustomOutboundBuilder.appendCustomOutbound(
                existingOutbounds = existing,
                existingBalancerTags = emptySet(),
                tag = "NodeB",
                profile = profile,
                lookup = { null },
                convert = ::convert,
            )
        }
        assertTrue(conflict.message!!.contains("conflicts"))
        assertEquals(listOf(AppConfig.TAG_PROXY, "NodeB"), existing.map { it.tag })

        val renamed = CoreCustomOutboundBuilder.appendCustomOutbound(
            existingOutbounds = existing,
            existingBalancerTags = emptySet(),
            tag = "NodeB-Renamed",
            profile = profile,
            lookup = { null },
            convert = ::convert,
        )
        assertEquals(listOf("NodeB-Renamed"), renamed.map { it.tag })
        assertEquals(3, existing.size)
    }
}
