package com.v2ray.ang.core

import com.v2ray.ang.ui.mobile.DirectCoreRulePage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectCoreRulePageTest {
    @Test
    fun `subpages replace the overview and return to it`() {
        assertTrue(DirectCoreRulePage.OVERVIEW.showsOverview)
        assertNull(DirectCoreRulePage.OVERVIEW.back())
        for (page in DirectCoreRulePage.entries.filter { it != DirectCoreRulePage.OVERVIEW }) {
            assertFalse(page.showsOverview)
            assertEquals(DirectCoreRulePage.OVERVIEW, page.back())
        }
    }
}
