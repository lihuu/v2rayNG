package com.v2ray.ang.service

/**
 * Pure decisions for the optional direct-core VPN path. Keeping them outside the Android
 * service lets JVM tests cover the explicit rejection and TUN ownership choices.
 */
internal object DirectCoreVpnPolicy {
    fun experimentalRequirementError(
        perAppProxyEnabled: Boolean,
        appendHttpProxyEnabled: Boolean,
    ): String? {
        if (perAppProxyEnabled) {
            return "direct-core backend rejects per-app proxy settings"
        }
        if (appendHttpProxyEnabled) {
            return "direct-core backend rejects local HTTP proxy"
        }
        return null
    }

    fun shouldStartHevSocksTunnel(directCoreMode: Boolean, usingHevTun: Boolean): Boolean =
        !directCoreMode && usingHevTun
}
