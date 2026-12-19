package com.v2ray.ang.handler

import java.net.URI

object RuleSubscriptionUrl {
    private val sensitivePrefixSegments = setOf(
        "token", "tokens", "secret", "secrets", "key", "keys",
        "sub", "subscribe", "subscription", "link", "s", "auth", "api-key", "apikey"
    )
    private val uuidRegex = Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
    )
    private val longTokenRegex = Regex("^[A-Za-z0-9_\\-]{20,}$")
    private val mixedEntropyHexRegex = Regex("^[0-9a-fA-F]{16,}$")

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
     * Removes userinfo, query, fragment, AND token-like path segments
     * so subscription secrets never leak into logs, diagnostics, or UI exports.
     */
    fun sanitizeForDisplay(raw: String): String {
        val value = raw.trim()
        return try {
            val uri = URI(value)
            val scheme = uri.scheme
            val host = uri.host
            if (scheme.isNullOrBlank() || host.isNullOrBlank()) {
                fallbackSanitize(value)
            } else {
                val port = if (uri.port >= 0) ":${uri.port}" else ""
                val path = redactPath(uri.rawPath.orEmpty())
                "$scheme://$host$port$path"
            }
        } catch (_: Exception) {
            fallbackSanitize(value)
        }
    }

    private fun redactPath(rawPath: String): String {
        if (rawPath.isEmpty() || rawPath == "/") return rawPath
        val parts = rawPath.split("/")
        var redactNext = false
        val redacted = parts.map { segment ->
            when {
                segment.isEmpty() -> segment
                redactNext -> {
                    redactNext = false
                    if (segment.contains('.')) {
                        val ext = segment.substringAfterLast('.')
                        "***" + if (ext.length in 1..6) ".$ext" else ""
                    } else {
                        "***"
                    }
                }
                segment.lowercase() in sensitivePrefixSegments -> {
                    redactNext = true
                    segment
                }
                looksLikeSecretSegment(segment) -> {
                    if (segment.contains('.')) {
                        val base = segment.substringBeforeLast('.')
                        val ext = segment.substringAfterLast('.')
                        if (looksLikeSecretSegment(base) && ext.length in 1..6) "***.$ext" else segment
                    } else {
                        "***"
                    }
                }
                else -> segment
            }
        }
        return redacted.joinToString("/")
    }

    private fun looksLikeSecretSegment(segment: String): Boolean {
        val clean = segment.substringBeforeLast('.').takeIf { segment.contains('.') } ?: segment
        return uuidRegex.matches(clean) ||
            mixedEntropyHexRegex.matches(clean) ||
            (longTokenRegex.matches(clean) && clean.any { it.isDigit() } && clean.any { it.isLetter() })
    }

    private fun fallbackSanitize(value: String): String {
        val stripped = value.substringBefore('?').substringBefore('#').substringAfterLast('@')
        val schemeIdx = stripped.indexOf("://")
        return if (schemeIdx >= 0) {
            val afterScheme = stripped.substring(schemeIdx + 3)
            val slashIdx = afterScheme.indexOf('/')
            if (slashIdx >= 0) {
                stripped.substring(0, schemeIdx + 3 + slashIdx) + redactPath(afterScheme.substring(slashIdx))
            } else {
                stripped
            }
        } else {
            stripped
        }
    }
}
