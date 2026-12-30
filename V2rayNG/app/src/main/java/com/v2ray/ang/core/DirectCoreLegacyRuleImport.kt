package com.v2ray.ang.core

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.RulesetItem
import java.security.MessageDigest
import java.util.Locale

/** Explicit one-way import of node-targeted legacy domain rules into the independent
 * editor's existing text + local set + stable GUID binding contract.
 * Does not read/write legacy persistence or replace existing independent content.
 */
internal object DirectCoreLegacyRuleImport {
    data class Result(val content: DirectCoreRuleContent, val imported: Int, val skipped: Int)

    fun merge(
        content: DirectCoreRuleContent,
        legacy: List<RulesetItem>,
        nodes: DirectCoreNodeRepository,
    ): Result {
        val eligible = legacy.filter {
            it.enabled && !it.domain.isNullOrEmpty() && it.outboundTag.trim().isNotEmpty() &&
                it.outboundTag.trim().lowercase(Locale.ROOT) !in setOf(
                    AppConfig.TAG_PROXY, AppConfig.TAG_DIRECT, AppConfig.TAG_BLOCKED, "reject"
                )
        }
        if (eligible.isEmpty()) return Result(content, 0, 0)
        val lines = content.ruleText.split('\n')
        val validFinal = lines.withIndex().filter { isRuleLine(it.value) }
            .let { active -> active.count { isFinal(it.value) } == 1 && active.lastOrNull()?.let { isFinal(it.value) } == true }
        if (!validFinal) return Result(content, 0, eligible.size)

        val sets = content.ruleSets.toMutableList()
        val bindings = content.bindings.toMutableList()
        val newLines = mutableListOf<String>()
        var imported = 0
        var skipped = 0
        for (legacyRule in eligible) {
            if (!legacyRule.ip.isNullOrEmpty() || !legacyRule.process.isNullOrEmpty() ||
                !legacyRule.protocol.isNullOrEmpty() || !legacyRule.port.isNullOrBlank() ||
                !legacyRule.network.isNullOrBlank()) {
                skipped++
                continue
            }
            val domainRows = legacyRule.domain.orEmpty().map(::convertDomain)
            if (domainRows.any { it == null }) {
                skipped++
                continue
            }
            val body = domainRows.filterNotNull().distinct().joinToString("\n", postfix = "\n")
            val legacyKey = legacyRule.id.takeIf { it.isNotBlank() }
                ?: (legacyRule.remarks.orEmpty() + "\n" + legacyRule.outboundTag + "\n" + body)
            val setId = "legacy-${hash(legacyKey)}"
            // This id is a stable import identity. If the user subsequently edits or
            // reassigns a previously imported set, importing again must not replace it.
            if (sets.any { it.id.equals(setId, true) } || hasSetReference(lines, setId)) {
                skipped++
                continue
            }
            val tag = legacyRule.outboundTag.trim()
            val matches = nodes.findByRemarks(tag)
            if (matches.size != 1 || matches.single().guid.isBlank()) {
                skipped++
                continue
            }
            val guid = matches.single().guid
            val alias = dedicatedAlias(tag, guid, bindings)
            if (bindings.none { it.alias == alias && it.guid == guid }) {
                bindings.add(DirectCorePolicyBinding(alias, guid))
            }
            sets.add(DirectCoreRuleSet(setId, body))
            val remark = legacyRule.remarks.orEmpty().replace('\r', ' ').replace('\n', ' ').trim()
            if (remark.isNotBlank()) newLines.add("# $remark")
            newLines.add("RULE-SET,$setId,$alias")
            imported++
        }
        if (newLines.isEmpty()) return Result(content, 0, skipped)
        // Keep leading reject/LAN safety rows ahead of imports, and insert before
        // broad provider/CN matches. Existing rules and comments keep their order.
        val firstBroad = lines.indices.firstOrNull { i ->
            isRuleLine(lines[i]) && !isSafetyRule(lines[i])
        } ?: return Result(content, 0, skipped + imported)
        var insertion = firstBroad
        while (insertion > 0 && isCommentOrBlank(lines[insertion - 1])) insertion--
        val newlineSuffix = if ("\r\n" in content.ruleText) "\r" else ""
        val merged = lines.take(insertion) + newLines.map { it + newlineSuffix } + lines.drop(insertion)
        return Result(content.copy(ruleText = merged.joinToString("\n"), ruleSets = sets, bindings = bindings), imported, skipped)
    }

