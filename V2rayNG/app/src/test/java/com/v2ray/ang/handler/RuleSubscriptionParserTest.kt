package com.v2ray.ang.handler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RuleSubscriptionParserTest {
    @Test
    fun parsesShadowrocketBasicTwoColumnRules() {
        val content = """
            # comment
            DOMAIN, Exact.Example.com, PROXY
            DOMAIN-SUFFIX,example.org
            DOMAIN-SUFFIX, *.wild.example
            DOMAIN,exact.example.com,extra,columns
            // another comment
            ; semicolon comment
        """.trimIndent()

        val result = RuleSubscriptionParser.parse(content)

        assertEquals(
            listOf(
                "full:exact.example.com",
                "domain:example.org",
                "domain:wild.example",
            ),
            result.domains
        )
        assertEquals(0, result.ignoredLines)
    }

    @Test
    fun ignoresUnsupportedAndMalformedLines() {
        val content = """
            IP-CIDR,1.1.1.1/32
            USER-AGENT,Twitter*
            DOMAIN
            DOMAIN,not a domain
            DOMAIN-SUFFIX,bad/path
            DOMAIN,ok.example
        """.trimIndent()

        val result = RuleSubscriptionParser.parse(content)

        assertEquals(listOf("full:ok.example"), result.domains)
        assertEquals(5, result.ignoredLines)
    }

    @Test
    fun returnsEmptyWhenOnlyUnsupportedOrBlank() {
        assertTrue(RuleSubscriptionParser.parse("").domains.isEmpty())
        assertTrue(RuleSubscriptionParser.parse(" \n# comment\n").domains.isEmpty())
        val result = RuleSubscriptionParser.parse("PROCESS-NAME,com.example.app\nIP-CIDR,10.0.0.0/8\n")
        assertTrue(result.domains.isEmpty())
        assertEquals(2, result.ignoredLines)
    }

    @Test
    fun parsesKeywordAndQuanxHostAliases() {
        val content = """
            DOMAIN-KEYWORD, Google, PROXY
            HOST-KEYWORD,google
            HOST, Exact.Example.com, direct
            HOST-SUFFIX,example.org,proxy
            DOMAIN-KEYWORD,bad keyword
        """.trimIndent()

        val result = RuleSubscriptionParser.parse(content)

        assertEquals(
            listOf("google", "full:exact.example.com", "domain:example.org"),
            result.domains
        )
        assertEquals(1, result.ignoredLines)
    }

    @Test
    fun stripsBomAndCrLf() {
        val content = "\uFEFFDOMAIN-SUFFIX,twitter.com\r\nDOMAIN,x.com\r\n"
        assertEquals(
            listOf("domain:twitter.com", "full:x.com"),
            RuleSubscriptionParser.parse(content).domains
        )
    }

    @Test
    fun validatesHttpsAndSanitizesCredentials() {
        assertTrue(RuleSubscriptionUrl.isValidHttpsUrl("https://example.com/rules.txt"))
        assertFalse(RuleSubscriptionUrl.isValidHttpsUrl("http://example.com/rules.txt"))
        assertFalse(RuleSubscriptionUrl.isValidHttpsUrl("https:///missing-host"))
        assertFalse(RuleSubscriptionUrl.isValidHttpsUrl("not-a-url"))

        val sanitized = RuleSubscriptionUrl.sanitizeForDisplay(
            "https://user:secret@example.com:8443/rules/list.txt?token=abc#frag"
        )
        assertEquals("https://example.com:8443/rules/list.txt", sanitized)
        assertFalse(sanitized.contains("secret"))
        assertFalse(sanitized.contains("token"))
    }
}
