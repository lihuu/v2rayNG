package com.v2ray.ang.core

import com.v2ray.ang.dto.entities.RulesetItem
import java.net.IDN
import java.net.URI
import java.util.Locale

/**
 * Pure Kotlin preview engine predicting which enabled routing rule matches a domain first.
 * Unknown domains always fall back to the default proxy outbound tag (never direct).
 */
object DomainRulePreviewer {

    enum class MatchKind {
        EXACT,
        SUFFIX,
        KEYWORD,
        REGEX,
        GEOSITE_SKIPPED,
        DEFAULT_PROXY,
    }

    data class PreviewResult(
        val normalizedDomain: String,
        val matched: Boolean,
        val ruleIndex1Based: Int?,
        val ruleRemarks: String?,
        val ruleSource: String,
        val matchedToken: String?,
        val matchKind: MatchKind,
        val predictedOutbound: String,
        val note: String? = null,
    )

    fun normalizeDomain(rawInput: String): String {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return ""
        val hostCandidate = try {
            if (trimmed.contains("://")) {
                URI(trimmed).host ?: trimmed.substringAfter("://").substringBefore('/')
            } else {
                trimmed.substringBefore('/').substringBefore('?').substringBefore('#')
            }
        } catch (_: Exception) {
            trimmed.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        }
        val withoutPort = when {
            hostCandidate.startsWith("[") -> hostCandidate
            hostCandidate.count { it == ':' } == 1 -> hostCandidate.substringBefore(':')
            else -> hostCandidate
        }
        val cleaned = withoutPort.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (cleaned.isEmpty()) return ""
        return try {
            IDN.toASCII(cleaned).lowercase(Locale.ROOT)
        } catch (_: Exception) {
            cleaned
        }
    }

    fun preview(
        rawDomain: String,
        rulesets: List<RulesetItem>,
        defaultOutboundTag: String = "proxy",
    ): PreviewResult {
        val domain = normalizeDomain(rawDomain)
        if (domain.isEmpty()) {
            return PreviewResult(
                normalizedDomain = "",
                matched = false,
                ruleIndex1Based = null,
                ruleRemarks = null,
                ruleSource = "default",
                matchedToken = null,
                matchKind = MatchKind.DEFAULT_PROXY,
                predictedOutbound = defaultOutboundTag,
                note = "Empty or invalid domain",
            )
        }

        var geositeSeen = false
        rulesets.forEachIndexed { index, rule ->
            if (!rule.enabled) return@forEachIndexed
            val domains = rule.domain ?: return@forEachIndexed
            if (domains.isEmpty()) return@forEachIndexed
            val source = if (rule.ruleSubscriptionId.isNullOrBlank()) "local" else "rule-subscription"
            for (rawToken in domains) {
                val token = rawToken.trim()
                if (token.isEmpty()) continue
                val match = matchToken(domain, token)
                if (match == MatchKind.GEOSITE_SKIPPED) {
                    geositeSeen = true
                    continue
                }
                if (match != null) {
                    return PreviewResult(
                        normalizedDomain = domain,
                        matched = true,
                        ruleIndex1Based = index + 1,
                        ruleRemarks = rule.remarks,
                        ruleSource = source,
                        matchedToken = token,
                        matchKind = match,
                        predictedOutbound = rule.outboundTag.takeIf { it.isNotBlank() } ?: defaultOutboundTag,
                    )
                }
            }
        }

        return PreviewResult(
            normalizedDomain = domain,
            matched = false,
            ruleIndex1Based = null,
            ruleRemarks = null,
            ruleSource = "default",
            matchedToken = null,
            matchKind = MatchKind.DEFAULT_PROXY,
            predictedOutbound = defaultOutboundTag,
            note = if (geositeSeen) "No explicit domain rule matched; geosite entries require Xray runtime evaluation" else null,
        )
    }

    private fun matchToken(domain: String, rawToken: String): MatchKind? {
        return when {
            rawToken.startsWith("geosite:", ignoreCase = true) -> MatchKind.GEOSITE_SKIPPED
            rawToken.startsWith("ext:", ignoreCase = true) -> MatchKind.GEOSITE_SKIPPED
            rawToken.startsWith("full:", ignoreCase = true) -> {
                val target = normalizeDomain(rawToken.substring(5))
                if (target.isNotEmpty() && domain == target) MatchKind.EXACT else null
            }
            rawToken.startsWith("domain:", ignoreCase = true) -> {
                val target = normalizeDomain(rawToken.substring(7))
                if (target.isNotEmpty() && (domain == target || domain.endsWith(".$target"))) {
                    MatchKind.SUFFIX
                } else {
                    null
                }
            }
            rawToken.startsWith("regexp:", ignoreCase = true) -> {
                val pattern = rawToken.substring(7)
                try {
                    if (Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(domain)) MatchKind.REGEX else null
                } catch (_: Exception) {
                    null
                }
            }
            rawToken.startsWith("keyword:", ignoreCase = true) -> {
                val kw = rawToken.substring(8).trim().lowercase(Locale.ROOT)
                if (kw.isNotEmpty() && domain.contains(kw)) MatchKind.KEYWORD else null
            }
            else -> {
                // Xray treats bare domain strings as substring match; check exact/suffix cleanly or fallback substring
                val target = normalizeDomain(rawToken)
                if (target.isNotEmpty() && (domain == target || domain.endsWith(".$target"))) {
                    MatchKind.SUFFIX
                } else if (target.isNotEmpty() && domain.contains(target)) {
                    MatchKind.KEYWORD
                } else {
                    null
                }
            }
        }
    }
}
