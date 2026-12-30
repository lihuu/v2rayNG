package com.v2ray.ang.core

import com.v2ray.ang.BuildConfig
import com.v2ray.ang.directcore.DirectCore
import com.v2ray.ang.dto.entities.ProfileItem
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
    BLANK_RULES,
    RULE_TEXT,
}

internal object DirectCoreExperimentalGate {
    private data class State(val guid: String, val mode: DirectCoreGateMode)

    private val state = AtomicReference<State?>(null)

    fun optIn(guid: String, mode: DirectCoreGateMode = DirectCoreGateMode.BLANK_RULES) {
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
    BLANK_RULES,
    RULE_TEXT,
}

internal object DirectCoreTestSelection {
    const val DIRECT_TEST_PACKAGE = "com.v2ray.ang.directtest"
    private const val PREF_BLANK_RULES = "pref_direct_core_test_blank_rules"
    private const val PREF_DIAGNOSTICS = "pref_direct_core_test_diagnostics"

    fun isDirectTestBuild(buildFlag: Boolean, applicationId: String): Boolean =
        buildFlag && applicationId == DIRECT_TEST_PACKAGE

    fun isAvailable(): Boolean =
        isDirectTestBuild(BuildConfig.DIRECT_CORE_TEST_BUILD, BuildConfig.APPLICATION_ID)

