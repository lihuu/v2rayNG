package com.v2ray.ang.core

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.RulesetItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectCoreLegacyRuleImportTest {
    private val base = DirectCoreRuleContent(
        "# heading\n[Rule]\n# block QUIC\nMATCH,{\"port\":\"443\",\"network\":\"udp\"},REJECT\n" +
            "# broad Google\nGEOSITE,google,默认代理\nGEOSITE,cn,DIRECT\nFINAL,默认代理\n",
        ruleSets = listOf(DirectCoreRuleSet("own", "DOMAIN,own.example")),
        bindings = listOf(DirectCorePolicyBinding("默认代理", "isp-guid")),
        dnsUpstream = "1.1.1.1:53",
        mtu = 1500,
    )
    private val legacy = RulesetItem(
        id = "isp-legacy-id", remarks = "ISP 出口", outboundTag = "ISP-链式代理",
        domain = listOf("full:api.example.com", "domain:example.ai", "regexp:^a{1,3},b$", "keyword:service", "plain:plain"),
    )
    private fun nodes(duplicate: Boolean = false) = object : DirectCoreNodeRepository {
        override fun findByGuid(guid: String): DirectCoreNodeRecord? = null
        override fun findByRemarks(remarks: String): List<DirectCoreNodeRecord> = if (remarks == "ISP-链式代理") {
            val first = DirectCoreNodeRecord("isp-guid", ProfileItem(configType = EConfigType.PROXYCHAIN, remarks = remarks))
            if (duplicate) listOf(first, first.copy(guid = "another")) else listOf(first)
        } else emptyList()
    }

    @Test
    fun `custom legacy domain set before broad presets without changing default or original data`() {
        val preset = RulesetItem(id = "preset", outboundTag = "proxy", domain = listOf("geosite:google"))
        val imported = DirectCoreLegacyRuleImport.merge(base, listOf(preset, legacy), nodes())
        assertEquals(1, imported.imported)
        assertEquals(base.bindings.first(), imported.content.bindings.first())
        assertEquals(DirectCorePolicyBinding("ISP-链式代理", "isp-guid"), imported.content.bindings.last())
        assertEquals(base.ruleSets.first(), imported.content.ruleSets.first())
        val newSet = imported.content.ruleSets.last()
        assertEquals(
            "DOMAIN,api.example.com\nDOMAIN-SUFFIX,example.ai\nDOMAIN-REGEX,^a{1,3}\\x2cb$\n" +
                "DOMAIN-KEYWORD,service\nDOMAIN-KEYWORD,plain\n",
            newSet.body,
        )
        assertTrue(imported.content.ruleText.contains("REJECT\n# ISP 出口\nRULE-SET,${newSet.id},ISP-链式代理\n# broad Google\nGEOSITE,google"))
        assertTrue(imported.content.ruleText.endsWith("GEOSITE,cn,DIRECT\nFINAL,默认代理\n"))
        val repeated = DirectCoreLegacyRuleImport.merge(imported.content, listOf(legacy), nodes())
        assertEquals(0, repeated.imported)
        assertEquals(imported.content, repeated.content)
    }

    @Test
    fun `reject ambiguous node or unsupported combined condition without partially importing domain set`() {
        assertEquals(base, DirectCoreLegacyRuleImport.merge(base, listOf(legacy), nodes(true)).content)
        assertEquals(base, DirectCoreLegacyRuleImport.merge(base, listOf(legacy.copy(ip = listOf("10.0.0.0/8"))), nodes()).content)
        assertEquals(base, DirectCoreLegacyRuleImport.merge(base, listOf(legacy.copy(domain = listOf("full:example.com", "geosite:cn"))), nodes()).content)
        assertEquals(base, DirectCoreLegacyRuleImport.merge(base, listOf(legacy.copy(enabled = false)), nodes()).content)
    }

    @Test
    fun `duplicate alias for a different node gets its own deterministic binding`() {
        val conflict = base.copy(bindings = base.bindings + DirectCorePolicyBinding("ISP-链式代理", "another"))
        val imported = DirectCoreLegacyRuleImport.merge(conflict, listOf(legacy), nodes())
        assertEquals(conflict.bindings, imported.content.bindings.dropLast(1))
        assertEquals("isp-guid", imported.content.bindings.last().guid)
        val alias = imported.content.bindings.last().alias
        assertTrue(alias != "ISP-链式代理" && alias != "默认代理")
        assertTrue(imported.content.ruleText.contains(",${alias}\n"))
        assertEquals(imported.content, DirectCoreLegacyRuleImport.merge(imported.content, listOf(legacy), nodes()).content)
    }
}
