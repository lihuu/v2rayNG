package com.v2ray.ang.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Network
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.StrictMode
import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.LOOPBACK
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.contracts.Tun2SocksControl
import com.v2ray.ang.core.AndroidDirectCoreNodeRepository
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.core.DirectCoreConfigPlanner
import com.v2ray.ang.core.DirectCoreProfileMapper
import com.v2ray.ang.core.DirectCoreRulesRepository
import com.v2ray.ang.core.DirectCoreSessionSnapshot
import com.v2ray.ang.core.DirectCoreSnapshotResult
import com.v2ray.ang.core.DirectCoreTestSelection
import com.v2ray.ang.directcore.DirectCoreVpn
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.NotificationManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.root.RootLanSharing
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import java.lang.ref.SoftReference
import java.util.concurrent.atomic.AtomicBoolean

@SuppressLint("VpnServicePolicy")
class CoreVpnService : VpnService(), ServiceControl {
    private lateinit var mInterface: ParcelFileDescriptor
    private var vpnInterfaceOpen = false
    private var directCoreInterface = false
    private var directCoreMode = false
    private var directSnapshot: DirectCoreSessionSnapshot? = null
    private var isRunning = false
    private var tun2SocksService: Tun2SocksControl? = null
    private val isStartingLock = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service created")
        val policy = StrictMode.ThreadPolicy.Builder().permitAll().build()
        StrictMode.setThreadPolicy(policy)
        CoreServiceManager.serviceControl = SoftReference(this)
    }

    override fun onRevoke() {
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: Permission revoked")
        stopAllService()
    }

