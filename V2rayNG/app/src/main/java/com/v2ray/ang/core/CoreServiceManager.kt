package com.v2ray.ang.core

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.contracts.IDialerService
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.OutboundTrafficStat
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.BrowserDialerMode
import com.v2ray.ang.extension.delay
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.NotificationManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.service.DialerNativeService
import com.v2ray.ang.service.DialerWebviewService
import com.v2ray.ang.service.NetworkMonitor
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.SoftReference
import java.net.InetSocketAddress
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

object CoreServiceManager {

    // Legacy Xray controller is created only when a legacy path is actually used. The
    // independent directtest package must never initialize the old native runtime.
    private val coreController: LegacyCoreController by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CoreNativeManager.newCoreController(CoreCallback())
    }
    private val mMsgReceive = ReceiveMessageHandler()
    private var currentConfig: ProfileItem? = null
    private var processFinder: XrayProcessFinder? = null
    private var browserDialer: IDialerService? = null
    private var networkMonitor: NetworkMonitor? = null
    private val connectionTestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var isReloading = false

    /** Tun descriptor the core was started with, null in the proxy only and root run modes. */
    private var currentVpnInterface: ParcelFileDescriptor? = null

    private val directCoreController = DirectCoreBackendController(AndroidDirectCoreRuntime)
    private val directIndependentController = DirectCoreIndependentController(directCoreController)
    private val directSnapshotVersion = AtomicLong(0L)
    private val directCoreExecutorLock = Any()
    private var directCoreExecutor: ExecutorService? = null

    internal const val DIRECT_CORE_OP_TIMEOUT_MS = 10_000L
    internal const val DIRECT_CORE_DIAGNOSTICS_INTERVAL_MS = 5_000L

    var serviceControl: SoftReference<ServiceControl>? = null
        set(value) {
            field = value
            if (DirectCoreTestSelection.isAvailable()) {
                // Independent test package: legacy JNI environment and process finder stay unused.
                return
            }
            val service = value?.get()?.getService()
            CoreNativeManager.initCoreEnv(service)
            if (service != null && processFinder == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val finder = XrayProcessFinder(service)
                processFinder = finder
                coreController.registerProcessFinder(finder)
            }
        }

    /**
     * Checks if the V2Ray service is running.
     * @return True if the service is running, false otherwise.
     */
    fun isRunning(): Boolean {
        if (DirectCoreTestSelection.isAvailable()) return directIndependentController.isRunning()
        if (directCoreController.isActive()) return directCoreController.isRunning()
        return coreController.isRunning
    }

    internal fun nextDirectSnapshotVersion(): Long = directSnapshotVersion.incrementAndGet()

    internal fun isDirectCoreExperimentalOptedIn(guid: String? = MmkvManager.getSelectServer()): Boolean =
        DirectCoreExperimentalGate.isOptedIn(guid)

    internal fun isDirectCoreExperimentalActive(): Boolean = directCoreController.isActive()

    internal fun stopDirectCoreBackend(): Boolean {
        if (!directCoreController.isActive() && !directCoreController.isNativeRunning()) return true
        return try {
            runDirectCoreBlocking("stop") {
                emitDirectCoreDiagnostics("stop")
                directCoreController.stop()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun stopDirectIndependentBackend(): Boolean {
        if (!directIndependentController.isOwned()) return true
        return try {
            runDirectCoreBlocking("stop") {
                emitDirectCoreDiagnostics("stop")
                directIndependentController.stop()
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Gets the name of the currently running server.
     * @return The name of the running server.
     */
    fun getRunningServerName() = currentConfig?.remarks.orEmpty()

    /**
     * Refer to the official documentation for [registerReceiver](https://developer.android.com/reference/androidx/core/content/ContextCompat#registerReceiver(android.content.Context,android.content.BroadcastReceiver,android.content.IntentFilter,int):
     * `registerReceiver(Context, BroadcastReceiver, IntentFilter, int)`.
     * Starts the V2Ray core service.
     */
    fun startCoreLoop(
        vpnInterface: ParcelFileDescriptor?,
        forceDirectCore: Boolean = false,
    ): Boolean = startCoreLoopInternal(vpnInterface, forceDirectCore, null)

    internal fun startCoreLoopForSession(
        vpnInterface: ParcelFileDescriptor?,
        directSnapshot: DirectCoreSessionSnapshot,
    ): Boolean = startCoreLoopInternal(vpnInterface, forceDirectCore = true, directSnapshot = directSnapshot)

    private fun startCoreLoopInternal(
        vpnInterface: ParcelFileDescriptor?,
        forceDirectCore: Boolean,
        directSnapshot: DirectCoreSessionSnapshot?,
    ): Boolean {
        if (DirectCoreTestSelection.isAvailable() && directSnapshot == null) {
            LogUtil.e(
                AppConfig.TAG,
                "StartCore-Manager: directtest requires an explicit independent snapshot mode=VPN phase=start"
            )
            return false
        }
        if (isRunning()) {
            LogUtil.w(AppConfig.TAG, "StartCore-Manager: Core already running")
            return false
        }

        val service = getService()
        if (service == null) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Service is null")
            return false
        }

        try {
            doStartCoreLoop(service, vpnInterface, forceDirectCore, directSnapshot)
            return true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: $message", e)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            NotificationManager.cancelNotification()
            return false
        }
    }

    @Throws(Exception::class)
    private fun doStartCoreLoop(
        service: Service,
        vpnInterface: ParcelFileDescriptor?,
        forceDirectCore: Boolean,
        directSnapshot: DirectCoreSessionSnapshot?,
    ) {
        val mFilter = IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE)
        mFilter.addAction(Intent.ACTION_SCREEN_ON)
        mFilter.addAction(Intent.ACTION_SCREEN_OFF)
        mFilter.addAction(Intent.ACTION_USER_PRESENT)
        ContextCompat.registerReceiver(service, mMsgReceive, mFilter, Utils.receiverFlags())

        currentVpnInterface = vpnInterface
        launchCore(
            service,
            vpnInterface,
            forceDirectCore = forceDirectCore,
            directSnapshot = directSnapshot,
        )
        startNetworkMonitor(service)
    }

    @Throws(Exception::class)
    private fun launchCore(
        service: Service,
        vpnInterface: ParcelFileDescriptor?,
        isReload: Boolean = false,
        forceDirectCore: Boolean = false,
        directSnapshot: DirectCoreSessionSnapshot? = null,
    ) {
        if (DirectCoreTestSelection.isAvailable()) {
            val snapshot = directSnapshot
                ?: error("direct-core: independent snapshot is required")
            launchIndependentDirectCore(
                service = service,
                vpnInterface = vpnInterface,
                snapshot = snapshot,
                isReload = isReload,
            )
            return
        }
        if (directSnapshot != null) {
            launchIndependentDirectCore(
                service = service,
                vpnInterface = vpnInterface,
                snapshot = directSnapshot,
                isReload = isReload,
            )
            return
        }

        val guid = MmkvManager.getSelectServer() ?: error("No server selected")
        val config = MmkvManager.decodeServerConfig(guid) ?: error("Failed to decode server config")

        val gateMode = DirectCoreExperimentalGate.mode(guid)
        if (forceDirectCore || gateMode != null) {
            launchDirectCore(
                service = service,
                vpnInterface = vpnInterface,
                config = config,
                isReload = isReload,
                blankRules = gateMode == DirectCoreGateMode.BLANK_RULES,
            )
            return
        }

        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Starting core loop for ${config.remarks}")
        val result = CoreConfigManager.getV2rayConfig(service, guid)
        LogUtil.d(AppConfig.TAG, result.content)
        if (!result.status) {
            error(result.errorMessage.ifBlank { "Failed to get V2Ray config" })
        }

        currentConfig = config
        var tunFd = vpnInterface?.fd ?: 0
        val dialerMode = BrowserDialerMode.from(config.browserDialerMode)
        val dialerAddr = if (dialerMode != null) {
            "127.0.0.1:${Utils.findRandomFreePort()}"
        } else {
            ""
        }
        if (SettingsManager.isUsingHevTun()) {
            tunFd = 0
        }

        NotificationManager.showNotification(currentConfig)
        if (dialerAddr.isNotNullEmpty()) {
            CoreNativeManager.reconcileBrowserDialer(dialerAddr)
        }
        coreController.startLoop(result.content, tunFd)

        if (!isRunning()) {
            error("Core failed to start")
        }

        if (browserDialer != null) {
            browserDialer!!.stop()
            browserDialer = null
        }
        when (dialerMode) {
            BrowserDialerMode.OKHTTP -> {
                browserDialer = DialerNativeService()
                browserDialer!!.start(service, dialerAddr)
            }

            BrowserDialerMode.WEBVIEW -> {
                browserDialer = DialerWebviewService()
                browserDialer!!.start(service, dialerAddr)
            }

            else -> {}
        }

        if (!isReload) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
        }
        NotificationManager.startSpeedNotification()
        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core started successfully")
    }

    @Throws(Exception::class)
    private fun launchDirectCore(
        service: Service,
        vpnInterface: ParcelFileDescriptor?,
        config: ProfileItem,
        isReload: Boolean,
        blankRules: Boolean,
    ) {
        val pfd = vpnInterface ?: error("direct-core: VPN interface is required")
        if (!config.browserDialerMode.isNullOrBlank()) {
            error("direct-core: browser dialer is unsupported")
        }
        val result = try {
            runDirectCoreBlocking("start") {
                val prepared = when (val built = buildDirectCoreConfig(service, config, blankRules)) {
                    is DirectCoreProfileMapper.Result.Success -> built.json
                    is DirectCoreProfileMapper.Result.Failure -> {
                        if (com.v2ray.ang.BuildConfig.DIRECT_CORE_TEST_BUILD) {
                            android.util.Log.e("DirectCoreTest", built.message)
                        }
                        throw IllegalStateException(built.message)
                    }
                }
                if (Thread.currentThread().isInterrupted) {
                    throw IllegalStateException("direct-core: start cancelled")
                }
                if (com.v2ray.ang.BuildConfig.DIRECT_CORE_TEST_BUILD) {
                    val modeLabel = if (blankRules) "blank-rules" else "compat-rules"
                    android.util.Log.i("DirectCoreTest", "profile validation passed mode=$modeLabel; starting native backend")
                }
                val diagnosticsEnabled = DirectCoreTestSelection.resolveDiagnosticsEnabled(
                    DirectCoreTestSelection.isAvailable(),
                    DirectCoreTestSelection.isDiagnosticsEnabled(),
                )
                directCoreController.setDiagnosticsEnabled(diagnosticsEnabled)
                directCoreController.start(prepared, pfd.fd)
            }
        } catch (e: Exception) {
            throw IllegalStateException(e.message ?: "direct-core: start failed", e)
        }
        if (result is DirectCoreStartResult.Failure) {
            if (com.v2ray.ang.BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.e("DirectCoreTest", "native backend start failed")
            throw IllegalStateException(result.message)
        }

        currentConfig = config
        NotificationManager.showNotification(currentConfig)
        if (!isReload) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
        }
        NotificationManager.startSpeedNotification()
        if (com.v2ray.ang.BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.i("DirectCoreTest", "native backend started")
        if (DirectCoreTestSelection.isAvailable()) {
            startDirectCoreDiagnosticsLogging()
        }
        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Direct-core backend started")
    }

    @Throws(Exception::class)
    private fun launchIndependentDirectCore(
        service: Service,
        vpnInterface: ParcelFileDescriptor?,
        snapshot: DirectCoreSessionSnapshot,
        isReload: Boolean,
    ) {
        val pfd = vpnInterface ?: error("direct-core: VPN interface is required")
        if (!snapshot.profile.browserDialerMode.isNullOrBlank()) {
            error("direct-core: browser dialer is unsupported")
        }
        val diagnosticsEnabled = DirectCoreTestSelection.resolveDiagnosticsEnabled(
            DirectCoreTestSelection.isAvailable(),
            DirectCoreTestSelection.isDiagnosticsEnabled(),
        )
        val result = try {
            runDirectCoreBlocking(if (isReload) "reload" else "start") {
                if (Thread.currentThread().isInterrupted) {
                    throw IllegalStateException("direct-core: start cancelled")
                }
                val buildConfig: (DirectCoreSessionSnapshot) -> DirectCoreProfileMapper.Result = { active ->
                    val delegate = AndroidDirectCoreEndpointResolver(service)
                    val resolver = object : DirectCoreEndpointResolver {
                        override fun resolve(host: String, timeoutMillis: Long, isCancelled: () -> Boolean): DirectCoreResolveResult {
                            val start = System.nanoTime()
                            return try { delegate.resolve(host, timeoutMillis, isCancelled) }
                            finally { if (com.v2ray.ang.BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.i("DirectCorePerf", "endpoint_dns_ms=" + (System.nanoTime() - start) / 1_000_000) }
                        }
                    }
                    if (com.v2ray.ang.BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.i("DirectCorePerf", "activation_config_begin")
                    val built = DirectCoreConfigPlanner.buildIndependent(
                        snapshot = active,
                        endpointResolver = resolver,
                        isCancelled = { Thread.currentThread().isInterrupted },
                        initialActivation = !isReload,
                    )
                    if (com.v2ray.ang.BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.i("DirectCorePerf", "activation_config_end")
                    built
                }
                if (isReload) {
                    directIndependentController.reload(pfd.fd, diagnosticsEnabled, buildConfig)
                } else {
                    val started = directIndependentController.start(snapshot, pfd.fd, diagnosticsEnabled, buildConfig)
                    if (com.v2ray.ang.BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.i("DirectCorePerf", "native_start_returned success=" + (started is DirectCoreStartResult.Success))
                    if (started is DirectCoreStartResult.Success &&
                        snapshot.mode == DirectCoreGateMode.RULE_TEXT
                    ) {
                        val ruleSnapshot = snapshot.ruleSnapshot
                        val recorded = ruleSnapshot != null &&
                            DirectCoreRulesRepository().recordActivationSuccess(ruleSnapshot)
                        if (!recorded) {
                            directIndependentController.stop()
                            return@runDirectCoreBlocking DirectCoreStartResult.Failure(
                                "direct-core: failed to persist active rule version"
                            )
                        }
                    }
                    started
                }
            }
        } catch (e: Exception) {
            throw IllegalStateException(e.message ?: "direct-core: start failed", e)
        }
        if (result is DirectCoreStartResult.Failure) {
            if (com.v2ray.ang.BuildConfig.DIRECT_CORE_TEST_BUILD) {
                android.util.Log.e("DirectCoreTest", "native backend start failed")
            }
            throw IllegalStateException(result.message)
        }

        currentConfig = snapshot.profile
        NotificationManager.showNotification(currentConfig)
        if (!isReload) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
        }
        NotificationManager.startSpeedNotification()
        if (DirectCoreTestSelection.isAvailable()) {
            startDirectCoreDiagnosticsLogging()
        }
        if (com.v2ray.ang.BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.i("DirectCorePerf", "ready")
        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Independent direct-core backend started")
    }

    private fun emitDirectCoreDiagnostics(phase: String) {
        if (!DirectCoreTestSelection.isAvailable() || !DirectCoreTestSelection.isDiagnosticsEnabled()) return
        val isActive = if (DirectCoreTestSelection.isAvailable()) {
            directIndependentController.isActive()
        } else {
            directCoreController.isActive()
        }
        if (!isActive) return
        val raw = if (DirectCoreTestSelection.isAvailable()) {
            directIndependentController.diagnostics()
        } else {
            directCoreController.diagnostics()
        }
        val line = DirectCoreDiagnostics.formatLogLine(phase, raw) ?: return
        android.util.Log.i(DirectCoreDiagnostics.TAG, line)
    }

    private fun startDirectCoreDiagnosticsLogging() {
        connectionTestScope.launch {
            if (!DirectCoreTestSelection.isDiagnosticsEnabled()) return@launch
            emitDirectCoreDiagnostics("start")
            while (isActive) {
                delay(DIRECT_CORE_DIAGNOSTICS_INTERVAL_MS)
                val running = if (DirectCoreTestSelection.isAvailable()) {
                    directIndependentController.isActive()
                } else {
                    directCoreController.isActive()
                }
                if (!running) break
                emitDirectCoreDiagnostics("periodic")
            }
        }
    }

    private fun buildDirectCoreConfig(
        service: Service,
        profile: ProfileItem,
        blankRules: Boolean,
    ): DirectCoreProfileMapper.Result {
        val dnsUpstream = SettingsManager.getDomesticDnsServers()
            .firstNotNullOfOrNull { DirectCoreProfileMapper.normalizeUpstreamOrNull(it) }
            ?: return DirectCoreProfileMapper.failure("direct-core: literal DNS upstream is required")
        return DirectCoreConfigPlanner.build(
            profile = profile,
            blankRules = blankRules,
            dnsUpstream = dnsUpstream,
            mtu = SettingsManager.getVpnMtu(),
            loadLegacyRules = { MmkvManager.decodeRoutingRulesets().orEmpty() },
            resolveOutboundProfiles = { rules, selected ->
                DirectCoreConfigPlanner.resolveLegacyOutboundProfiles(rules, selected) { tag ->
                    SettingsManager.getProfileEntriesViaRemarks(tag).map { it.profile }
                }
            },
            endpointResolver = AndroidDirectCoreEndpointResolver(service),
            isCancelled = { Thread.currentThread().isInterrupted },
        )
    }

    private fun directCoreExecutor(): ExecutorService {
        return synchronized(directCoreExecutorLock) {
            directCoreExecutor?.takeIf { !it.isShutdown }
                ?: Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "direct-core-vpn").apply { isDaemon = true }
                }.also { directCoreExecutor = it }
        }
    }

    private fun <T> runDirectCoreBlocking(operation: String, block: () -> T): T {
        val future = directCoreExecutor().submit(Callable { block() })
        return try {
            future.get(DIRECT_CORE_OP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            throw IllegalStateException("direct-core: $operation timed out")
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is Exception) throw cause
            throw IllegalStateException("direct-core: $operation failed", cause)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("direct-core: $operation interrupted")
        }
    }

    /**
     * Stops the V2Ray core service.
     * Unregisters broadcast receivers, stops notifications, and shuts down plugins.
     * @return True if the core was stopped successfully, false otherwise.
     */
    fun stopCoreLoop(notify: Boolean = true): Boolean {
        if (DirectCoreTestSelection.isAvailable()) return stopIndependentCoreLoop(notify)
        connectionTestScope.coroutineContext.cancelChildren()
        val service = getService() ?: return false

        networkMonitor?.unregister()
        networkMonitor = null
        currentVpnInterface = null

        if (directCoreController.isActive()) {
            if (!stopDirectCoreBackend()) {
                LogUtil.e(
                    AppConfig.TAG,
                    "StartCore-Manager: direct-core stop failed mode=VPN phase=stop"
                )
            }
        } else if (isRunning()) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    coreController.stopLoop()
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to stop V2Ray loop", e)
                }
            }
        }

        // Close existing browser dialer
        CoreNativeManager.reconcileBrowserDialer("")
        if (browserDialer != null) {
            browserDialer!!.stop()
            browserDialer = null
        }

        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")
        NotificationManager.cancelNotification()

        try {
            service.unregisterReceiver(mMsgReceive)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to unregister receiver", e)
        }

        return true
    }

    private fun stopIndependentCoreLoop(notify: Boolean): Boolean {
        connectionTestScope.coroutineContext.cancelChildren()
        val service = getService() ?: return false
        networkMonitor?.unregister()
        networkMonitor = null
        val wasRuleSnapshot = directIndependentController.activeSnapshot()?.mode == DirectCoreGateMode.RULE_TEXT

        if (!stopDirectIndependentBackend()) {
            LogUtil.e(
                AppConfig.TAG,
                "StartCore-Manager: independent direct-core stop failed mode=VPN phase=stop"
            )
            return false
        }
        currentVpnInterface = null
        if (wasRuleSnapshot) {
            try {
                if (!DirectCoreRulesRepository().recordStopped()) {
                    LogUtil.e(
                        AppConfig.TAG,
                        "StartCore-Manager: failed to clear active rule version after stop"
                    )
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-Manager: failed to update rule activation state", e)
            }
        }

        if (notify) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")
        }
        NotificationManager.cancelNotification()
        try {
            service.unregisterReceiver(mMsgReceive)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to unregister receiver", e)
        }
        return true
    }

    /**
     * Subscribes to upstream network changes for whichever run mode is active.
     * All three services share this manager, so the tunnel recovers from a handover in proxy only
     * and root mode as well, not just behind the VPN interface.
     */
    private fun startNetworkMonitor(service: Service) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (networkMonitor != null) return

        val connectivity = service.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        var monitor: NetworkMonitor? = null
        monitor = NetworkMonitor(
            connectivity = connectivity,
            onUnderlyingNetworksChanged = { networks -> serviceControl?.get()?.setUnderlyingNetworks(networks) },
            onHandover = {
                if (!DirectCoreTestSelection.isAvailable() ||
                    (networkMonitor === monitor && directIndependentController.isRunning())
                ) {
                    reloadCore()
                }
            },
        )
        networkMonitor = monitor
        monitor.register()
    }

    /**
     * Restarts the core in place after the upstream network changed: the service, the notification
     * and the VPN interface all stay up, so nothing of this is visible.
     *
     * The config is rebuilt on purpose, outbound server domains are resolved while building it and
     * an address resolved on a network that is gone can be unusable on the new one.
     *
     * @return True if the core is running again.
     */
    private fun reloadCore(): Boolean {
        if (DirectCoreTestSelection.isAvailable()) return reloadIndependentCore()
        if (isReloading) return false
        val service = getService() ?: return false
        if (!isRunning()) return false

        return try {
            val tunFd = currentVpnInterface

            isReloading = true
            connectionTestScope.coroutineContext.cancelChildren()
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload start...")

            if (directCoreController.isActive()) {
                if (!stopDirectCoreBackend()) {
                    throw IllegalStateException("direct-core: stop failed during reload")
                }
                launchCore(service, tunFd, isReload = true, forceDirectCore = true)
            } else {
                coreController.stopLoop()
                launchCore(service, tunFd, isReload = true)
            }

            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload finished")
            true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to reload core: $message", e)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            false
        } finally {
            isReloading = false
        }
    }

    private fun reloadIndependentCore(): Boolean {
        if (isReloading) return false
        val service = getService() ?: return false
        if (!directIndependentController.isRunning()) return false
        val snapshot = directIndependentController.activeSnapshot() ?: return false
        val tunFd = currentVpnInterface

        return try {
            isReloading = true
            connectionTestScope.coroutineContext.cancelChildren()
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: independent direct-core reload start...")
            launchIndependentDirectCore(service, tunFd, snapshot, isReload = true)
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: independent direct-core reload finished")
            true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to reload independent direct-core: $message", e)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            false
        } finally {
            isReloading = false
        }
    }

    /**
     * Queries and resets all outbound traffic counters in one core call.
     * Go side format: tag,direction,value;tag,direction,value;
     */
    fun queryAllOutboundTrafficStats(): List<OutboundTrafficStat> {
        // Independent test mode and direct-core expose no Xray traffic-stat tags; never query
        // the legacy Xray controller for them.
        if (DirectCoreTestSelection.isAvailable()) return emptyList()
        if (directCoreController.isActive()) return emptyList()
        // The stats manager is gone once the core stops, querying it then reaches into freed state.
        if (!isRunning()) return emptyList()

        val payload = coreController.queryAllOutboundTrafficStats()

        val result = ArrayList<OutboundTrafficStat>()

        payload.split(';').forEach { entry ->
            if (entry.isBlank()) return@forEach

            val parts = entry.split(',', limit = 3)
            if (parts.size != 3) return@forEach

            val value = parts[2].toLongOrNull() ?: return@forEach

            result.add(
                OutboundTrafficStat(
                    tag = parts[0],
                    direction = parts[1],
                    value = value,
                )
            )
        }
//        LogUtil.d(AppConfig.TAG, "Queried outbound traffic stats: $result")
        return result
    }

    /**
     * Measures the connection delay for the current V2Ray configuration.
     * Tests with primary URL first, then falls back to alternative URL if needed.
     * Also fetches remote IP information if the delay test was successful.
     */
    private fun measureV2rayDelay(requestId: String) {
        val service = getService() ?: return
        if (DirectCoreTestSelection.isAvailable() || directCoreController.isActive()) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            return
        }
        if (!isRunning() || isReloading) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            return
        }

        connectionTestScope.coroutineContext.cancelChildren()
        connectionTestScope.launch {
            var time = -1L
            var errorStr = ""

            try {
                time = coreController.measureDelay(SettingsManager.getDelayTestUrl())
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                errorStr = e.message?.substringAfter("\":").orEmpty()
            }
            if (time == -1L) {
                ensureActive()
                try {
                    time = coreController.measureDelay(SettingsManager.getDelayTestUrl(true))
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                    errorStr = e.message?.substringAfter("\":").orEmpty()
                }
            }

            ensureActive()
            val initialResult = ConnectionTestResult(
                delayMillis = time,
                errorMessage = errorStr,
                country = null,
                ipAddress = null,
            )
            withContext(Dispatchers.Main.immediate) {
                if (isRunning()) {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, initialResult, requestId)
                } else {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
                    return@withContext
                }
            }

            if (time >= 0) {
                val endpoint = SpeedtestManager.getRemoteIPInfo()
                if (endpoint != null && (endpoint.country != null || endpoint.ipAddress != null)) {
                    ensureActive()
                    val fullResult = ConnectionTestResult(
                        delayMillis = time,
                        errorMessage = errorStr,
                        country = endpoint.country,
                        ipAddress = endpoint.ipAddress,
                    )
                    withContext(Dispatchers.Main.immediate) {
                        if (isRunning()) {
                            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, fullResult, requestId)
                        }
                    }
                }
            }
        }.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            }
        }
    }

    /**
     * Gets the current service instance.
     * @return The current service instance, or null if not available.
     */
    private fun getService(): Service? {
        return serviceControl?.get()?.getService()
    }

    /**
     * Core callback handler implementation for handling V2Ray core events.
     * Handles startup, shutdown, socket protection, and status emission.
     */
    private class CoreCallback : LegacyCoreCallback {
        /**
         * Called when V2Ray core starts up.
         * @return 0 for success, any other value for failure.
         */
        override fun startup(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback startup")
            return 0
        }

        /**
         * Called when V2Ray core shuts down.
         * @return 0 for success, any other value for failure.
         */
        override fun shutdown(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback shutdown")
            return 0
        }

        /**
         * Called when V2Ray core emits status information.
         * @param l Status code.
         * @param s Status message.
         * @return Always returns 0.
         */
        override fun onEmitStatus(l: Long, s: String?): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback onEmitStatus $s")
            return 0
        }
    }

    /**
     * Process finder implementation for Xray core.
     * Uses ConnectivityManager to find the owning UID of a connection based on network parameters.
     */
    private class XrayProcessFinder(context: Context) : LegacyProcessFinder {
        private val cm: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)

        override fun findProcessByConnection(network: String, srcIP: String, srcPort: Long, destIP: String, destPort: Long): Long {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1L
            if (cm == null) return -1L
            val proto = when (network) {
                "tcp" -> OsConstants.IPPROTO_TCP
                "udp" -> OsConstants.IPPROTO_UDP
                else -> return -1L
            }

            if (destIP.isBlank() || destPort == 0L) {
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to :$destPort, (no dest)")
                return -1L
            }

            return try {
                val uid = cm.getConnectionOwnerUid(
                    proto,
                    InetSocketAddress(srcIP, srcPort.toInt()),
                    InetSocketAddress(destIP, destPort.toInt())
                ).toLong()
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid")
                //LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid,${PackageUidResolver.uidToPackageName(uid.toString())}")

                uid
            } catch (_: Exception) {
                -1L
            }
        }
    }

    /**
     * Broadcast receiver for handling messages sent to the service.
     * Handles registration, service control, and screen events.
     */
    private class ReceiveMessageHandler : BroadcastReceiver() {
        /**
         * Handles received broadcast messages.
         * Processes service control messages and screen state changes.
         * @param ctx The context in which the receiver is running.
         * @param intent The intent being received.
         */
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val serviceControl = serviceControl?.get() ?: return
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_REGISTER_CLIENT -> {
                    if (isRunning()) {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_RUNNING, "")
                    } else {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_NOT_RUNNING, "")
                    }
                }

                AppConfig.MSG_UNREGISTER_CLIENT -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_START -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_STOP -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Stop service")
                    serviceControl.stopService()
                }

                AppConfig.MSG_STATE_RESTART -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Restart service")
                    // The UI and daemon run in separate processes, so acknowledge the active
                    // daemon before stopping it instead of relying on possibly stale UI state.
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK

                    val pendingResult = goAsync()
                    CoroutineScope(Dispatchers.Default).launch {
                        try {
                            serviceControl.stopService()
                            if (DirectCoreTestSelection.isAvailable()) {
                                if (isRunning() || directIndependentController.isOwned()) {
                                    LogUtil.e(
                                        AppConfig.TAG,
                                        "StartCore-Manager: restart aborted because independent stop was not confirmed mode=VPN phase=restart"
                                    )
                                    return@launch
                                }
                            } else {
                                delay(500L)
                            }
                            LauncherManager.startService(serviceControl.getService())
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }

                AppConfig.MSG_MEASURE_DELAY -> {
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                    measureV2rayDelay(intent.getStringExtra("content").orEmpty())
                }
            }

            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen off")
                    NotificationManager.stopSpeedNotification()
                }

                Intent.ACTION_SCREEN_ON -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen on")
                    NotificationManager.startSpeedNotification()
                }
            }
        }
    }
}
