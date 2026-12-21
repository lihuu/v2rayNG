package com.v2ray.ang.core

enum class WifiGuardButtonAction {
    START, FORCE_START, STOP
}

enum class WifiGuardDecision {
    /** User disabled the feature or explicitly stopped the proxy. */
    DISARMED,

    /** Proxy should be running (on cellular, or on a Wi-Fi not in the pause list). */
    RUN_PROXY,

    /** Proxy core/TUN should be paused while keeping the guard armed for exit. */
    PAUSE_ON_WIFI,

    /** Wi-Fi is connected, but SSID cannot be read (e.g., missing location permission). Keep current state. */
    HOLD_UNKNOWN_SSID,
}

/**
 * Pure decision logic for Option A ("pause tunnel on trusted Wi-Fi, keep guard armed").
 */
object WifiGuardPolicy {
    private const val UNKNOWN_SSID = "<unknown ssid>"

    /** Strip surrounding Android quotes and whitespace; treat blank / unknown sentinel as null. */
    fun normalizeSsid(raw: String?): String? {
        if (raw == null) return null
        var s = raw.trim()
        if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length - 1).trim()
        }
        if (s.isEmpty() || s.equals(UNKNOWN_SSID, ignoreCase = true)) {
            return null
        }
        return s
    }

    /** Parse newline/comma/semicolon-separated SSIDs into a deduplicated ordered set. */
    fun parseSsidList(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.split('\n', ',', ';')
            .mapNotNull { normalizeSsid(it) }
            .toCollection(LinkedHashSet())
    }

    fun formatSsidList(ssids: Collection<String>): String =
        ssids.mapNotNull { normalizeSsid(it) }.distinct().joinToString("\n")

    /** A paused guard is not a running VPN. Let an explicit tap override it. */
    fun buttonAction(isRunning: Boolean, armed: Boolean, paused: Boolean): WifiGuardButtonAction = when {
        isRunning -> WifiGuardButtonAction.STOP
        armed && paused -> WifiGuardButtonAction.FORCE_START
        armed -> WifiGuardButtonAction.STOP
        else -> WifiGuardButtonAction.START
    }

    /** Never persist a manual exception across a network departure. An unknown
     * SSID is a transient observation; it must not cancel or apply an override. */
    fun retainOverride(overrideSsid: String?, connected: Boolean, currentSsid: String?): String? {
        if (!connected) return null
        val observed = normalizeSsid(currentSsid)
        return overrideSsid?.takeIf { observed == null || observed == it }
    }

    fun evaluate(
        enabled: Boolean,
        guardArmed: Boolean,
        configuredSsids: Set<String>,
        isWifiConnected: Boolean,
        currentSsid: String?,
        manualOverrideSsid: String? = null,
    ): WifiGuardDecision {
        if (!enabled || !guardArmed) return WifiGuardDecision.DISARMED
        if (configuredSsids.isEmpty()) return WifiGuardDecision.RUN_PROXY
        if (!isWifiConnected) return WifiGuardDecision.RUN_PROXY

        val normalized = normalizeSsid(currentSsid) ?: return WifiGuardDecision.HOLD_UNKNOWN_SSID
        return if (normalized in configuredSsids && normalized != manualOverrideSsid) {
            WifiGuardDecision.PAUSE_ON_WIFI
        } else {
            WifiGuardDecision.RUN_PROXY
        }
    }
}