    private fun hasSetReference(lines: List<String>, setId: String): Boolean = lines.any { raw ->
        val fields = raw.trim().split(',')
        fields.size >= 3 && fields.first().trim().equals("RULE-SET", true) && fields[1].trim().equals(setId, true)
    }

    private fun dedicatedAlias(tag: String, guid: String, bindings: List<DirectCorePolicyBinding>): String {
        val safe = tag.takeIf {
            it.length <= 100 && it.none { ch -> ch.isISOControl() || ch in ",\\{}[]()" } &&
                !it.equals(DirectCorePresetRules.DEFAULT_ALIAS, true) &&
                !it.equals("FINAL", true)
        } ?: "legacy-${hash(guid)}"
        var alias = safe
        var counter = 1
        while (true) {
            val conflicts = bindings.filter { it.alias.trim().equals(alias, true) }
            if (conflicts.isEmpty()) return alias
            if (conflicts.size == 1 && conflicts.single().alias.trim() == alias && conflicts.single().guid == guid) return alias
            alias = "$safe-${hash(guid)}-${counter++}"
        }
    }

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .take(10).joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }

    private fun convertDomain(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) return null
        val prefix = trimmed.substringBefore(':', "").lowercase(Locale.ROOT)
        val value = if (prefix.isEmpty()) trimmed else trimmed.substringAfter(':')
        if (value.isBlank()) return null
        return when (prefix) {
            "full" -> if (',' !in value) "DOMAIN,$value" else null
            "domain" -> if (',' !in value) "DOMAIN-SUFFIX,$value" else null
            "", "plain", "keyword" -> if (',' !in value) "DOMAIN-KEYWORD,$value" else null
            "regexp" -> "DOMAIN-REGEX,${escapeTopLevelCommas(value)}"
            // GeoSite/external/nested and unknown matchers are not local-domain
            // rows; reject the entire rule instead of partially migrating it.
            else -> null
        }
    }

    // Go's local-set splitter respects regex grouping, quantifiers, escapes, and
    // character classes; only unescaped top-level literal commas need encoding.
    private fun escapeTopLevelCommas(pattern: String): String = buildString {
        var escaped = false
        var brackets = 0
        var braces = 0
        var parentheses = 0
        for (c in pattern) {
            if (escaped) { append(c); escaped = false; continue }
            when (c) {
                '\\' -> escaped = true
                '[' -> brackets++
                ']' -> if (brackets > 0) brackets--
                '{' -> braces++
                '}' -> if (braces > 0) braces--
                '(' -> parentheses++
                ')' -> if (parentheses > 0) parentheses--
                ',' -> if (brackets == 0 && braces == 0 && parentheses == 0) {
                    append("\\x2c")
                    continue
                }
            }
            append(c)
        }
    }

    private fun isCommentOrBlank(raw: String): Boolean {
        val line = raw.trim().removePrefix("\uFEFF")
        return line.isBlank() || line.startsWith("#") || line.startsWith(";") || line.startsWith("//")
    }

    private fun isRuleLine(raw: String): Boolean =
        !isCommentOrBlank(raw) && !raw.trim().removePrefix("\uFEFF").startsWith("[")

    private fun isFinal(raw: String): Boolean = raw.substringBefore(',').trim().removePrefix("\uFEFF").equals("FINAL", true)

    private fun isSafetyRule(raw: String): Boolean {
        val line = raw.trim()
        if (line.endsWith(",REJECT", true) || line.contains(",REJECT,", true)) return true
        val fields = line.split(',').map { it.trim() }
        if (fields.size < 3 || !fields[2].equals("DIRECT", true)) return false
        return when (fields[0].uppercase(Locale.ROOT)) {
            "GEOSITE", "GEOIP" -> fields[1].equals("private", true)
            "IP-CIDR", "IP-CIDR6", "IP6-CIDR" -> DirectCoreLanRules.entries.any { it.cidr.equals(fields[1], true) }
            else -> false
        }
    }
}
