package com.v2ray.ang.core

import com.v2ray.ang.dto.entities.RulesetItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DomainRulePreviewerTest {

    private fun rule(
        remarks: String,
        domains: List<String>,
        outbound: String,
        enabled: Boolean = true,
        ruleSubscriptionId: String? = null,
    ) = RulesetItem(
        remarks = remarks,
        domain = domains,
        outboundTag = outbound,
        enabled = enabled,
        ruleSubscriptionId = ruleSubscriptionId,
    )

    @Test
    fun exactAndSuffixBoundariesAreStrict() {
        val rules = listOf(
            rule("Exact host", listOf("full:example.org"), "direct"),
            rule("Suffix group", listOf("domain:example.org"), "chain-ai"),
        )

        val exact = DomainRulePreviewer.preview("EXAMPLE.ORG.", rules)
        assertTrue(exact.matched)
        assertEquals(DomainRulePreviewer.MatchKind.EXACT, exact.matchKind)
        assertEquals("direct", exact.predictedOutbound)
        assertEquals(1, exact.ruleIndex1Based)

        val sub = DomainRulePreviewer.preview("https://API.example.org/v1/test?x=1", rules)
        assertTrue(sub.matched)
        assertEquals(DomainRulePreviewer.MatchKind.SUFFIX, sub.matchKind)
        assertEquals("chain-ai", sub.predictedOutbound)
        assertEquals(2, sub.ruleIndex1Based)

        val lookalike = DomainRulePreviewer.preview("notexample.org", rules, defaultOutboundTag = "proxy")
        assertFalse(lookalike.matched)
        assertEquals(DomainRulePreviewer.MatchKind.DEFAULT_PROXY, lookalike.matchKind)
        assertEquals("proxy", lookalike.predictedOutbound)
    }

    @Test
    fun firstEnabledMatchWinsAndDisabledRulesAreSkipped() {
        val rules = listOf(
            rule("Disabled override", listOf("full:api.openai.com"), "direct", enabled = false),
            rule("Hand exception", listOf("full:api.openai.com"), "chain-a"),
            rule("Sub rule", listOf("domain:openai.com"), "node-b", ruleSubscriptionId = "sub-1"),
        )

        val res = DomainRulePreviewer.preview("api.openai.com", rules)
        assertTrue(res.matched)
        assertEquals(2, res.ruleIndex1Based)
        assertEquals("local", res.ruleSource)
        assertEquals("chain-a", res.predictedOutbound)

        val subRes = DomainRulePreviewer.preview("chat.openai.com", rules)
        assertTrue(subRes.matched)
        assertEquals(3, subRes.ruleIndex1Based)
        assertEquals("rule-subscription", subRes.ruleSource)
        assertEquals("node-b", subRes.predictedOutbound)
    }

    @Test
    fun supportsBlockDirectAndUnknownFallbackToDefaultProxy() {
        val rules = listOf(
            rule("Ads", listOf("domain:ads.example.com"), "block"),
            rule("Local", listOf("full:router.local"), "direct"),
            rule("Geosite only", listOf("geosite:cn"), "direct"),
        )

        assertEquals("block", DomainRulePreviewer.preview("ads.example.com", rules).predictedOutbound)
        assertEquals("direct", DomainRulePreviewer.preview("router.local", rules).predictedOutbound)

        val unknown = DomainRulePreviewer.preview("unknown.service.io", rules, defaultOutboundTag = "default-node")
        assertFalse(unknown.matched)
        assertNull(unknown.ruleIndex1Based)
        assertEquals("default-node", unknown.predictedOutbound)
        assertTrue(unknown.note?.contains("geosite") == true)
    }

    @Test
    fun normalizesInternationalizedDomainToPunycode() {
        val normalized = DomainRulePreviewer.normalizeDomain("HTTPS://例子.测试./path")
        assertTrue(normalized.startsWith("xn--"))
    }
}
