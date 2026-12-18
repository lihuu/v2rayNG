package com.v2ray.ang.handler

/**
 * Parses Shadowrocket-style basic two-column rule lists into Xray domain rules.
 *
 * Supported:
 *   DOMAIN,example.com        -> full:example.com
 *   DOMAIN-SUFFIX,example.com -> domain:example.com
 * A third policy column is accepted and ignored; unsupported rule types are ignored.
 */
object RuleSubscriptionParser {
    data class ParseResult(
        val domains: List<String>,
        val ignoredLines: Int,
    )

    private const val TYPE_DOMAIN = "DOMAIN"
    private const val TYPE_DOMAIN_SUFFIX = "DOMAIN-SUFFIX"

    fun parse(content: String): ParseResult {
        if (content.isBlank()) return ParseResult(emptyList(), 0)

        val domains = LinkedHashSet<String>()
        var ignored = 0
        val normalized = content.removePrefix("\uFEFF")

        normalized.lineSequence().forEach { rawLine ->
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty() || line.startsWith("//") || line.startsWith(";")) {
                return@forEach
            }

            val columns = line.split(',').map { it.trim() }
            if (columns.size < 2) {
                ignored++
                return@forEach
            }

            val type = columns[0].uppercase()
            val value = normalizeDomain(columns[1])
            val mapped = when {
                value == null -> null
                type == TYPE_DOMAIN -> "full:$value"
                type == TYPE_DOMAIN_SUFFIX -> "domain:$value"
                else -> null
            }

            if (mapped == null) {
                ignored++
            } else {
                domains.add(mapped)
            }
        }

        return ParseResult(domains.toList(), ignored)
    }

    private fun normalizeDomain(raw: String): String? {
        var value = raw.trim().lowercase()
        if (value.isEmpty()) return null
        if (value.startsWith("*.")) value = value.removePrefix("*.")
        value = value.trimEnd('.')
        if (value.isEmpty()) return null
        if (value.any { it.isWhitespace() || it == '/' || it == ':' || it == ',' || it == '#' }) {
            return null
        }
        // Keep basic domain/IP character set; IDN should already be punycode in rule lists.
        if (!value.matches(Regex("^[a-z0-9._-]+$"))) return null
        if (value.startsWith(".") || value.startsWith("-") || value.endsWith("-")) return null
        return value
    }
}
