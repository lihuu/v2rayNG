package com.v2ray.ang.core

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectCoreExperimentalBackendTest {
    private class FakeRuntime(
        var startResult: Boolean = true,
        var stopResult: Boolean = true,
        var running: Boolean = false,
        var error: String = "",
        var throwOnStart: Boolean = false,
        var diagnosticsValue: String = "",
    ) : DirectCoreRuntime {
        var startCalls = 0
        var stopCalls = 0
        var lastConfig: String? = null
        var lastFd: Int? = null
        var diagnosticsCalls = mutableListOf<Boolean>()

        override fun startEngine(configJson: String, tunFd: Int): Boolean {
            startCalls++
            lastConfig = configJson
            lastFd = tunFd
            if (throwOnStart) throw IllegalStateException("synthetic failure")
            if (startResult) running = true
            return startResult
        }

        override fun stop(): Boolean {
            stopCalls++
            if (stopResult) running = false
            return stopResult
        }

        override fun isRunning(): Boolean = running

        override fun lastError(): String = error

        override fun setDiagnosticsEnabled(enabled: Boolean) {
            diagnosticsCalls.add(enabled)
        }

        override fun diagnostics(): String = diagnosticsValue
    }

    @AfterEach
    fun clearGate() {
        DirectCoreExperimentalGate.clear()
    }

    @Test
    fun gateIsExplicitProcessLocalAndScopedToSelectedGuid() {
        assertFalse(DirectCoreExperimentalGate.isOptedIn("guid-a"))
        DirectCoreExperimentalGate.optIn("guid-a")
        assertTrue(DirectCoreExperimentalGate.isOptedIn("guid-a"))
        assertFalse(DirectCoreExperimentalGate.isOptedIn("guid-b"))
        assertFalse(DirectCoreExperimentalGate.isOptedIn(null))
        assertEquals(DirectCoreGateMode.COMPAT_RULES, DirectCoreExperimentalGate.mode("guid-a"))
        assertFalse(DirectCoreExperimentalGate.isBlankRules("guid-a"))
        DirectCoreExperimentalGate.optIn("guid-a", DirectCoreGateMode.BLANK_RULES)
        assertEquals(DirectCoreGateMode.BLANK_RULES, DirectCoreExperimentalGate.mode("guid-a"))
        assertTrue(DirectCoreExperimentalGate.isBlankRules("guid-a"))
        assertEquals(null, DirectCoreExperimentalGate.mode("guid-b"))
        assertFalse(DirectCoreExperimentalGate.isBlankRules("guid-b"))
        DirectCoreExperimentalGate.clear()
        assertFalse(DirectCoreExperimentalGate.isOptedIn("guid-a"))
        assertEquals(null, DirectCoreExperimentalGate.mode("guid-a"))
    }

    @Test
    fun blankRulesModeIsExplicitAndNeverDerivedFromLegacyArmedFlag() {
        assertEquals(
            DirectCoreTestMode.BLANK_RULES,
            DirectCoreTestSelection.resolveTestMode(true, false, true, "guid-a"),
        )
        // The legacy armed flag alone must keep the preserved compat mode, never expand into
        // the independent blank-rules mode.
        assertEquals(
            DirectCoreTestMode.COMPAT_RULES,
            DirectCoreTestSelection.resolveTestMode(true, true, false, "guid-a"),
        )
        assertEquals(
            DirectCoreTestMode.BLANK_RULES,
            DirectCoreTestSelection.resolveTestMode(true, true, true, "guid-a"),
        )
        assertEquals(
            DirectCoreTestMode.OFF,
            DirectCoreTestSelection.resolveTestMode(true, false, false, "guid-a"),
        )
        assertEquals(
            DirectCoreTestMode.OFF,
            DirectCoreTestSelection.resolveTestMode(false, true, true, "guid-a"),
        )
        assertEquals(
            DirectCoreTestMode.OFF,
            DirectCoreTestSelection.resolveTestMode(true, true, true, "   "),
        )
        assertEquals(
            DirectCoreTestMode.OFF,
            DirectCoreTestSelection.resolveTestMode(true, true, true, null),
        )
    }


    @Test
    fun diagnosticsRequireAvailableTestPackageAndExplicitSelection() {
        assertFalse(DirectCoreTestSelection.resolveDiagnosticsEnabled(isAvailable = false, enabled = true))
        assertFalse(DirectCoreTestSelection.resolveDiagnosticsEnabled(isAvailable = true, enabled = false))
        assertTrue(DirectCoreTestSelection.resolveDiagnosticsEnabled(isAvailable = true, enabled = true))
    }

    @Test
    fun controllerForwardsDiagnosticsAndDisablesOnStopAndFailure() {
        val runtime = FakeRuntime(diagnosticsValue = "serve_tcp=1 proxy_tcp_dial_ok=2")
        val controller = DirectCoreBackendController(runtime)
        assertTrue(controller.start("{}", 3) is DirectCoreStartResult.Success)
        controller.setDiagnosticsEnabled(true)
        assertTrue(runtime.diagnosticsCalls.contains(true))
        assertEquals("serve_tcp=1 proxy_tcp_dial_ok=2", controller.diagnostics())
        assertTrue(controller.stop())
        assertEquals(false, runtime.diagnosticsCalls.last())
        assertTrue(controller.diagnostics().isEmpty())

        val failing = FakeRuntime(startResult = false, error = "synthetic")
        val failingController = DirectCoreBackendController(failing)
        failingController.setDiagnosticsEnabled(true)
        assertEquals(listOf(true), failing.diagnosticsCalls)
        failingController.start("{}", 4)
        assertEquals(false, failing.diagnosticsCalls.last())
    }

    @Test
    fun directTestSelectionRequiresExplicitTestPackageAndBuildFlag() {
        assertFalse(DirectCoreTestSelection.isDirectTestBuild(false, "com.v2ray.ang.directtest"))
        assertFalse(DirectCoreTestSelection.isDirectTestBuild(true, "com.v2ray.ang"))
        assertFalse(DirectCoreTestSelection.isDirectTestBuild(true, "com.v2ray.ang.fdroid"))
        assertFalse(DirectCoreTestSelection.isDirectTestBuild(true, "com.v2ray.ang.fdroid.policytest"))
        assertTrue(DirectCoreTestSelection.isDirectTestBuild(true, "com.v2ray.ang.directtest"))
    }

    @Test
    fun directTestOptInRequiresAvailableArmedAndNonBlankSelectedGuid() {
        assertEquals(
            "guid-a",
            DirectCoreTestSelection.resolveTestOptIn(true, true, " guid-a "),
        )
        assertEquals(null, DirectCoreTestSelection.resolveTestOptIn(false, true, "guid-a"))
        assertEquals(null, DirectCoreTestSelection.resolveTestOptIn(true, false, "guid-a"))
        assertEquals(null, DirectCoreTestSelection.resolveTestOptIn(true, true, null))
        assertEquals(null, DirectCoreTestSelection.resolveTestOptIn(true, true, "   "))
    }

    @Test
    fun normalBuildCannotArmServiceGateAndClearsStaleSelection() {
        DirectCoreExperimentalGate.optIn("guid-a")
        assertFalse(DirectCoreTestSelection.applyToServiceGate("guid-a"))
        assertFalse(DirectCoreExperimentalGate.isOptedIn("guid-a"))
    }

    @Test
    fun startFailureIsExplicitAndNeverLeavesActiveStateOrFallsBack() {
        val runtime = FakeRuntime(startResult = false, error = "invalid v2 configuration")
        val controller = DirectCoreBackendController(runtime)
        val result = controller.start("{\"synthetic\":true}", 42)
        assertTrue(result is DirectCoreStartResult.Failure)
        assertTrue((result as DirectCoreStartResult.Failure).message.contains("invalid v2 configuration"))
        assertFalse(controller.isActive())
        assertFalse(controller.isRunning())
        assertEquals(1, runtime.startCalls)
        assertEquals(42, runtime.lastFd)
    }

    @Test
    fun startedSessionStopsOnceAndRepeatedStopIsNoOp() {
        val runtime = FakeRuntime()
        val controller = DirectCoreBackendController(runtime)
        val started = controller.start("{\"synthetic\":true}", 7)
        assertTrue(started is DirectCoreStartResult.Success)
        assertTrue(controller.isActive())
        assertTrue(controller.isRunning())
        assertFalse(controller.start("{}", 7) is DirectCoreStartResult.Success)

        assertTrue(controller.stop())
        assertFalse(controller.isActive())
        assertFalse(controller.isRunning())
        assertEquals(1, runtime.stopCalls)
        assertTrue(controller.stop())
        assertEquals(1, runtime.stopCalls)
    }

    @Test
    fun runtimeExceptionOrLinkageFailureBecomesStableError() {
        val runtime = FakeRuntime(throwOnStart = true, error = "secret-like\nerror")
        val controller = DirectCoreBackendController(runtime)
        val result = controller.start("{}", 1)
        assertTrue(result is DirectCoreStartResult.Failure)
        val message = (result as DirectCoreStartResult.Failure).message
        assertTrue(message.startsWith("direct-core:"))
        assertFalse(message.contains('\n'))
        assertFalse(controller.isActive())
        assertFalse(controller.isRunning())
    }

    @Test
    fun startHandshakeWithoutRunningRuntimeIsRejectedAndCleanedUp() {
        val runtime = object : DirectCoreRuntime {
            var startCalls = 0
            var stopCalls = 0
            override fun startEngine(configJson: String, tunFd: Int): Boolean {
                startCalls++
                return true
            }

            override fun stop(): Boolean {
                stopCalls++
                return true
            }

            override fun isRunning(): Boolean = false

            override fun lastError(): String = ""
        }
        val controller = DirectCoreBackendController(runtime)
        val result = controller.start("{}", 11)
        assertTrue(result is DirectCoreStartResult.Failure)
        assertFalse(controller.isActive())
        assertEquals(1, runtime.startCalls)
        assertEquals(1, runtime.stopCalls)
    }

    @Test
    fun stopFailureStillClearsActiveStateForCleanup() {
        val runtime = FakeRuntime(stopResult = false)
        val controller = DirectCoreBackendController(runtime)
        assertTrue(controller.start("{}", 9) is DirectCoreStartResult.Success)
        assertFalse(controller.stop())
        assertFalse(controller.isActive())
        assertFalse(controller.isRunning())
        assertEquals(1, runtime.stopCalls)
    }
}
