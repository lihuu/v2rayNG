package com.v2ray.ang.core

import com.v2ray.ang.dto.entities.RulesetItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class CoreRoutingRuleMapperTest {
    @Test
    fun mapsSubscriptionRulesToCoreRulesInStoredOrder() {
        val rulesets = listOf(
            RulesetItem(
                remarks = "Twitter",
                domain = listOf("full:exact.example.com", "domain:example.org"),
                outboundTag = "direct",
            ),
            RulesetItem(
                remarks = "Custom",
                domain = listOf("domain:custom.example"),
                outboundTag = "HK Node",
            ),
            RulesetItem(
                remarks = "Group",
                domain = listOf("domain:group.example"),
                outboundTag = "My Group",
            ),
        )

        val mapped = rulesets.map { item ->
            val rule = CoreRoutingRuleMapper.map(item)
            CoreRoutingRuleMapper.resolveOutbound(
                rule = rule,
                builtinTags = setOf("direct", "proxy", "block"),
                outboundTags = setOf("proxy", "direct", "block", "HK Node"),
                balancerTags = setOf("My Group"),
            )
            rule
        }

        assertEquals(listOf("Twitter", "Custom", "Group"), rulesets.map { it.remarks })
        assertEquals(listOf("full:exact.example.com", "domain:example.org"), mapped[0].domain)
        assertEquals("direct", mapped[0].outboundTag)
        assertEquals("HK Node", mapped[1].outboundTag)
        assertNull(mapped[1].balancerTag)
        assertNull(mapped[2].outboundTag)
        assertEquals("My Group", mapped[2].balancerTag)
    }

    @Test
    fun missingOutboundThrowsInsteadOfSilentlyFallingBack() {
        val rule = CoreRoutingRuleMapper.map(
            RulesetItem(
                remarks = "Broken",
                domain = listOf("domain:broken.example"),
                outboundTag = "Removed Node",
            )
        )
        val error = assertThrows(IllegalStateException::class.java) {
            CoreRoutingRuleMapper.resolveOutbound(
                rule = rule,
                builtinTags = setOf("direct", "proxy", "block"),
                outboundTags = setOf("proxy", "direct", "block"),
                balancerTags = emptySet(),
            )
        }
        assertEquals("Outbound tag 'Removed Node' is not available", error.message)
    }
}
