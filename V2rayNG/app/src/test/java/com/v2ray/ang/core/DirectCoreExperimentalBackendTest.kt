package com.v2ray.ang.core

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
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
        val reloadCalls = mutableListOf<Boolean>()
        val lifecycle = mutableListOf<String>()

        override fun startEngine(configJson: String, tunFd: Int): Boolean {
            startCalls++
            lifecycle.add("start")
            lastConfig = configJson
            lastFd = tunFd
            if (throwOnStart) throw IllegalStateException("synthetic failure")
            if (startResult) running = true
            return startResult
        }

        override fun stop(): Boolean {
            stopCalls++
            lifecycle.add("stop")
            if (stopResult) running = false
            return stopResult
        }

        override fun prepareReload(enabled: Boolean): Boolean {
            reloadCalls.add(enabled)
            lifecycle.add("reload:$enabled")
            return true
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
        assertEquals(DirectCoreGateMode.BLANK_RULES, DirectCoreExperimentalGate.mode("guid-a"))
        assertTrue(DirectCoreExperimentalGate.isBlankRules("guid-a"))
        assertEquals(null, DirectCoreExperimentalGate.mode("guid-b"))
        assertFalse(DirectCoreExperimentalGate.isBlankRules("guid-b"))
        DirectCoreExperimentalGate.clear()
        assertFalse(DirectCoreExperimentalGate.isOptedIn("guid-a"))
        assertEquals(null, DirectCoreExperimentalGate.mode("guid-a"))
    }

    @Test
    fun independentModeSelectionNeverFallsBackToLegacyCompat() {
        assertEquals(
            DirectCoreTestMode.BLANK_RULES,
            DirectCoreTestSelection.resolveTestMode(true, true, "guid-a"),
        )
        assertEquals(
            DirectCoreTestMode.OFF,
            DirectCoreTestSelection.resolveTestMode(true, false, "guid-a"),
        )
        assertEquals(
            DirectCoreTestMode.OFF,
            DirectCoreTestSelection.resolveTestMode(false, true, "guid-a"),
        )
        assertEquals(
            DirectCoreTestMode.OFF,
            DirectCoreTestSelection.resolveTestMode(true, true, "   "),
        )
        assertEquals(
            DirectCoreTestMode.OFF,
            DirectCoreTestSelection.resolveTestMode(true, true, null),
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
    fun directTestOptInRequiresAvailableEnabledAndNonBlankSelectedGuid() {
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

    private fun profile(remarks: String = "synthetic-node") =
        ProfileItem.create(EConfigType.VLESS).apply {
            this.remarks = remarks
            this.server = "192.0.2.5"
            serverPort = "443"
            password = "00000000-0000-4000-8000-000000000001"
            method = "none"
            security = AppConfig.REALITY
            network = "tcp"
            headerType = "none"
            sni = "www.example.org"
            publicKey = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"
            shortId = "0123456789abcdef"
            fingerPrint = "chrome"
            flow = "xtls-rprx-vision"
        }

    private fun snapshot(
        guid: String = "guid-a",
        version: Long = 1L,
        remarks: String = "synthetic-node",
    ) = DirectCoreSessionSnapshot(
        guid = guid,
        profile = profile(remarks),
        mode = DirectCoreGateMode.BLANK_RULES,
        mtu = 1500,
        dnsUpstream = "192.0.2.53:53",
        version = version,
    )

    @Test
    fun independentControllerColdStartUsesSnapshotAndRejectsDuplicateStart() {
        val runtime = FakeRuntime(diagnosticsValue = "serve_tcp=1")
        val controller = DirectCoreIndependentController(DirectCoreBackendController(runtime))
        val first = snapshot("guid-a", 7L, "node-a")
        var built: DirectCoreSessionSnapshot? = null
        val result = controller.start(first, 21, true) { active ->
            built = active
            DirectCoreProfileMapper.Result.Success("{\"synthetic\":true}")
        }
        assertTrue(result is DirectCoreStartResult.Success)
        assertEquals(first, built)
        assertEquals(1, runtime.startCalls)
        assertEquals(21, runtime.lastFd)
        assertEquals("{\"synthetic\":true}", runtime.lastConfig)
        assertEquals(listOf(true), runtime.diagnosticsCalls)
        assertTrue(controller.isRunning())
        assertTrue(controller.isOwned())
        assertEquals(first, controller.activeSnapshot())

        val duplicate = controller.start(snapshot("guid-b", 8L, "node-b"), 22, false) {
            throw AssertionError("duplicate start must not build a new config")
        }
        assertTrue(duplicate is DirectCoreStartResult.Failure)
        assertEquals(1, runtime.startCalls)
        assertEquals(21, runtime.lastFd)
        assertEquals(first, controller.activeSnapshot())
    }

    @Test
    fun independentControllerReloadKeepsOriginalSnapshotVersionAndGuid() {
        val runtime = FakeRuntime()
        val controller = DirectCoreIndependentController(DirectCoreBackendController(runtime))
        val original = snapshot("guid-a", 42L, "node-a")
        assertTrue(
            controller.start(original, 31, true) {
                DirectCoreProfileMapper.Result.Success("{}")
            } is DirectCoreStartResult.Success
        )
        // A later selected GUID/mode change is represented by a different candidate; reload must
        // still rebuild from the active snapshot and never touch the candidate.
        val candidateAfterSelectionChange = snapshot("guid-b", 43L, "node-b")
        val rebuilt = mutableListOf<DirectCoreSessionSnapshot>()
        val reloaded = controller.reload(31, true) { active ->
            rebuilt.add(active)
            DirectCoreProfileMapper.Result.Success("{\"reload\":true}")
        }
        assertTrue(reloaded is DirectCoreStartResult.Success)
        assertEquals(listOf(original), rebuilt)
        assertEquals(2, runtime.startCalls)
        assertEquals(1, runtime.stopCalls)
        assertEquals("{\"reload\":true}", runtime.lastConfig)
        assertEquals(31, runtime.lastFd)
        assertEquals(original, controller.activeSnapshot())
        assertTrue(controller.activeSnapshot() != candidateAfterSelectionChange)
        assertEquals(listOf("start", "reload:true", "stop", "start", "reload:false"), runtime.lifecycle)
        assertTrue(controller.stop())
        assertEquals(listOf(true, false), runtime.reloadCalls)
    }

    @Test
    fun independentControllerReloadBuildFailureLeavesActiveEngineRunning() {
        val runtime = FakeRuntime()
        val controller = DirectCoreIndependentController(DirectCoreBackendController(runtime))
        val original = snapshot("guid-a", 5L)
        assertTrue(controller.start(original, 51, false) {
            DirectCoreProfileMapper.Result.Success("{}")
        } is DirectCoreStartResult.Success)
        val reloaded = controller.reload(51, false) {
            DirectCoreProfileMapper.failure("direct-core: mtu out of range")
        }
        assertTrue(reloaded is DirectCoreStartResult.Failure)
        assertTrue((reloaded as DirectCoreStartResult.Failure).message.contains("mtu out of range"))
        assertEquals(0, runtime.stopCalls)
        assertEquals(1, runtime.startCalls)
        assertEquals(51, runtime.lastFd)
        assertTrue(runtime.reloadCalls.isEmpty())
        assertTrue(controller.isRunning())
        assertEquals(original, controller.activeSnapshot())
    }

    @Test
    fun independentControllerReloadStopFailureDoesNotStartNewEngineAndRetainsSnapshot() {
        val runtime = FakeRuntime(stopResult = false)
        val controller = DirectCoreIndependentController(DirectCoreBackendController(runtime))
        val original = snapshot("guid-a", 6L)
        assertTrue(controller.start(original, 61, false) {
            DirectCoreProfileMapper.Result.Success("{}")
        } is DirectCoreStartResult.Success)
        val reloaded = controller.reload(61, false) {
            DirectCoreProfileMapper.Result.Success("{\"new\":true}")
        }
        assertTrue(reloaded is DirectCoreStartResult.Failure)
        assertTrue((reloaded as DirectCoreStartResult.Failure).message.contains("stop failed"))
        assertEquals(1, runtime.stopCalls)
        assertEquals(1, runtime.startCalls)
        assertEquals(listOf(true, false), runtime.reloadCalls)
        assertEquals(original, controller.activeSnapshot())
        assertTrue(controller.isOwned())
        assertTrue(runtime.running)

        runtime.stopResult = true
        assertTrue(controller.stop())
        assertEquals(2, runtime.stopCalls)
        assertEquals(null, controller.activeSnapshot())
        assertFalse(controller.isOwned())
    }

    @Test
    fun independentControllerStopFailureRetainsSnapshotForRetryWithoutSuccess() {
        val runtime = FakeRuntime(stopResult = false)
        val controller = DirectCoreIndependentController(DirectCoreBackendController(runtime))
        val original = snapshot("guid-a", 9L)
        assertTrue(controller.start(original, 71, false) {
            DirectCoreProfileMapper.Result.Success("{}")
        } is DirectCoreStartResult.Success)
        assertFalse(controller.stop())
        assertEquals(1, runtime.stopCalls)
        assertTrue(controller.isOwned())
        assertEquals(original, controller.activeSnapshot())
        assertTrue(runtime.running)

        runtime.stopResult = true
        assertTrue(controller.stop())
        assertEquals(2, runtime.stopCalls)
        assertFalse(controller.isOwned())
        assertEquals(null, controller.activeSnapshot())
        assertTrue(controller.stop())
        assertEquals(2, runtime.stopCalls)
    }

    @Test
    fun independentControllerBuildAndStartExceptionsAreExplicitAndNeverActive() {
        val runtime = FakeRuntime(throwOnStart = true, error = "secret-like\nerror")
        val controller = DirectCoreIndependentController(DirectCoreBackendController(runtime))
        val original = snapshot("guid-a", 3L)

        val invalidFd = controller.start(original, -1, false) {
            throw AssertionError("invalid fd must fail before build")
        }
        assertTrue(invalidFd is DirectCoreStartResult.Failure)
        assertFalse(controller.isOwned())

        val buildFailure = controller.start(original, 81, false) {
            throw IllegalStateException("private-node")
        }
        assertTrue(buildFailure is DirectCoreStartResult.Failure)
        assertEquals("direct-core: configuration failed", (buildFailure as DirectCoreStartResult.Failure).message)
        assertFalse(controller.isOwned())
        assertEquals(0, runtime.startCalls)

        val startFailure = controller.start(original, 81, true) {
            DirectCoreProfileMapper.Result.Success("{}")
        }
        assertTrue(startFailure is DirectCoreStartResult.Failure)
        val message = (startFailure as DirectCoreStartResult.Failure).message
        assertTrue(message.contains("secret-like"), message)
        assertFalse(message.contains('\n'))
        assertFalse(controller.isOwned())
        assertFalse(controller.isRunning())
        assertEquals(1, runtime.startCalls)
    }
}