//    override fun onLowMemory() {
//        stopV2Ray()
//        super.onLowMemory()
//    }

    override fun onDestroy() {
        super.onDestroy()
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service destroyed")

        if (DirectCoreTestSelection.isAvailable()) {
            if (isRunning || vpnInterfaceOpen) {
                val stopped = CoreServiceManager.stopCoreLoop(notify = false)
                if (stopped) {
                    if (::mInterface.isInitialized && vpnInterfaceOpen) {
                        closeVpnInterface()
                        LogUtil.i(AppConfig.TAG, "StartCore-VPN: VPN interface closed in onDestroy")
                    }
                } else {
                    // Do not close the TUN fd while native stop is unconfirmed.
                    LogUtil.e(
                        AppConfig.TAG,
                        "StartCore-VPN: independent direct-core stop failed mode=VPN phase=onDestroy; interface retained"
                    )
                }
            }
            DirectCoreTestSelection.clearServiceGate()
            unlockStart()
            NotificationManager.cancelNotification()
            return
        }

        // Ensure VPN interface is properly closed when the service is destroyed without
        // going through stopAllService() (e.g. when killed unexpectedly). isRunning is
        // set to false at the start of stopAllService(), so this guard prevents a double-close.
        if (isRunning) {
            try {
                if (CoreServiceManager.isDirectCoreExperimentalActive()) {
                    // Keep the TUN fd alive until the direct-core worker has stopped so Go
                    // cannot use a closed or recycled descriptor. The stop runs on the
                    // CoreServiceManager worker and is bounded by DIRECT_CORE_OP_TIMEOUT_MS.
                    if (!CoreServiceManager.stopDirectCoreBackend()) {
                        LogUtil.e(
                            AppConfig.TAG,
                            "StartCore-VPN: direct-core stop failed mode=VPN phase=onDestroy"
                        )
                    }
                }
                if (::mInterface.isInitialized) {
                    closeVpnInterface()
                    LogUtil.i(AppConfig.TAG, "StartCore-VPN: VPN interface closed in onDestroy")
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to close interface in onDestroy", e)
            }
        }

        DirectCoreTestSelection.clearServiceGate()
        unlockStart()
        NotificationManager.cancelNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.i("DirectCorePerf", "start_command")
        NotificationManager.ensureForeground()
        if (DirectCoreTestSelection.isAvailable()) {
            if (BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.i("DirectCorePerf", "foreground_ready")
            return handleIndependentTestStart(intent)
        }
        if (BuildConfig.DIRECT_CORE_TEST_BUILD) {
            // The explicit local test selection lives in this package's settings. Apply it to the
            // process-local Gate here, in the VPN service process, before choosing the VPN mode.
            val enabled = DirectCoreTestSelection.applyToServiceGate(MmkvManager.getSelectServer())
            android.util.Log.i("DirectCoreTest", "service start: experimental=$enabled")
        }
        // Always-on VPN restarts from OS deliver intent.action == SERVICE_INTERFACE or null intent.
        // Reset any stuck start lock left by a killed process to allow setupVpnService() to run.
        val isSystemVpnStart = intent == null || intent.action == SERVICE_INTERFACE
        if (isSystemVpnStart) {
            unlockStart()
        }
        if (!tryLockStart()) {
            LogUtil.w(AppConfig.TAG, "StartCore-VPN: Start already in progress")
            return START_NOT_STICKY
        }
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service command received, systemVpnStart=$isSystemVpnStart")
        if (!setupVpnService()) {
            unlockStart()
            // Stop service if setup fails to avoid infinite restart loops (START_STICKY)
            stopSelf()
            return START_NOT_STICKY
        }
        startService()
        return START_STICKY
    }

    private fun handleIndependentTestStart(intent: Intent?): Int {
        val isSystemVpnStart = intent == null || intent.action == SERVICE_INTERFACE
        if (isSystemVpnStart) {
            unlockStart()
        }
        if (isRunning && ::mInterface.isInitialized && directSnapshot != null) {
            LogUtil.i(AppConfig.TAG, "StartCore-VPN: independent session already running; duplicate start ignored")
            return START_STICKY
        }
        if (!tryLockStart()) {
            LogUtil.w(AppConfig.TAG, "StartCore-VPN: independent start already in progress")
            return START_STICKY
        }
        val blankMode = DirectCoreTestSelection.isBlankRulesEnabled()
        val snapshotResult = if (blankMode) {
            val selectedGuid = MmkvManager.getSelectServer()
            val enabled = DirectCoreTestSelection.applyToServiceGate(selectedGuid)
            if (!enabled) {
                LogUtil.e(
                    AppConfig.TAG,
                    "StartCore-VPN: independent test mode is not explicitly enabled or no profile selected mode=VPN phase=start"
                )
                DirectCoreTestSelection.clearServiceGate()
                unlockStart()
                stopSelf()
                return START_NOT_STICKY
            }
            val mtu = SettingsManager.getVpnMtu()
            val dnsUpstream = SettingsManager.getDomesticDnsServers()
                .firstNotNullOfOrNull { DirectCoreProfileMapper.normalizeUpstreamOrNull(it) }
                .orEmpty()
            DirectCoreConfigPlanner.createIndependentSnapshot(
                isDirectTestAvailable = DirectCoreTestSelection.isAvailable(),
                independentEnabled = enabled,
                selectedGuid = selectedGuid,
                loadProfile = { guid -> MmkvManager.decodeServerConfig(guid) },
                mtu = mtu,
                dnsUpstream = dnsUpstream,
                version = CoreServiceManager.nextDirectSnapshotVersion(),
            )
        } else {
            val candidate = DirectCoreRulesRepository().load().activationCandidate()
            if (candidate == null) {
                LogUtil.e(
                    AppConfig.TAG,
                    "StartCore-VPN: no queued or last successful independent rule snapshot mode=VPN phase=start"
                )
                DirectCoreTestSelection.clearServiceGate()
                unlockStart()
                stopSelf()
                return START_NOT_STICKY
            }
            DirectCoreConfigPlanner.prepareRuleSession(
                ruleSnapshot = candidate,
                repository = AndroidDirectCoreNodeRepository,
            )
        }
        val snapshot = when (snapshotResult) {
            is DirectCoreSnapshotResult.Success -> snapshotResult.snapshot
            is DirectCoreSnapshotResult.Failure -> {
                LogUtil.e(
                    AppConfig.TAG,
                    "StartCore-VPN: ${snapshotResult.message} mode=VPN phase=start"
                )
                if (BuildConfig.DIRECT_CORE_TEST_BUILD) {
                    android.util.Log.e("DirectCoreTest", snapshotResult.message)
                }
                DirectCoreTestSelection.clearServiceGate()
                unlockStart()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        directSnapshot = snapshot
        if (BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.i("DirectCorePerf", "candidate_ready")
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service command received, independent test start")
        if (!setupVpnService()) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: independent VPN setup failed mode=VPN phase=start")
            directSnapshot = null
            DirectCoreTestSelection.clearServiceGate()
            unlockStart()
            stopSelf()
            return START_NOT_STICKY
        }
        startService()
        return if (isRunning) START_STICKY else START_NOT_STICKY
    }

    override fun getService(): Service {
        return this
    }

    override fun startService() {
        if (!::mInterface.isInitialized) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Interface not initialized")
            return
        }
        if (DirectCoreTestSelection.isAvailable()) {
            val snapshot = directSnapshot
            if (snapshot == null) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: independent snapshot missing mode=VPN phase=start")
                stopAllService()
                return
            }
            if (!CoreServiceManager.startCoreLoopForSession(
                    mInterface,
                    directSnapshot = snapshot,
                )
            ) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to start independent core loop")
                stopAllService()
            }
            // Independent direct-core never starts legacy tun2socks or Root LAN sharing.
            return
        }
        if (!CoreServiceManager.startCoreLoop(mInterface, directCoreMode)) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to start core loop")
            stopAllService()
            return
        }

        // Start LAN sharing if enabled in settings
        RootLanSharing.startClientSharing(this)
    }

    override fun stopService() {
        stopAllService(true)
    }

    override fun vpnProtect(socket: Int): Boolean {
        return protect(socket)
    }

    override fun setUnderlyingNetworks(networks: Array<Network>?): Boolean {
        return super<VpnService>.setUnderlyingNetworks(networks)
    }

    override fun attachBaseContext(newBase: Context?) {
        val context = newBase?.let(AppLocaleManager::localizedContext)
        super.attachBaseContext(context)
    }

    /**
     * Sets up the VPN service.
     * Prepares the VPN and configures it if preparation is successful.
     */
    private fun setupVpnService(): Boolean {
        val prepare = prepare(this)
        if (prepare != null) {
            if (BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.e("DirectCoreTest", "VPN permission not granted")
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Permission not granted")
            return false
        }

        if (configureVpnService() != true) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Configuration failed")
            return false
        }

        runTun2socks()
        return true
    }

    /**
     * Configures the VPN service.
     * @return True if the VPN service was configured successfully, false otherwise.
     */
    private fun configureVpnService(): Boolean {
        if (DirectCoreTestSelection.isAvailable()) {
            return configureIndependentVpnService()
        }
        val builder = Builder()
        directCoreMode = false
        val experimentalDirectCore = CoreServiceManager.isDirectCoreExperimentalOptedIn()
        if (experimentalDirectCore) {
            // The direct-core backend does not run the local Xray HTTP/SOCKS inbounds and does
            // not apply per-app rules itself. Fail explicitly instead of silently dropping them.
            val requirementError = DirectCoreVpnPolicy.experimentalRequirementError(
                perAppProxyEnabled = MmkvManager.decodeSettingsBool(AppConfig.PREF_PER_APP_PROXY) == true,
                appendHttpProxyEnabled = MmkvManager.decodeSettingsBool(AppConfig.PREF_APPEND_HTTP_PROXY) == true,
            )
            if (requirementError != null) {
                if (BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.e("DirectCoreTest", requirementError)
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: $requirementError")
                return false
            }
        }
        directCoreMode = experimentalDirectCore

        // Configure network settings (addresses, routing and DNS)
        configureNetworkSettings(builder)

        // Configure app-specific settings (session name and per-app proxy)
        if (!experimentalDirectCore) {
            configurePerAppProxy(builder)
        }

        // Close the old interface since the parameters have been changed
        try {
            if (::mInterface.isInitialized) {
                closeVpnInterface()
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Failed to close old interface", e)
        }

        // Configure platform-specific features
        configurePlatformFeatures(builder)

        // Create a new interface using the builder and save the parameters
        try {
            val established = if (experimentalDirectCore) {
                DirectCoreVpn.establishGuarded(builder, this)
            } else {
                builder.establish()
            }
            if (established == null) {
                if (BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.e("DirectCoreTest", "VPN interface establish returned null")
                LogUtil.e(AppConfig.TAG, "Failed to establish VPN interface")
                stopAllService()
                return false
            }
            mInterface = established
            vpnInterfaceOpen = true
            directCoreInterface = experimentalDirectCore
            if (BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.i("DirectCoreTest", "VPN interface established: experimental=$experimentalDirectCore")
            isRunning = true
            return true
        } catch (e: Exception) {
            if (BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.e("DirectCoreTest", "VPN interface establish exception: ${e.javaClass.simpleName}")
            LogUtil.e(AppConfig.TAG, "Failed to establish VPN interface", e)
            stopAllService()
        }
        return false
    }

    private fun configureIndependentVpnService(): Boolean {
        val snapshot = directSnapshot
        if (snapshot == null) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: independent snapshot missing mode=VPN phase=configure")
            return false
        }
        // Independent rule ordering is authoritative, including private addresses.
        // No hidden OS bypass based on whether the saved text matches a shipped preset.
        val plan = when (val result = DirectCoreVpnPolicy.independentInterfacePlan(snapshot.mtu)) {
            is DirectCoreVpnPlanResult.Success -> result.plan
            is DirectCoreVpnPlanResult.Failure -> {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: ${result.message} mode=VPN phase=configure")
                return false
            }
        }
        directCoreMode = true
        val builder = Builder()
        builder.setMtu(plan.mtu)
        builder.addAddress(plan.ipv4Address, plan.ipv4Prefix)
        builder.addAddress(plan.ipv6Address, plan.ipv6Prefix)
        plan.ipv4Routes.forEach { builder.addRoute(it.address, it.prefix) }
        plan.ipv6Routes.forEach { builder.addRoute(it.address, it.prefix) }
        plan.dnsServers.forEach { builder.addDnsServer(it) }

        try {
            if (::mInterface.isInitialized) {
                closeVpnInterface()
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "StartCore-VPN: Failed to close old independent interface", e)
        }

        return try {
            if (BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.i("DirectCorePerf", "tun_establish_begin")
            val established = DirectCoreVpn.establishGuarded(builder, this)
            if (BuildConfig.DIRECT_CORE_TEST_BUILD) android.util.Log.i("DirectCorePerf", "tun_establish_end")
            if (established == null) {
                if (BuildConfig.DIRECT_CORE_TEST_BUILD) {
                    android.util.Log.e("DirectCoreTest", "Independent VPN interface establish returned null")
                }
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to establish independent VPN interface")
                return false
            }
            mInterface = established
            vpnInterfaceOpen = true
            directCoreInterface = true
            if (BuildConfig.DIRECT_CORE_TEST_BUILD) {
                android.util.Log.i("DirectCoreTest", "Independent VPN interface established: dual-stack lanBypass=${plan.bypassLan}")
            }
            isRunning = true
            return true
        } catch (e: Exception) {
            if (BuildConfig.DIRECT_CORE_TEST_BUILD) {
                android.util.Log.e("DirectCoreTest", "Independent VPN interface establish exception: ${e.javaClass.simpleName}")
            }
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to establish independent VPN interface", e)
            false
        }
    }

    /**
     * Configures the basic network settings for the VPN.
     * This includes IP addresses, routing rules, and DNS servers.
     *
     * @param builder The VPN Builder to configure
     */
    private fun configureNetworkSettings(builder: Builder) {
        val vpnConfig = SettingsManager.getCurrentVpnInterfaceAddressConfig()
        val bypassLan = SettingsManager.routingRulesetsBypassLan()

        // Configure IPv4 settings
        builder.setMtu(SettingsManager.getVpnMtu())
        builder.addAddress(vpnConfig.ipv4Client, 30)

        // Configure routing rules
        if (bypassLan) {
            AppConfig.ROUTED_IP_LIST.forEach {
                val addr = it.split('/')
                builder.addRoute(addr[0], addr[1].toInt())
            }
        } else {
            builder.addRoute("0.0.0.0", 0)
        }

        // Configure IPv6 if enabled
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_IPV6_ENABLED) == true) {
            builder.addAddress(vpnConfig.ipv6Client, 126)
            if (bypassLan) {
                builder.addRoute("2000::", 3) // Currently only 1/8 of total IPv6 is in use
                builder.addRoute("fc00::", 18) // Xray-core default FakeIPv6 Pool
            } else {
                builder.addRoute("::", 0)
            }
        }

        // Configure DNS servers
        //if (MmkvManager.decodeSettingsBool(AppConfig.PREF_LOCAL_DNS_ENABLED) == true) {
        //  builder.addDnsServer(PRIVATE_VLAN4_ROUTER)
        //} else {
        SettingsManager.getVpnDnsServers().forEach {
            if (Utils.isPureIpAddress(it)) {
                builder.addDnsServer(it)
            }
        }

        //builder.setSession(V2RayServiceManager.getRunningServerName())
    }

    /**
     * Configures platform-specific VPN features for different Android versions.
     *
     * @param builder The VPN Builder to configure
     */
    private fun configurePlatformFeatures(builder: Builder) {
        // Android Q (API 29) and above: Configure metering and HTTP proxy
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_APPEND_HTTP_PROXY)) {
                builder.setHttpProxy(ProxyInfo.buildDirectProxy(LOOPBACK, SettingsManager.getHttpPort()))
            }
        }
    }

    /**
     * Configures per-app proxy rules for the VPN builder.
     *
     * - If per-app proxy is not enabled, disallow the VPN service's own package.
     * - If no apps are selected, disallow the VPN service's own package.
     * - If bypass mode is enabled, disallow all selected apps (including self).
     * - If proxy mode is enabled, only allow the selected apps (excluding self).
     *
     * @param builder The VPN Builder to configure.
     */
    private fun configurePerAppProxy(builder: Builder) {
        val selfPackageName = BuildConfig.APPLICATION_ID

        // If per-app proxy is not enabled, disallow the VPN service's own package and return
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_PER_APP_PROXY) == false) {
            builder.addDisallowedApplication(selfPackageName)
            return
        }

        // If no apps are selected, disallow the VPN service's own package and return
        val apps = MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PER_APP_PROXY_SET)
        if (apps.isNullOrEmpty()) {
            builder.addDisallowedApplication(selfPackageName)
            return
        }

        val bypassApps = MmkvManager.decodeSettingsBool(AppConfig.PREF_BYPASS_APPS)
        // Handle the VPN service's own package according to the mode
        if (bypassApps) apps.add(selfPackageName) else apps.remove(selfPackageName)

        apps.forEach {
            try {
                if (bypassApps) {
                    // In bypass mode, disallow the selected apps
                    builder.addDisallowedApplication(it)
                } else {
                    // In proxy mode, only allow the selected apps
                    builder.addAllowedApplication(it)
                }
            } catch (e: PackageManager.NameNotFoundException) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to configure app", e)
            }
        }
    }

    /**
     * Runs the tun2socks process.
     * Starts the tun2socks process with the appropriate parameters.
     */
    private fun runTun2socks() {
        if (DirectCoreTestSelection.isAvailable()) {
            // Independent direct-core owns its HEV/lwIP worker; legacy tun2socks is never started.
            tun2SocksService = null
            return
        }
        // direct-core owns its HEV/lwIP worker and reads the TUN descriptor directly.
        if (DirectCoreVpnPolicy.shouldStartHevSocksTunnel(
                directCoreMode = directCoreMode,
                usingHevTun = SettingsManager.isUsingHevTun(),
            )
        ) {
            tun2SocksService = TProxyService(
                context = applicationContext,
                vpnInterface = mInterface,
                isRunningProvider = { isRunning },
                restartCallback = { runTun2socks() }
            )
        } else {
            tun2SocksService = null
        }

        tun2SocksService?.startTun2Socks()
    }

    private fun stopAllService(isForced: Boolean = true) {
        if (DirectCoreTestSelection.isAvailable()) {
            stopIndependentTestService(isForced)
            return
        }
//        val configName = defaultDPreference.getPrefString(PREF_CURR_CONFIG_GUID, "")
//        val emptyInfo = VpnNetworkInfo()
//        val info = loadVpnNetworkInfo(configName, emptyInfo)!! + (lastNetworkInfo ?: emptyInfo)
//        saveVpnNetworkInfo(configName, info)
        unlockStart()
        isRunning = false
        directCoreMode = false

        tun2SocksService?.stopTun2Socks()
        tun2SocksService = null

        RootLanSharing.stopClientSharing(this)

        // The direct-core stop is executed on CoreServiceManager's worker (bounded by
        // DIRECT_CORE_OP_TIMEOUT_MS) and must finish before mInterface is closed below.
        CoreServiceManager.stopCoreLoop()
        DirectCoreTestSelection.clearServiceGate()

        if (isForced) {
            //stopSelf has to be called ahead of mInterface.close(). otherwise v2ray core cannot be stooped
            //It's strage but true.
            //This can be verified by putting stopself() behind and call stopLoop and startLoop
            //in a row for several times. You will find that later created v2ray core report port in use
            //which means the first v2ray core somehow failed to stop and release the port.
            stopSelf()

            // Add a small delay to allow the async core stop operation to complete
            // before closing the VPN interface, preventing a race condition that can
            // leave the VPN icon in the status bar after stopping the service.
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                LogUtil.w(AppConfig.TAG, "StartCore-VPN: Sleep interrupted", e)
            }

            try {
                if (::mInterface.isInitialized) {
                    closeVpnInterface()
                    LogUtil.i(AppConfig.TAG, "StartCore-VPN: VPN interface closed")
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to close interface", e)
            }
        }
    }

    private fun stopIndependentTestService(isForced: Boolean) {
        unlockStart()
        if (!isRunning && !vpnInterfaceOpen && directSnapshot == null &&
            !CoreServiceManager.isDirectCoreExperimentalActive()
        ) {
            DirectCoreTestSelection.clearServiceGate()
            return
        }
        if (!CoreServiceManager.stopCoreLoop()) {
            LogUtil.e(
                AppConfig.TAG,
                "StartCore-VPN: independent direct-core stop failed mode=VPN phase=stop; interface retained"
            )
            return
        }
        isRunning = false
        directCoreMode = false
        directSnapshot = null
        tun2SocksService = null
        DirectCoreTestSelection.clearServiceGate()

        if (isForced) {
            stopSelf()
            try {
                if (::mInterface.isInitialized && vpnInterfaceOpen) {
                    closeVpnInterface()
                    LogUtil.i(AppConfig.TAG, "StartCore-VPN: independent VPN interface closed")
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to close independent interface", e)
            }
        }
    }

    private fun closeVpnInterface() {
        if (!vpnInterfaceOpen) return
        val pfd = mInterface
        val guarded = directCoreInterface
        directCoreInterface = false
        vpnInterfaceOpen = false
        if (guarded) {
            DirectCoreVpn.closeGuarded(pfd)
        } else {
            pfd.close()
        }
    }

    fun tryLockStart(): Boolean {
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: tryLockStart: ${isStartingLock.get()}")
        return isStartingLock.compareAndSet(false, true)
    }

    fun unlockStart() {
        isStartingLock.set(false)
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: unlockStart")
    }
}
