package com.v2ray.ang.handler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RuleSubscriptionUrlTest {

    @Test
    fun allowsOnlyHttpsWithHost() {
        assertTrue(RuleSubscriptionUrl.isValidHttpsUrl("https://rules.example.com/list.txt"))
        assertFalse(RuleSubscriptionUrl.isValidHttpsUrl("http://rules.example.com/list.txt"))
        assertFalse(RuleSubscriptionUrl.isValidHttpsUrl("https:///missing-host"))
        assertFalse(RuleSubscriptionUrl.isValidHttpsUrl("not-a-url"))
    }

    @Test
    fun redactsQueryFragmentUserinfoAndPathTokens() {
        val queryToken = RuleSubscriptionUrl.sanitizeForDisplay(
            "https://user:pass@sub.example.com/rules/ai.list?token=supersecret#frag"
        )
        assertEquals("https://sub.example.com/rules/ai.list", queryToken)

        val pathAfterKeyword = RuleSubscriptionUrl.sanitizeForDisplay(
            "https://sub.example.com/api/sub/my-secret-token-99/rules.txt?flag=1"
        )
        assertEquals("https://sub.example.com/api/sub/***/rules.txt", pathAfterKeyword)

        val uuidInPath = RuleSubscriptionUrl.sanitizeForDisplay(
            "https://sub.example.com/b831381d-6324-4d53-ad4f-8cda48b30811/list.conf"
        )
        assertEquals("https://sub.example.com/***/list.conf", uuidInPath)

        val longMixedToken = RuleSubscriptionUrl.sanitizeForDisplay(
            "https://sub.example.com/feeds/a1B2c3D4e5F6g7H8i9J0kLmN.txt"
        )
        assertEquals("https://sub.example.com/feeds/***.txt", longMixedToken)

        val readable = RuleSubscriptionUrl.sanitizeForDisplay(
            "https://raw.githubusercontent.com/org/rules/main/ai.list"
        )
        assertEquals("https://raw.githubusercontent.com/org/rules/main/ai.list", readable)
    }
}
