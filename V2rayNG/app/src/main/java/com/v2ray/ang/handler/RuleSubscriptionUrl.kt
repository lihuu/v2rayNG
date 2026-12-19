package com.v2ray.ang.handler

import java.net.URI

object RuleSubscriptionUrl {
    fun isValidHttpsUrl(raw: String): Boolean {
        val value = raw.trim()
        if (!value.startsWith("https://", ignoreCase = true)) return false
        return try {
            val uri = URI(value)
            uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Removes userinfo, query and fragment so tokens/passwords are not shown or logged.
     */
    fun sanitizeForDisplay(raw: String): String {
        val value = raw.trim()
        return try {
            val uri = URI(value)
            val scheme = uri.scheme
            val host = uri.host
            if (scheme.isNullOrBlank() || host.isNullOrBlank()) {
                value.substringBefore('?').substringBefore('#').substringAfterLast('@')
            } else {
                val port = if (uri.port >= 0) ":${uri.port}" else ""
                val path = uri.rawPath.orEmpty()
                "$scheme://$host$port$path"
            }
        } catch (_: Exception) {
            value.substringBefore('?').substringBefore('#').substringAfterLast('@')
        }
    }
}
