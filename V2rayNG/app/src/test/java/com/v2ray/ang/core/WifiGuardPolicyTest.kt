package com.v2ray.ang.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class WifiGuardPolicyTest {

    @Test
    fun `normalizeSsid strips quotes and rejects unknown sentinel`() {
        assertEquals("Home-5G", WifiGuardPolicy.normalizeSsid("\"Home-5G\""))
        assertEquals("Office WiFi", WifiGuardPolicy.normalizeSsid("  \" Office WiFi \"  "))
        assertNull(WifiGuardPolicy.normalizeSsid("<unknown ssid>"))
        assertNull(WifiGuardPolicy.normalizeSsid("\"<unknown ssid>\""))
        assertNull(WifiGuardPolicy.normalizeSsid("   "))
        assertNull(WifiGuardPolicy.normalizeSsid(null))
    }

    @Test
    fun `parseSsidList splits deduplicates and preserves order`() {
        val parsed = WifiGuardPolicy.parseSsidList("\"Home-5G\", Office\nHome-5G; <unknown ssid>\nCafe")
        assertEquals(listOf("Home-5G", "Office", "Cafe"), parsed.toList())
        assertEquals("Home-5G\nOffice\nCafe", WifiGuardPolicy.formatSsidList(parsed))
    }

    @Test
    fun `evaluate returns DISARMED when disabled or manually stopped`() {
        assertEquals(
            WifiGuardDecision.DISARMED,
            WifiGuardPolicy.evaluate(false, true, setOf("Home"), true, "Home"),
        )
        assertEquals(
            WifiGuardDecision.DISARMED,
            WifiGuardPolicy.evaluate(true, false, setOf("Home"), false, null),
        )
    }

    @Test
    fun `evaluate pauses on trusted wifi and resumes when leaving`() {
        val ssids = setOf("Home-5G", "Home-2.4G")
        assertEquals(
            WifiGuardDecision.PAUSE_ON_WIFI,
            WifiGuardPolicy.evaluate(true, true, ssids, true, "\"Home-5G\""),
        )
        assertEquals(
            WifiGuardDecision.RUN_PROXY,
            WifiGuardPolicy.evaluate(true, true, ssids, true, "Starbucks"),
        )
        assertEquals(
            WifiGuardDecision.RUN_PROXY,
            WifiGuardPolicy.evaluate(true, true, ssids, false, null),
        )
    }

    @Test
    fun `evaluate holds state when wifi ssid cannot be read`() {
        assertEquals(
            WifiGuardDecision.HOLD_UNKNOWN_SSID,
            WifiGuardPolicy.evaluate(true, true, setOf("Home"), true, "<unknown ssid>"),
        )
        assertEquals(
            WifiGuardDecision.HOLD_UNKNOWN_SSID,
            WifiGuardPolicy.evaluate(true, true, setOf("Home"), true, null),
        )
    }
    @Test
    fun `homepage tap overrides paused wifi but running tap stops`() {
        assertEquals(WifiGuardButtonAction.FORCE_START,
            WifiGuardPolicy.buttonAction(isRunning = false, armed = true, paused = true))
        assertEquals(WifiGuardButtonAction.STOP,
            WifiGuardPolicy.buttonAction(isRunning = true, armed = true, paused = true))
        assertEquals(WifiGuardButtonAction.STOP,
            WifiGuardPolicy.buttonAction(isRunning = false, armed = true, paused = false))
        assertEquals(WifiGuardButtonAction.START,
            WifiGuardPolicy.buttonAction(isRunning = false, armed = false, paused = false))
    }

    @Test
    fun `manual override survives same wifi callbacks and expires on network change`() {
        val trusted = setOf("Home", "Office")
        var override: String? = "Home"
        override = WifiGuardPolicy.retainOverride(override, true, "Home")
        assertEquals("Home", override)
        assertEquals(WifiGuardDecision.RUN_PROXY,
            WifiGuardPolicy.evaluate(true, true, trusted, true, "Home", override))
        override = WifiGuardPolicy.retainOverride(override, true, null)
        assertEquals("Home", override)
        assertEquals(WifiGuardDecision.HOLD_UNKNOWN_SSID,
            WifiGuardPolicy.evaluate(true, true, trusted, true, null, override))
        assertNull(WifiGuardPolicy.retainOverride(override, true, "Office"))
        override = WifiGuardPolicy.retainOverride(override, false, null)
        assertNull(override)
        assertEquals(WifiGuardDecision.PAUSE_ON_WIFI,
            WifiGuardPolicy.evaluate(true, true, trusted, true, "Home", override))
        assertEquals(WifiGuardDecision.PAUSE_ON_WIFI,
            WifiGuardPolicy.evaluate(true, true, trusted, true, "Office", "Home"))
        assertEquals(WifiGuardDecision.DISARMED,
            WifiGuardPolicy.evaluate(true, false, trusted, true, "Home", "Home"))
    }
}
