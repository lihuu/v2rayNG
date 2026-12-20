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

class DirectCoreConfigPlannerTest {
    private val uuid = "00000000-0000-4000-8000-000000000001"
    private val publicKey = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"

    private fun profile(
        remarks: String = "synthetic-node",
        server: String = "192.0.2.5",
        serverName: String = "www.example.org",
    ) = ProfileItem.create(EConfigType.VLESS).apply {
        this.remarks = remarks
        this.server = server
        serverPort = "443"
        password = uuid
        method = "none"
        security = AppConfig.REALITY
        network = "tcp"
        headerType = "none"
        sni = serverName
        this.publicKey = this@DirectCoreConfigPlannerTest.publicKey
        shortId = "0123456789abcdef"
        fingerPrint = "chrome"
        flow = "xtls-rprx-vision"
    }

    @Test
    fun blankRulesModeBuildsEmptyRulesAndNeverReadsLegacyConfiguration() {
        var legacyRulesRead = false
        var outboundResolverCalled = false
        val result = DirectCoreConfigPlanner.build(
            profile = profile(),
            blankRules = true,
            dnsUpstream = "192.0.2.53:53",
            mtu = 1500,
            loadLegacyRules = {
                legacyRulesRead = true
                throw AssertionError("legacy rules must not be read in blank-rules mode")
            },
            resolveOutboundProfiles = { _, _ ->
                outboundResolverCalled = true
                throw AssertionError("legacy outbound profiles must not be resolved in blank-rules mode")
            },
        )
        assertTrue(result is DirectCoreProfileMapper.Result.Success)
        assertFalse(legacyRulesRead)
        assertFalse(outboundResolverCalled)

        val root = JsonParser.parseString((result as DirectCoreProfileMapper.Result.Success).json).asJsonObject
        val outbounds = root.getAsJsonArray("outbounds")
        assertEquals(1, outbounds.size())
        val primary = outbounds.single().asJsonObject
        assertEquals("primary", primary.get("name").asString)
        assertEquals("192.0.2.5", primary.get("server").asString)
        assertEquals(443, primary.get("port").asInt)
        assertEquals(uuid, primary.get("uuid").asString)
        assertEquals("www.example.org", primary.get("serverName").asString)
        assertEquals(publicKey, primary.get("publicKey").asString)
        assertEquals("0123456789abcdef", primary.get("shortId").asString)
        assertEquals("chrome", primary.get("fingerprint").asString)
        assertEquals("xtls-rprx-vision", primary.get("flow").asString)
        assertEquals("[Rule]\nFINAL,primary\n", root.get("ruleText").asString)
        assertEquals("192.0.2.53:53", root.getAsJsonObject("dns").get("upstream").asString)
        assertEquals(1500, root.get("mtu").asInt)
    }

    @Test
    fun blankRulesModeStillRejectsUnsupportedProfileWithoutLeakingSecrets() {
        val unsupported = profile(remarks = "private-node", serverName = "private.example.org").apply {
            security = AppConfig.TLS
        }
        var legacyRulesRead = false
        val result = DirectCoreConfigPlanner.build(
            profile = unsupported,
            blankRules = true,
            dnsUpstream = "192.0.2.53:53",
            mtu = 1500,
            loadLegacyRules = {
                legacyRulesRead = true
                emptyList()
            },
            resolveOutboundProfiles = { _, _ ->
                throw AssertionError("legacy outbound profiles must not be resolved in blank-rules mode")
            },
        )
        assertTrue(result is DirectCoreProfileMapper.Result.Failure)
        assertFalse(legacyRulesRead)
        val message = (result as DirectCoreProfileMapper.Result.Failure).message
        assertTrue(message.contains("unsupported security"), message)
        assertFalse(message.contains(uuid), "error leaked uuid")
        assertFalse(message.contains(publicKey), "error leaked public key")
        assertFalse(message.contains("private.example.org"), "error leaked server name")
        assertFalse(message.contains("private-node"), "error leaked profile name")
    }

    @Test
    fun compatModePreservesLegacySyntheticRuleMapping() {
        var legacyRulesRead = false
        val syntheticRules = listOf(
            RulesetItem(
                enabled = true,
                domain = listOf("domain:example.org"),
                outboundTag = AppConfig.TAG_DIRECT,
            ),
            RulesetItem(
                enabled = true,
                domain = listOf("domain:blocked.example"),
                outboundTag = AppConfig.TAG_BLOCKED,
            ),
        )
        val result = DirectCoreConfigPlanner.build(
            profile = profile(),
            blankRules = false,
            dnsUpstream = "192.0.2.53:53",
            mtu = 1500,
            loadLegacyRules = {
                legacyRulesRead = true
                syntheticRules
            },
            resolveOutboundProfiles = { rules, _ ->
                assertEquals(syntheticRules, rules)
                DirectCoreOutboundPlanResult.Success(emptyMap())
            },
        )
        assertTrue(legacyRulesRead)
        assertTrue(result is DirectCoreProfileMapper.Result.Success)
        val ruleText = JsonParser.parseString(
            (result as DirectCoreProfileMapper.Result.Success).json,
        ).asJsonObject.get("ruleText").asString
        assertEquals(
            listOf(
                "[Rule]",
                "DOMAIN-SUFFIX,example.org,direct",
                "DOMAIN-SUFFIX,blocked.example,reject",
                "FINAL,primary",
                "",
            ),
            ruleText.split('\n'),
        )
    }

    @Test
    fun compatModeStillRejectsUnsupportedConditionsAndOutboundProfilesExplicitly() {
        val unsupportedCondition = RulesetItem(
            enabled = true,
            domain = listOf("geosite:cn"),
            outboundTag = AppConfig.TAG_DIRECT,
        )
        val conditionResult = DirectCoreConfigPlanner.build(
            profile = profile(),
            blankRules = false,
            dnsUpstream = "192.0.2.53:53",
            mtu = 1500,
            loadLegacyRules = { listOf(unsupportedCondition) },
            resolveOutboundProfiles = { _, _ -> DirectCoreOutboundPlanResult.Success(emptyMap()) },
        )
        assertTrue(conditionResult is DirectCoreProfileMapper.Result.Failure)
        val conditionMessage = (conditionResult as DirectCoreProfileMapper.Result.Failure).message
        assertTrue(conditionMessage.contains("unsupported or invalid domain"), conditionMessage)

        val unknownOutbound = RulesetItem(
            enabled = true,
            domain = listOf("domain:example.org"),
            outboundTag = "missing-node",
        )
        val outboundResult = DirectCoreConfigPlanner.build(
            profile = profile(),
            blankRules = false,
            dnsUpstream = "192.0.2.53:53",
            mtu = 1500,
            loadLegacyRules = { listOf(unknownOutbound) },
            resolveOutboundProfiles = { rules, selected ->
                DirectCoreConfigPlanner.resolveLegacyOutboundProfiles(rules, selected) { emptyList() }
            },
        )
        assertTrue(outboundResult is DirectCoreProfileMapper.Result.Failure)
        assertEquals(
            "direct-core: rule outbound is unsupported",
            (outboundResult as DirectCoreProfileMapper.Result.Failure).message,
        )
    }
}
