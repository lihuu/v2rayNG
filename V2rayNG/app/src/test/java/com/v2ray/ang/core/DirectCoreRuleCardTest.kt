package com.v2ray.ang.core

import com.v2ray.ang.ui.mobile.DirectCoreOrderedRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectCoreRuleCardTest {
    private val raw = "[Rule]\n# UDP\nMATCH,{\"port\":\"443\",\"network\":\"udp\"},REJECT\n" +
        "# DNS\nIP-CIDR,1.1.1.1/32,DIRECT,no-resolve\nIP-CIDR6,2001:db8::1/128,DIRECT,no-resolve\n" +
        "# ISP\nRULE-SET,isp,ISP\nFINAL,默认代理\n"

    @Test fun groupedCardsRoundTripAndMoveAsOneUnit() {
        val model = DirectCoreOrderedRules.parse(raw)
        val groups = model.cards()
        assertEquals(listOf(1, 2, 1, 1), groups.map { it.rows.size })
        assertEquals(raw, model.text())
        val moved = model.moveCard(groups[1].id, groups[2].id)
        assertTrue(moved.text().indexOf("# ISP") < moved.text().indexOf("# DNS"))
        assertTrue(moved.text().contains("IP-CIDR,1.1.1.1/32,DIRECT,no-resolve\nIP-CIDR6,2001:db8::1/128,DIRECT,no-resolve"))
        assertEquals(model, model.moveCard(groups[1].id, groups.last().id))
    }

    @Test fun assigningOneCardPreservesAllConditions() {
        val model = DirectCoreOrderedRules.parse(raw)
        val dns = model.cards()[1]
        val changed = model.assignCardPolicy(dns.id, "ISP")
        assertEquals(listOf("ISP", "ISP"), changed.cards()[1].rows.map { it.policy })
        assertTrue(changed.text().contains("IP-CIDR,1.1.1.1/32,ISP,no-resolve"))
        assertTrue(changed.text().contains("IP-CIDR6,2001:db8::1/128,ISP,no-resolve"))
    }

    @Test fun cardConditionEditKeepsProtocolAndModifiers() {
        val model = DirectCoreOrderedRules.parse(raw)
        val dns = model.cards()[1]
        assertEquals(listOf("IP-CIDR,1.1.1.1/32,no-resolve", "IP-CIDR6,2001:db8::1/128,no-resolve"), dns.rows.map { it.condition })
        val edited = model.replaceCard(dns.id, "DNS", listOf("IP-CIDR,8.8.8.8/32,no-resolve", "DOMAIN-SUFFIX,dns.example,port=443"), "DIRECT")
        assertTrue(edited.text().contains("IP-CIDR,8.8.8.8/32,DIRECT,no-resolve\nDOMAIN-SUFFIX,dns.example,DIRECT,port=443"))
        assertTrue(edited.text().contains("MATCH,{\"port\":\"443\",\"network\":\"udp\"},REJECT"))
        val added = edited.addCard("Custom", listOf("DOMAIN,foo.example", "DOMAIN-SUFFIX,bar.example"), "ISP")
        assertEquals(2, added.cards().first { it.title == "Custom" }.rows.size)
    }
    @Test fun sourceBackedConditionsReadOnlyButPriorOverrideAllowed() {
        val model = DirectCoreOrderedRules.parse(raw)
        val source = model.cards().first { it.title == "ISP" }
        assertTrue(source.sourceBacked)
        assertEquals(model, model.replaceCard(source.id, "ISP", listOf("DOMAIN,wrong.example"), "ISP"))
        assertEquals(model, model.edit(source.id, "RULE-SET,different,ISP"))
        val changed = model.assignCardPolicy(source.id, "DIRECT")
        assertTrue(changed.text().contains("RULE-SET,isp,DIRECT"))
        val override = model.addCard("Exception", listOf("DOMAIN,accounts.google.com"), "DIRECT", source.id)
        assertTrue(override.text().indexOf("# Exception") < override.text().indexOf("# ISP"))
        assertTrue(override.text().contains("RULE-SET,isp,ISP"))
        val geo = DirectCoreOrderedRules.parse("# Geo\nGEOSITE,google,ISP\nFINAL,默认代理\n")
        assertTrue(geo.cards().first().sourceBacked)
        assertEquals(geo, geo.replaceCard(geo.cards().first().id, "Geo", listOf("GEOSITE,cn"), "ISP"))
    }
}
