package com.v2ray.ang.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.core.WifiGuardDecision
import com.v2ray.ang.core.WifiGuardPolicy
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.mobile.main.MainActivity
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class WifiGuardUiState(
    val armed: Boolean = false,
    val pausedOnWifi: Boolean = false,
    val currentSsid: String? = null,
    val missingLocationPermission: Boolean = false,
)

/**
 * Lightweight foreground guard (main process) implementing Option A:
 * keeps the user's "always-on" intent armed, pauses the VPN/Xray tunnel completely
 * on trusted Wi-Fi networks, and automatically resumes when leaving them.
 *
 * Uses ConnectivityManager.NetworkCallback (event-driven, zero polling).
 */
class WifiGuardService : Service() {
    companion object {
        private const val CHANNEL_ID = "WIFI_GUARD_CH_ID"
        private const val NOTIFICATION_ID = 24701
        private const val DEBOUNCE_MS = 1500L

        const val ACTION_ARM = "com.v2ray.ang.action.WIFI_GUARD_ARM"
        const val ACTION_REEVALUATE = "com.v2ray.ang.action.WIFI_GUARD_REEVALUATE"
        const val ACTION_DISARM = "com.v2ray.ang.action.WIFI_GUARD_DISARM"
        const val ACTION_FORCE_RUN = "com.v2ray.ang.action.WIFI_GUARD_FORCE_RUN"

        private val _uiState = MutableStateFlow(WifiGuardUiState())
        val uiState: StateFlow<WifiGuardUiState> = _uiState.asStateFlow()

        fun isEnabled(): Boolean =
            MmkvManager.decodeSettingsBool(AppConfig.PREF_WIFI_PAUSE_ENABLED, false)

        fun getConfiguredSsids(): Set<String> =
            WifiGuardPolicy.parseSsidList(
                MmkvManager.decodeSettingsString(AppConfig.PREF_WIFI_PAUSE_SSIDS, "")
            )

        fun isArmed(): Boolean =
            MmkvManager.decodeSettingsBool(AppConfig.PREF_WIFI_GUARD_ARMED, false)

        fun isConfiguredAndActive(): Boolean = isEnabled() && getConfiguredSsids().isNotEmpty()

        fun hasFineLocationPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

        fun hasBackgroundLocationPermission(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                true
            }

        @Suppress("DEPRECATION")
        fun readCurrentWifiSsid(context: Context): Pair<Boolean, String?> {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false to null
            var wifiConnected = false
            var ssid: String? = null
            try {
                for (network in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    ) {
                        wifiConnected = true
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val info = caps.transportInfo as? WifiInfo
                            ssid = WifiGuardPolicy.normalizeSsid(info?.ssid)
                        }
                        break
                    }
                }
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "WifiGuard: failed reading NetworkCapabilities", e)
            }
            if (wifiConnected && ssid == null && hasFineLocationPermission(context)) {
                try {
                    val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    ssid = WifiGuardPolicy.normalizeSsid(wm?.connectionInfo?.ssid)
                } catch (_: SecurityException) {
                    ssid = null
                } catch (e: Exception) {
                    LogUtil.w(AppConfig.TAG, "WifiGuard: fallback WifiManager SSID read failed", e)
                }
            }
            return wifiConnected to ssid
        }

        fun armAndEvaluate(context: Context) {
            MmkvManager.encodeSettings(AppConfig.PREF_WIFI_GUARD_ARMED, true)
            val intent = Intent(context, WifiGuardService::class.java).setAction(ACTION_ARM)
            ContextCompat.startForegroundService(context, intent)
        }

        fun forceRunOnWifi(context: Context) {
            if (!isArmed()) return
            val intent = Intent(context, WifiGuardService::class.java).setAction(ACTION_FORCE_RUN)
            ContextCompat.startForegroundService(context, intent)
        }

        fun reevaluateIfArmed(context: Context) {
            if (!isArmed()) return
            if (!isEnabled()) {
                disarm(context, stopVpn = false)
                return
            }
            val intent = Intent(context, WifiGuardService::class.java).setAction(ACTION_REEVALUATE)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "WifiGuard: reevaluate start failed", e)
            }
        }

        fun disarm(context: Context, stopVpn: Boolean = true) {
            MmkvManager.encodeSettings(AppConfig.PREF_WIFI_GUARD_ARMED, false)
            _uiState.value = WifiGuardUiState(armed = false, pausedOnWifi = false)
            context.stopService(Intent(context, WifiGuardService::class.java))
            if (stopVpn) {
                LauncherManager.stopService(context)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var debounceJob: Job? = null
    private var callbackRegistered = false
    private var lastAppliedDecision: WifiGuardDecision? = null
    private var observedWifiConnected: Boolean = false
    private var observedSsid: String? = null
    private var observedWifiNetwork: Network? = null
    // Session-local exception, never a persisted setting or a rule edit.
    private var manualOverrideSsid: String? = null

    private val wifiCallback: ConnectivityManager.NetworkCallback by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) {
                    handleWifiSnapshot(network, connected = true, info = null)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    handleWifiSnapshot(network, connected = true, info = caps.transportInfo as? WifiInfo)
                }

                override fun onLost(network: Network) {
                    handleWifiSnapshot(network, connected = false, info = null)
                }
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    handleWifiSnapshot(network, connected = true, info = null)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    handleWifiSnapshot(network, connected = true, info = null)
                }

                override fun onLost(network: Network) {
                    handleWifiSnapshot(network, connected = false, info = null)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISARM -> {
                disarm(this, stopVpn = true)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        if (!isEnabled() || !isArmed()) {
            _uiState.value = WifiGuardUiState(armed = false, pausedOnWifi = false)
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, buildNotification(paused = false, ssid = null))
        registerWifiCallback()

        val (wifiConnected, ssid) = readCurrentWifiSsid(this)
        observedWifiConnected = wifiConnected
        observedSsid = ssid
        manualOverrideSsid = WifiGuardPolicy.retainOverride(manualOverrideSsid, wifiConnected, ssid)
        if (intent?.action == ACTION_ARM) manualOverrideSsid = null
        if (intent?.action == ACTION_FORCE_RUN && wifiConnected && ssid in getConfiguredSsids()) {
            manualOverrideSsid = ssid
        }
        applyDecision(immediate = true)
        return START_STICKY
    }

    override fun onDestroy() {
        debounceJob?.cancel()
        unregisterWifiCallback()
        scope.cancel()
        super.onDestroy()
    }

    private fun handleWifiSnapshot(network: Network, connected: Boolean, info: WifiInfo?) {
        // Keep callbacks and manual actions serialized on the guard's main scope.
        scope.launch {
            if (!connected && observedWifiNetwork != null && observedWifiNetwork != network) {
                return@launch
            }
            if (observedWifiNetwork != null && observedWifiNetwork != network) manualOverrideSsid = null
            observedWifiNetwork = if (connected) network else null
            observedWifiConnected = connected
            if (!connected) {
                observedSsid = null
            } else {
                val fromCallback = WifiGuardPolicy.normalizeSsid(info?.ssid)
                observedSsid = fromCallback ?: readCurrentWifiSsid(this@WifiGuardService).second
            }
            manualOverrideSsid = WifiGuardPolicy.retainOverride(manualOverrideSsid, connected, observedSsid)
            applyDecision(immediate = false)
        }
    }

    private fun applyDecision(immediate: Boolean) {
        debounceJob?.cancel()
        debounceJob = scope.launch {
            if (!immediate) delay(DEBOUNCE_MS)
            val ssids = getConfiguredSsids()
            val decision = WifiGuardPolicy.evaluate(
                enabled = isEnabled(),
                guardArmed = isArmed(),
                configuredSsids = ssids,
                isWifiConnected = observedWifiConnected,
                currentSsid = observedSsid,
                manualOverrideSsid = manualOverrideSsid,
            )
            val missingPerm = observedWifiConnected && observedSsid == null && !hasFineLocationPermission(this@WifiGuardService)
            _uiState.value = WifiGuardUiState(
                armed = decision != WifiGuardDecision.DISARMED,
                pausedOnWifi = decision == WifiGuardDecision.PAUSE_ON_WIFI,
                currentSsid = observedSsid,
                missingLocationPermission = missingPerm,
            )

            when (decision) {
                WifiGuardDecision.DISARMED -> {
                    stopSelf()
                }
                WifiGuardDecision.PAUSE_ON_WIFI -> {
                    if (lastAppliedDecision != decision) {
                        LogUtil.i(AppConfig.TAG, "WifiGuard: Pausing tunnel on trusted Wi-Fi '$observedSsid'")
                        LauncherManager.stopService(this@WifiGuardService)
                        lastAppliedDecision = decision
                    }
                    updateNotification(paused = true, ssid = observedSsid)
                }
                WifiGuardDecision.RUN_PROXY -> {
                    if (lastAppliedDecision != decision) {
                        val canStartVpn = !SettingsManager.isVpnMode() || VpnService.prepare(this@WifiGuardService) == null
                        if (canStartVpn && !MmkvManager.getSelectServer().isNullOrEmpty()) {
                            LogUtil.i(AppConfig.TAG, "WifiGuard: Starting/resuming proxy")
                            if (LauncherManager.startServiceFromToggle(this@WifiGuardService)) {
                                lastAppliedDecision = decision
                            } else if (manualOverrideSsid != null) {
                                // A rejected start must not turn a paused guard into a fake connected state.
                                manualOverrideSsid = null
                                applyDecision(immediate = true)
                                return@launch
                            }
                        } else {
                            LogUtil.w(AppConfig.TAG, "WifiGuard: Cannot auto-start VPN (permission revoked or no server)")
                        }
                    }
                    updateNotification(paused = false, ssid = observedSsid)
                }
                WifiGuardDecision.HOLD_UNKNOWN_SSID -> {
                    LogUtil.w(AppConfig.TAG, "WifiGuard: SSID unavailable, holding current state")
                    updateNotification(paused = (lastAppliedDecision == WifiGuardDecision.PAUSE_ON_WIFI), ssid = null, unknownSsid = true)
                }
            }
        }
    }

    private fun registerWifiCallback() {
        if (callbackRegistered) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            cm.registerNetworkCallback(req, wifiCallback)
            callbackRegistered = true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "WifiGuard: Failed to register NetworkCallback", e)
        }
    }

    private fun unregisterWifiCallback() {
        if (!callbackRegistered) return
        callbackRegistered = false
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            cm.unregisterNetworkCallback(wifiCallback)
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "WifiGuard: Failed to unregister NetworkCallback", e)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Wi-Fi 自动暂停守护",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(paused: Boolean, ssid: String?, unknownSsid: Boolean = false) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(paused, ssid, unknownSsid))
    }

    private fun buildNotification(paused: Boolean, ssid: String?, unknownSsid: Boolean = false): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, WifiGuardService::class.java).setAction(ACTION_DISARM),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = when {
            paused && !ssid.isNullOrBlank() -> "已连接 $ssid · 代理已暂停（离开自动恢复）"
            unknownSsid -> "无法读取 Wi-Fi 名称（请检查位置权限），保持当前状态"
            else -> "守护中 · 连接指定 Wi-Fi 将自动暂停"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_shield_24dp)
            .setContentTitle(if (paused) "V2rayNew · 已待命" else "V2rayNew · 自动守护")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(0, "彻底停止", stopIntent)
            .build()
    }
}