    /**
     * The independent blank-rules mode has its own explicitly confirmed switch. The legacy
     * compat-rules armed flag is intentionally ignored: directtest never falls back to it.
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
        independentEnabled: Boolean,
        selectedGuid: String?,
    ): String? {
        if (!isAvailable || !independentEnabled) return null
        return selectedGuid?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun resolveTestMode(
        isAvailable: Boolean,
        blankRulesEnabled: Boolean,
        selectedGuid: String?,
        hasRuleCandidate: Boolean = false,
    ): DirectCoreTestMode {
        if (!isAvailable) return DirectCoreTestMode.OFF
        if (blankRulesEnabled) {
            val guid = selectedGuid?.trim().orEmpty()
            if (guid.isEmpty()) return DirectCoreTestMode.OFF
            return DirectCoreTestMode.BLANK_RULES
        }
        if (hasRuleCandidate) return DirectCoreTestMode.RULE_TEXT
        return DirectCoreTestMode.OFF
    }

    fun applyToServiceGate(selectedGuid: String?, hasRuleCandidate: Boolean = false): Boolean {
        val mode = resolveTestMode(
            isAvailable = isAvailable(),
            blankRulesEnabled = isBlankRulesEnabled(),
            selectedGuid = selectedGuid,
            hasRuleCandidate = hasRuleCandidate,
        )
        val guid = selectedGuid?.trim().orEmpty()
        return when (mode) {
            DirectCoreTestMode.OFF -> {
                DirectCoreExperimentalGate.clear()
                false
            }

            DirectCoreTestMode.BLANK_RULES -> {
                DirectCoreExperimentalGate.optIn(guid, DirectCoreGateMode.BLANK_RULES)
                true
            }

            DirectCoreTestMode.RULE_TEXT -> {
                DirectCoreExperimentalGate.optIn(
                    guid.ifEmpty { "rule-snapshot" },
                    DirectCoreGateMode.RULE_TEXT,
                )
                true
            }
        }
    }

    fun clearServiceGate() {
        DirectCoreExperimentalGate.clear()
    }
}

internal data class DirectCoreSessionSnapshot(
    val guid: String,
    val profile: ProfileItem,
    val mode: DirectCoreGateMode,
    val mtu: Int,
    val dnsUpstream: String,
    val version: Long,
    val ruleSnapshot: DirectCoreRuleSnapshot? = null,
    val boundProfiles: Map<String, ProfileItem> = emptyMap(),
    // In-memory, immutable materialization manifest for this first activation only.
    val preparedRuleSetFiles: List<DirectCoreRuleSetFile>? = null,
)

internal interface DirectCoreRuntime {
    fun startEngine(configJson: String, tunFd: Int): Boolean

    fun stop(): Boolean

    fun prepareReload(enabled: Boolean): Boolean = true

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

    override fun prepareReload(enabled: Boolean): Boolean = try {
        DirectCore.prepareReload(enabled)
    } catch (_: LinkageError) {
        false
    } catch (_: RuntimeException) {
        false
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
        if (runtimeRunning()) {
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
        if (!runtimeRunning()) {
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
        if (!active && !runtimeRunning()) return true
        val stopped = try {
            runtime.stop()
        } catch (_: Exception) {
            false
        } catch (_: LinkageError) {
            false
        }
        val stillRunning = runtimeRunning()
        diagnosticsRequested = false
        runtime.setDiagnosticsEnabled(false)
        active = false
        stopped && !stillRunning
    }

    fun prepareReload(enabled: Boolean): Boolean = synchronized(lock) {
        try { runtime.prepareReload(enabled) } catch (_: Exception) { false } catch (_: LinkageError) { false }
    }

    fun isActive(): Boolean = synchronized(lock) { active }

    fun isRunning(): Boolean = synchronized(lock) { active && runtimeRunning() }

    internal fun isNativeRunning(): Boolean = synchronized(lock) { runtimeRunning() }

    private fun runtimeRunning(): Boolean = try {
        runtime.isRunning()
    } catch (_: Exception) {
        false
    } catch (_: LinkageError) {
        false
    }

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

/**
 * Owns one independent directtest session. The session snapshot is captured once at start and
 * reused for reloads/retries so later selection or settings changes cannot drift into legacy rules.
 */
internal class DirectCoreIndependentController(
    private val backend: DirectCoreBackendController,
) {
    private val lock = Any()
    private var activeSnapshot: DirectCoreSessionSnapshot? = null

    fun activeSnapshot(): DirectCoreSessionSnapshot? = synchronized(lock) { activeSnapshot }

    fun isOwned(): Boolean = synchronized(lock) {
        activeSnapshot != null || backend.isActive() || backend.isNativeRunning()
    }

    fun isRunning(): Boolean = synchronized(lock) { backend.isRunning() }

    fun isActive(): Boolean = synchronized(lock) { backend.isActive() }

    fun diagnostics(): String = synchronized(lock) {
        if (activeSnapshot == null) "" else backend.diagnostics()
    }

    fun start(
        snapshot: DirectCoreSessionSnapshot,
        tunFd: Int,
        diagnosticsEnabled: Boolean,
        buildConfig: (DirectCoreSessionSnapshot) -> DirectCoreProfileMapper.Result,
    ): DirectCoreStartResult = synchronized(lock) {
        if (snapshot.mode != DirectCoreGateMode.BLANK_RULES &&
            snapshot.mode != DirectCoreGateMode.RULE_TEXT
        ) {
            return DirectCoreStartResult.Failure("direct-core: independent test mode is required")
        }
        if (activeSnapshot != null || backend.isActive() || backend.isNativeRunning()) {
            return DirectCoreStartResult.Failure("direct-core: session already active")
        }
        if (tunFd < 0) return DirectCoreStartResult.Failure("direct-core: invalid TUN descriptor")
        val built = try {
            buildConfig(snapshot)
        } catch (_: Exception) {
            DirectCoreProfileMapper.failure("direct-core: configuration failed")
        } catch (_: LinkageError) {
            DirectCoreProfileMapper.failure("direct-core: configuration failed")
        }
        val json = when (built) {
            is DirectCoreProfileMapper.Result.Success -> built.json
            is DirectCoreProfileMapper.Result.Failure -> return DirectCoreStartResult.Failure(built.message)
        }
        backend.setDiagnosticsEnabled(diagnosticsEnabled)
        val result = backend.start(json, tunFd)
        if (result is DirectCoreStartResult.Failure) return result
        activeSnapshot = snapshot
        DirectCoreStartResult.Success()
    }

    fun reload(
        tunFd: Int,
        diagnosticsEnabled: Boolean,
        buildConfig: (DirectCoreSessionSnapshot) -> DirectCoreProfileMapper.Result,
    ): DirectCoreStartResult = synchronized(lock) {
        val snapshot = activeSnapshot
            ?: return DirectCoreStartResult.Failure("direct-core: no active independent session")
        if (snapshot.mode != DirectCoreGateMode.BLANK_RULES &&
            snapshot.mode != DirectCoreGateMode.RULE_TEXT
        ) {
            return DirectCoreStartResult.Failure("direct-core: independent test mode is required")
        }
        if (tunFd < 0) return DirectCoreStartResult.Failure("direct-core: invalid TUN descriptor")
        // Build the candidate before stopping the active engine so a validation failure leaves it up.
        val built = try {
            buildConfig(snapshot)
        } catch (_: Exception) {
            DirectCoreProfileMapper.failure("direct-core: configuration failed")
        } catch (_: LinkageError) {
            DirectCoreProfileMapper.failure("direct-core: configuration failed")
        }
        val json = when (built) {
            is DirectCoreProfileMapper.Result.Success -> built.json
            is DirectCoreProfileMapper.Result.Failure -> return DirectCoreStartResult.Failure(built.message)
        }
        if (!backend.prepareReload(true)) {
            return DirectCoreStartResult.Failure("direct-core: cannot preserve FakeIP during reload")
        }
        try {
            if (!backend.stop()) {
                return DirectCoreStartResult.Failure("direct-core: stop failed during reload")
            }
            backend.setDiagnosticsEnabled(diagnosticsEnabled)
            val result = backend.start(json, tunFd)
            if (result is DirectCoreStartResult.Failure) {
                activeSnapshot = null
                return result
            }
            DirectCoreStartResult.Success()
        } finally {
            // A failed stop/start must never leave a handover for a later manual session.
            backend.prepareReload(false)
        }
    }

    fun stop(): Boolean = synchronized(lock) {
        if (activeSnapshot == null && !backend.isActive() && !backend.isNativeRunning()) return true
        val stopped = backend.stop()
        if (stopped) activeSnapshot = null
        stopped
    }
}
