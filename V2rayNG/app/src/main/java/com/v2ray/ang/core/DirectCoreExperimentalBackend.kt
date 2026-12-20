package com.v2ray.ang.core

import com.v2ray.ang.BuildConfig
import com.v2ray.ang.directcore.DirectCore
import com.v2ray.ang.handler.MmkvManager
import java.util.concurrent.atomic.AtomicReference

/**
 * Process-local opt-in marker for the direct-core experimental backend.
 *
 * The marker is intentionally not persisted, not sent through Intent/IPC payloads and not part
 * of any public contract or UI state. A daemon-side caller must call [optIn] explicitly for the
 * selected profile GUID. Reevaluate this gate once direct-core has Android device lifecycle
 * verification and a stable, explicit user-facing selection path.
 */
internal enum class DirectCoreGateMode {
    COMPAT_RULES,
    BLANK_RULES,
}

internal object DirectCoreExperimentalGate {
    private data class State(val guid: String, val mode: DirectCoreGateMode)

    private val state = AtomicReference<State?>(null)

    fun optIn(guid: String, mode: DirectCoreGateMode = DirectCoreGateMode.COMPAT_RULES) {
        require(guid.isNotBlank()) { "profile guid is required" }
        state.set(State(guid.trim(), mode))
    }

    fun clear() {
        state.set(null)
    }

    fun isOptedIn(guid: String?): Boolean {
        val selected = guid?.trim().orEmpty()
        val current = state.get() ?: return false
        return selected.isNotEmpty() && current.guid == selected
    }

    fun mode(guid: String?): DirectCoreGateMode? {
        val selected = guid?.trim().orEmpty()
        val current = state.get() ?: return null
        return if (selected.isNotEmpty() && current.guid == selected) current.mode else null
    }

    fun isBlankRules(guid: String?): Boolean = mode(guid) == DirectCoreGateMode.BLANK_RULES
}

internal enum class DirectCoreTestMode {
    OFF,
    COMPAT_RULES,
    BLANK_RULES,
}

internal object DirectCoreTestSelection {
    const val DIRECT_TEST_PACKAGE = "com.v2ray.ang.directtest"
    private const val PREF_ARMED = "pref_direct_core_test_armed"
    private const val PREF_BLANK_RULES = "pref_direct_core_test_blank_rules"
    private const val PREF_DIAGNOSTICS = "pref_direct_core_test_diagnostics"

    fun isDirectTestBuild(buildFlag: Boolean, applicationId: String): Boolean =
        buildFlag && applicationId == DIRECT_TEST_PACKAGE

    fun isAvailable(): Boolean =
        isDirectTestBuild(BuildConfig.DIRECT_CORE_TEST_BUILD, BuildConfig.APPLICATION_ID)

    fun isArmed(): Boolean {
        if (!isAvailable()) return false
        return try {
            MmkvManager.decodeSettingsBool(PREF_ARMED, false)
        } catch (_: RuntimeException) {
            // Fail closed: an unavailable settings store must never arm the test gate.
            false
        }
    }

    fun setArmed(armed: Boolean) {
        if (!isAvailable()) return
        MmkvManager.encodeSettings(PREF_ARMED, armed)
    }

    /**
     * The independent blank-rules mode has its own explicitly confirmed switch. It must never be
     * derived from the legacy compat-mode armed flag.
     */
    fun isBlankRulesEnabled(): Boolean {
        if (!isAvailable()) return false
        return try {
            MmkvManager.decodeSettingsBool(PREF_BLANK_RULES, false)
        } catch (_: RuntimeException) {
            false
        }
    }

    fun setBlankRulesEnabled(enabled: Boolean) {
        if (!isAvailable()) return
        MmkvManager.encodeSettings(PREF_BLANK_RULES, enabled)
    }

    /**
     * Privacy-safe aggregate diagnostics are available only in the standalone debug package and
     * default to off. Nothing is logged unless this explicit test setting is enabled.
     */
    fun isDiagnosticsEnabled(): Boolean {
        if (!isAvailable()) return false
        return try {
            MmkvManager.decodeSettingsBool(PREF_DIAGNOSTICS, false)
        } catch (_: RuntimeException) {
            false
        }
    }

    fun setDiagnosticsEnabled(enabled: Boolean) {
        if (!isAvailable()) return
        MmkvManager.encodeSettings(PREF_DIAGNOSTICS, enabled)
    }

    fun resolveDiagnosticsEnabled(isAvailable: Boolean, enabled: Boolean): Boolean =
        isAvailable && enabled

    fun resolveTestOptIn(
        isAvailable: Boolean,
        armed: Boolean,
        selectedGuid: String?,
    ): String? {
        if (!isAvailable || !armed) return null
        return selectedGuid?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun resolveTestMode(
        isAvailable: Boolean,
        legacyArmed: Boolean,
        blankRulesEnabled: Boolean,
        selectedGuid: String?,
    ): DirectCoreTestMode {
        if (!isAvailable) return DirectCoreTestMode.OFF
        val guid = selectedGuid?.trim().orEmpty()
        if (guid.isEmpty()) return DirectCoreTestMode.OFF
        return when {
            blankRulesEnabled -> DirectCoreTestMode.BLANK_RULES
            legacyArmed -> DirectCoreTestMode.COMPAT_RULES
            else -> DirectCoreTestMode.OFF
        }
    }

    fun applyToServiceGate(selectedGuid: String?): Boolean {
        val mode = resolveTestMode(
            isAvailable = isAvailable(),
            legacyArmed = isArmed(),
            blankRulesEnabled = isBlankRulesEnabled(),
            selectedGuid = selectedGuid,
        )
        val guid = selectedGuid?.trim().orEmpty()
        return when (mode) {
            DirectCoreTestMode.OFF -> {
                DirectCoreExperimentalGate.clear()
                false
            }

            DirectCoreTestMode.COMPAT_RULES -> {
                DirectCoreExperimentalGate.optIn(guid, DirectCoreGateMode.COMPAT_RULES)
                true
            }

            DirectCoreTestMode.BLANK_RULES -> {
                DirectCoreExperimentalGate.optIn(guid, DirectCoreGateMode.BLANK_RULES)
                true
            }
        }
    }

    fun clearServiceGate() {
        DirectCoreExperimentalGate.clear()
    }
}

internal interface DirectCoreRuntime {
    fun startEngine(configJson: String, tunFd: Int): Boolean

