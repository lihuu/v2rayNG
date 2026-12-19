package com.v2ray.ang.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class RoutingDomainInputTest {
    @Test
    fun plainDomainsUseSelectedSuffixOrExactMode() {
        assertEquals(
            listOf("domain:example.com", "domain:a.b.example"),
            RoutingDomainInput.normalize(
                "example.com, a.b.example",
                RoutingDomainInput.MatchType.SUFFIX,
            ),
        )
        assertEquals(
            listOf("full:example.com", "full:a.b.example"),
            RoutingDomainInput.normalize(
                "example.com, a.b.example",
                RoutingDomainInput.MatchType.EXACT,
            ),
        )
        assertNull(RoutingDomainInput.normalize(" , ", RoutingDomainInput.MatchType.SUFFIX))
    }

    @Test
    fun advancedRulesRemainCompatibleRegardlessOfMode() {
        val raw = "domain:old.example, full:exact.example, geosite:cn, regexp:^.*\\.test$, keyword:ads, ext:rules.dat:tag, domain:example.com@cn"
        val expected = listOf(
            "domain:old.example",
            "full:exact.example",
            "geosite:cn",
            "regexp:^.*\\.test$",
            "keyword:ads",
            "ext:rules.dat:tag",
            "domain:example.com@cn",
        )
        assertEquals(expected, RoutingDomainInput.normalize(raw, RoutingDomainInput.MatchType.SUFFIX))
        assertEquals(expected, RoutingDomainInput.normalize(raw, RoutingDomainInput.MatchType.EXACT))
    }

    @Test
    fun existingPlainEntriesAreNotRewrittenOnSave() {
        assertEquals(
            listOf("legacy.example", "full:new.example"),
            RoutingDomainInput.normalize(
                "legacy.example, new.example",
                RoutingDomainInput.MatchType.EXACT,
                existing = listOf("legacy.example"),
            ),
        )
    }
}
