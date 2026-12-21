package com.v2ray.ang.core

import com.v2ray.ang.BuildConfig
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LegacyCoreIsolationTest {
    @Test
    fun directBuildHasNoLegacyControllerOrNativeOperations() {
        assertEquals(!BuildConfig.DIRECT_CORE_TEST_BUILD, CoreNativeManager.supportsLegacyRuntime)
        if (BuildConfig.DIRECT_CORE_TEST_BUILD) {
            assertEquals("Direct Core (Go)", CoreNativeManager.getLibVersion())
            assertEquals(-1L, CoreNativeManager.measureOutboundDelay("unused", "unused"))
            assertNull(CoreNativeManager.fetchTlsCertSha256("unused"))
            assertNull(CoreNativeManager.fetchQuicCertSha256("unused"))
            assertThrows(IllegalStateException::class.java) {
                CoreNativeManager.newCoreController(object : LegacyCoreCallback {
                    override fun startup() = 0L
                    override fun shutdown() = 0L
                    override fun onEmitStatus(status: Long, message: String?) = 0L
                })
            }
        }
    }

    @Test
    fun onlySupportedDelayChecksMayRun() {
        assertFalse(supportsNodeDelayTest(false, false))
        assertTrue(supportsNodeDelayTest(false, true))
        assertTrue(supportsNodeDelayTest(true, false))
        assertTrue(supportsNodeDelayTest(true, true))
    }
}