    fun stop(): Boolean

    fun isRunning(): Boolean

    fun lastError(): String

    fun setDiagnosticsEnabled(enabled: Boolean) {}

    fun diagnostics(): String = ""
}

/**
 * JNI adapter for the prebuilt direct-engine AAR. Config JSON is passed straight to native code
 * and is never logged here.
 */
internal object AndroidDirectCoreRuntime : DirectCoreRuntime {
    @Volatile
    private var linkError: String? = null

    override fun startEngine(configJson: String, tunFd: Int): Boolean {
        return try {
            DirectCore.startEngine(configJson, tunFd)
        } catch (_: LinkageError) {
            linkError = "direct-core native library unavailable"
            false
        } catch (_: RuntimeException) {
            linkError = "direct-core native call failed"
            false
        }
    }

    override fun stop(): Boolean {
        return try {
            val stopped = DirectCore.stop()
            if (stopped) linkError = null
            stopped
        } catch (_: LinkageError) {
            linkError = "direct-core native library unavailable"
            false
        } catch (_: RuntimeException) {
            linkError = "direct-core native call failed"
            false
        }
    }

    override fun isRunning(): Boolean {
        return try {
            DirectCore.isRunning()
        } catch (_: LinkageError) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    override fun lastError(): String {
        linkError?.let { return it }
        return try {
            DirectCore.getLastError().orEmpty()
        } catch (_: LinkageError) {
            "direct-core native library unavailable"
        } catch (_: RuntimeException) {
            "direct-core native call failed"
        }
    }

    override fun setDiagnosticsEnabled(enabled: Boolean) {
        try {
            DirectCore.setDiagnosticsEnabled(enabled)
        } catch (_: LinkageError) {
            // Missing native diagnostics support leaves diagnostics disabled.
        } catch (_: RuntimeException) {
            // Diagnostics must never affect start/stop behavior.
        }
    }

    override fun diagnostics(): String {
        return try {
            DirectCore.getDiagnostics().orEmpty()
        } catch (_: LinkageError) {
            ""
        } catch (_: RuntimeException) {
            ""
        }
    }
}

internal sealed interface DirectCoreStartResult {
    data class Success(val message: String = "") : DirectCoreStartResult
    data class Failure(val message: String) : DirectCoreStartResult
}

/**
 * Owns one optional direct-core session. The caller supplies the TUN descriptor and owns its
 * lifetime; this controller never closes it. Start/stop are serialized and never fall back.
 */
internal class DirectCoreBackendController(
    private val runtime: DirectCoreRuntime,
) {
    private val lock = Any()
    private var active = false
    private var diagnosticsRequested = false

    fun start(configJson: String, tunFd: Int): DirectCoreStartResult = synchronized(lock) {
        if (active) return DirectCoreStartResult.Failure("direct-core: backend already active")
        if (runtime.isRunning()) {
            return DirectCoreStartResult.Failure("direct-core: native engine already running")
        }
        if (tunFd < 0) return DirectCoreStartResult.Failure("direct-core: invalid TUN descriptor")
        if (configJson.isBlank()) return DirectCoreStartResult.Failure("direct-core: empty configuration")

        val started = try {
            runtime.startEngine(configJson, tunFd)
        } catch (_: Exception) {
            false
        } catch (_: LinkageError) {
            false
        }
        if (!started) {
            diagnosticsRequested = false
            runtime.setDiagnosticsEnabled(false)
            return DirectCoreStartResult.Failure(formatStartError(runtime.lastError()))
        }
        if (!runtime.isRunning()) {
            try {
                runtime.stop()
            } catch (_: Exception) {
                // Best-effort cleanup for an engine that failed its startup handshake.
            }
            diagnosticsRequested = false
            runtime.setDiagnosticsEnabled(false)
            return DirectCoreStartResult.Failure("direct-core: start failed")
        }
        active = true
        DirectCoreStartResult.Success()
    }

    fun stop(): Boolean = synchronized(lock) {
        if (!active) return true
        val stopped = try {
            runtime.stop()
        } catch (_: Exception) {
            false
        } catch (_: LinkageError) {
            false
        }
        diagnosticsRequested = false
        runtime.setDiagnosticsEnabled(false)
        active = false
        stopped
    }

    fun isActive(): Boolean = synchronized(lock) { active }

    fun isRunning(): Boolean = synchronized(lock) { active && runtime.isRunning() }

    fun setDiagnosticsEnabled(enabled: Boolean) = synchronized(lock) {
        diagnosticsRequested = enabled
        runtime.setDiagnosticsEnabled(enabled)
    }

    fun diagnostics(): String = synchronized(lock) {
        if (!active) "" else runtime.diagnostics()
    }

    private fun formatStartError(raw: String): String {
        val cleaned = raw
            .filter { it >= ' ' && it != '\u007f' }
            .trim()
            .take(160)
        return if (cleaned.isEmpty()) "direct-core: start failed" else "direct-core: $cleaned"
    }
}
