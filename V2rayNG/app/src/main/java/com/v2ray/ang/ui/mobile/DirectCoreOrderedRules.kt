package com.v2ray.ang.ui.mobile

/** Lossless editor view of top-level rule text. The native parser still owns rule
 * validation and matching; this only moves complete lines and their preceding comments.
 */
internal data class DirectCoreOrderedRules(
    private val bom: String,
    private val header: List<String>,
    val rows: List<Row>,
    private val footer: List<String>,
    private val nextId: Long,
    private val crlf: Boolean,
) {
    data class Row(val id: Long, val comments: List<String>, private val rawLine: String) {
        val line: String get() = rawLine.removeSuffix("\r")
        val isFinal: Boolean get() = isFinalLine(line)
        val policy: String? get() = policySpan(line)?.value
        val condition: String? get() {
            val span = policySpan(line) ?: return null
            if (isFinal) return ""
            val comma = line.lastIndexOf(',', span.start - 1)
            if (comma < 0) return null
            return line.removeRange(comma, span.end)
        }
        val sourceBacked: Boolean get() = typedFields(line).firstOrNull()?.value?.uppercase(java.util.Locale.ROOT) in
            setOf("RULE-SET", "GEOSITE", "GEOIP")
        val setId: String? get() = typedFields(line).takeIf { it.firstOrNull()?.value.equals("RULE-SET", true) }?.getOrNull(1)?.value
        internal fun withLine(value: String) = copy(rawLine = value + if (rawLine.endsWith("\r")) "\r" else "")
        internal fun rawLines() = comments + rawLine
    }

    val canReorder: Boolean
        get() = rows.count { it.isFinal } == 1 && rows.lastOrNull()?.isFinal == true &&
            rows.none { it.line.trim().startsWith("[") }

    fun text(): String = bom + (header + rows.flatMap(Row::rawLines) + footer).joinToString("\n")

    /** One card is a contiguous named block with one outbound; never merge
     * across an explicit title or policy boundary. The persisted text is unchanged. */
    data class Card(val rows: List<Row>) {
        val id: Long get() = rows.first().id
        val title: String get() = rows.first().comments.lastOrNull { it.trim().startsWith("#") }
            ?.trim()?.removePrefix("#")?.trim().orEmpty()
        val policy: String? get() = rows.first().policy
        val isFinal: Boolean get() = rows.singleOrNull()?.isFinal == true
        val setId: String? get() = rows.singleOrNull()?.setId
        val sourceBacked: Boolean get() = rows.any { it.sourceBacked }
    }

    fun cards(): List<Card> {
        val groups = mutableListOf<MutableList<Row>>()
        for (row in rows) {
            val last = groups.lastOrNull()
            if (last != null && !row.isFinal && !last.first().isFinal &&
                row.comments.none { it.isNotBlank() } && last.first().policy != null &&
                row.policy == last.first().policy && last.first().comments.any { it.isNotBlank() }) {
                last.add(row)
            } else groups.add(mutableListOf(row))
        }
        return groups.map { Card(it.toList()) }
    }

    fun moveCard(fromId: Long, toId: Long): DirectCoreOrderedRules {
        if (!canReorder) return this
        val cards = cards().toMutableList()
        val from = cards.indexOfFirst { it.id == fromId }
        val to = cards.indexOfFirst { it.id == toId }
        if (from !in cards.indices || to !in cards.indices || from == to || cards[from].isFinal || cards[to].isFinal) return this
        cards.add(to, cards.removeAt(from))
        return copy(rows = cards.flatMap { it.rows })
    }

    fun assignCardPolicy(id: Long, policy: String): DirectCoreOrderedRules {
        val card = cards().firstOrNull { it.id == id } ?: return this
        var updated = this
        for (row in card.rows) {
            updated = updated.assignPolicy(row.id, policy)
            if (updated.rows.firstOrNull { it.id == row.id }?.policy != policy) return this
        }
        return updated
    }

    fun deleteCard(id: Long): DirectCoreOrderedRules {
        val card = cards().firstOrNull { it.id == id } ?: return this
        if (card.isFinal) return this
        val ids = card.rows.map { it.id }.toSet()
        return copy(rows = rows.filterNot { it.id in ids })
    }

    fun replaceCard(id: Long, title: String, conditions: List<String>, policy: String): DirectCoreOrderedRules {
        val card = cards().firstOrNull { it.id == id } ?: return this
        if (card.isFinal || !canReorder || conditions.isEmpty()) return this
        if (title == card.title && conditions == card.rows.map { it.condition }) return assignCardPolicy(id, policy)
        if (card.sourceBacked) return this
        val newLines = conditions.map { conditionToRule(it, policy) ?: return this }
        val offset = rows.indexOfFirst { it.id == id }
        val ending = if (crlf) "\r" else ""
        val cleanTitle = title.trim().replace('\r', ' ').replace('\n', ' ')
        val existingComments = card.rows.first().comments
        val comments = if (cleanTitle == card.title) existingComments else
            if (cleanTitle.isBlank()) emptyList() else listOf("# $cleanTitle$ending")
        // Keep the first stable row id; subsequent rows receive new ids.
        val replacement = newLines.mapIndexed { i, line ->
            Row(if (i == 0) id else nextId + i - 1, if (i == 0) comments else emptyList(), line + ending)
        }
        return copy(rows = rows.take(offset) + replacement + rows.drop(offset + card.rows.size),
            nextId = nextId + (replacement.size - 1))
    }

    fun addCard(title: String, conditions: List<String>, policy: String, beforeId: Long? = null): DirectCoreOrderedRules {
        if (!canReorder || conditions.isEmpty() || title.isBlank()) return this
        val newLines = conditions.map { conditionToRule(it, policy) ?: return this }
        val ending = if (crlf) "\r" else ""
        val cleanTitle = title.trim().replace('\r', ' ').replace('\n', ' ')
        val replacement = newLines.mapIndexed { i, line ->
            Row(nextId + i, if (i == 0) listOf("# $cleanTitle$ending") else emptyList(), line + ending)
        }
        val before = beforeId?.let { id -> cards().firstOrNull { it.id == id }?.let { card -> rows.indexOfFirst { it.id == card.id } } }
            ?: rows.lastIndex
        if (before !in rows.indices) return this
        return copy(rows = rows.take(before) + replacement + rows.drop(before), nextId = nextId + replacement.size)
    }

    fun move(fromId: Long, toId: Long): DirectCoreOrderedRules {
        if (!canReorder) return this
        val from = rows.indexOfFirst { it.id == fromId }
        val to = rows.indexOfFirst { it.id == toId }
        if (from !in rows.indices || to !in rows.indices || rows[from].isFinal || rows[to].isFinal || from == to) return this
        return copy(rows = rows.toMutableList().apply { add(to, removeAt(from)) })
    }

    fun add(line: String): DirectCoreOrderedRules {
        if (!canReorder || !isEditableLine(line) || isFinalLine(line)) return this
        val row = Row(nextId, emptyList(), line + if (crlf) "\r" else "")
        return copy(rows = rows.toMutableList().apply { add(lastIndex, row) }, nextId = nextId + 1)
    }

    fun edit(id: Long, line: String): DirectCoreOrderedRules {
        val row = rows.firstOrNull { it.id == id } ?: return this
        if (!isEditableLine(line) || row.isFinal != isFinalLine(line)) return this
        if (row.sourceBacked && row.withLine(line).condition != row.condition) return this
        return copy(rows = rows.map { if (it.id == id) it.withLine(line) else it })
    }

    fun assignPolicy(id: Long, policy: String): DirectCoreOrderedRules {
        val row = rows.firstOrNull { it.id == id } ?: return this
        val token = policy.trim()
        if (token.isEmpty() || token.any { it == ',' || it.isISOControl() } ||
            token.equals("FINAL", ignoreCase = true) ||
            row.isFinal && (token.equals("DIRECT", true) || token.equals("REJECT", true))) return this
        val old = policySpan(row.line) ?: return this
        val replaced = row.line.replaceRange(old.start, old.end, token)
        // Match the native field boundaries again after replacing the token:
        // an unusual alias must not accidentally change modifier or matcher columns.
        if (policySpan(replaced)?.value != token) return this
        return edit(id, replaced)
    }

    fun delete(id: Long): DirectCoreOrderedRules {
        val row = rows.firstOrNull { it.id == id } ?: return this
        if (row.isFinal) return this
        return copy(rows = rows.filterNot { it.id == id })
    }

    companion object {
        fun parse(text: String): DirectCoreOrderedRules {
            val bom = if (text.startsWith("\uFEFF")) "\uFEFF" else ""
            val header = mutableListOf<String>()
            val rows = mutableListOf<Row>()
            val comments = mutableListOf<String>()
            var nextId = 1L
            for (line in text.removePrefix(bom).split('\n')) {
                val trimmed = line.trim()
                if (isSection(trimmed) && rows.isEmpty()) {
                    header.addAll(comments)
                    comments.clear()
                    header.add(line)
                } else if (isIgnored(trimmed) || isSection(trimmed)) {
                    comments.add(line)
                } else {
                    rows.add(Row(nextId++, comments.toList(), line))
                    comments.clear()
                }
            }
            return DirectCoreOrderedRules(bom, header, rows, comments.toList(), nextId, "\r\n" in text)
        }

        fun isEditableLine(line: String): Boolean = line.isNotBlank() && '\n' !in line && '\r' !in line &&
            !isIgnored(line.trim()) && !line.trim().startsWith("[")

        private data class Field(val start: Int, val end: Int, val value: String)

        private fun field(line: String, start: Int, end: Int): Field {
            var left = start
            var right = end
            while (left < right && line[left].isWhitespace()) left++
            while (right > left && line[right - 1].isWhitespace()) right--
            return Field(left, right, line.substring(left, right))
        }

        /** Mirrors Go splitRuleFields without reconstructing matcher text. */
        private fun typedFields(line: String): List<Field> {
            val values = mutableListOf<Field>()
            var start = 0
            var escaped = false
            var brackets = 0
            var braces = 0
            var parentheses = 0
            for (i in line.indices) {
                val c = line[i]
                if (escaped) { escaped = false; continue }
                when (c) {
                    '\\' -> escaped = true
                    '[' -> brackets++
                    ']' -> if (brackets > 0) brackets--
                    '{' -> braces++
                    '}' -> if (braces > 0) braces--
                    '(' -> parentheses++
                    ')' -> if (parentheses > 0) parentheses--
                    ',' -> if (brackets == 0 && braces == 0 && parentheses == 0) {
                        values.add(field(line, start, i))
                        start = i + 1
                    }
                }
            }
            values.add(field(line, start, line.length))
            return values
        }

        private fun matchPolicy(line: String, separator: Int): Field? {
            var offset = separator + 1
            while (offset < line.length && line[offset].isWhitespace()) offset++
            if (line.getOrNull(offset) != '{') return null
            var depth = 0
            var inString = false
            var escaped = false
            for (i in offset until line.length) {
                val c = line[i]
                if (inString) {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == '"') inString = false
                    continue
                }
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        if (--depth == 0) {
                            var end = i + 1
                            while (end < line.length && line[end].isWhitespace()) end++
                            if (line.getOrNull(end) != ',') return null
                            return field(line, end + 1, line.length).takeIf {
                                it.value.isNotEmpty() && it.value.none { ch -> ch == ',' || ch.isISOControl() }
                            }
                        }
                    }
                }
            }
            return null
        }

        private fun policySpan(line: String): Field? {
            val separator = line.indexOf(',')
            if (separator < 0) return null
            if (line.substring(0, separator).trim().equals("MATCH", true)) return matchPolicy(line, separator)
            val spans = typedFields(line)
            val type = spans.first().value.uppercase(java.util.Locale.ROOT)
            val modifierStart = (2 until spans.size).firstOrNull { index ->
                spans[index].value.startsWith("port=", true) || spans[index].value.startsWith("network=", true)
            } ?: -1
            val base = if (modifierStart == -1) spans else spans.take(modifierStart)
            val policy = when (type) {
                "FINAL" -> if (base.size == 2) base[1] else null
                "DOMAIN-REGEX", "HOST-REGEX" -> if (base.size >= 3) base.last() else null
                "DOMAIN", "HOST", "DOMAIN-SUFFIX", "HOST-SUFFIX", "DOMAIN-KEYWORD", "HOST-KEYWORD",
                "RULE-SET", "GEOSITE" -> if (base.size == 3) base[2] else null
                "IP-CIDR", "IP-CIDR6", "IP6-CIDR", "GEOIP" -> if (
                    (base.size == 3 || base.size == 4 && base[3].value.equals("no-resolve", true)) &&
                    !base[2].value.equals("no-resolve", true)
                ) base[2] else null
                else -> null
            }
            return policy?.takeIf { it.value.isNotEmpty() }
        }

        /** A card condition has no outbound column. Insert the chosen policy
         * before optional modifiers, preserving MATCH JSON and regex commas. */
        fun conditionToRule(raw: String, policy: String): String? {
            val condition = raw.trim()
            val token = policy.trim()
            if (!isEditableLine(condition) || token.isBlank() || token.any { it == ',' || it.isISOControl() } ||
                token.equals("FINAL", true) || isFinalLine(condition)) return null
            val normalized = if (',' !in condition) {
                val prefix = condition.substringBefore(':', "").lowercase(java.util.Locale.ROOT)
                when (prefix) {
                    "full" -> "DOMAIN,${condition.substringAfter(':')}"
                    "domain" -> "DOMAIN-SUFFIX,${condition.substringAfter(':')}"
                    "regexp" -> "DOMAIN-REGEX,${condition.substringAfter(':')}"
                    "keyword" -> "DOMAIN-KEYWORD,${condition.substringAfter(':')}"
                    else -> if (condition.contains('/')) {
                        "${if (':' in condition) "IP-CIDR6" else "IP-CIDR"},$condition,no-resolve"
                    } else if (prefix.isEmpty()) "DOMAIN-SUFFIX,$condition" else return null
                }
            } else condition
            val spans = typedFields(normalized)
            val kind = spans.firstOrNull()?.value?.uppercase(java.util.Locale.ROOT) ?: return null
            val line = if (kind == "MATCH") "$normalized,$token" else {
                val modifier = spans.drop(2).firstOrNull {
                    it.value.equals("no-resolve", true) || it.value.startsWith("port=", true) || it.value.startsWith("network=", true)
                }
                if (modifier == null) "$normalized,$token"
                else {
                    val comma = normalized.lastIndexOf(',', modifier.start - 1)
                    if (comma < 0) return null
                    normalized.substring(0, comma) + ",$token" + normalized.substring(comma)
                }
            }
            return line.takeIf { policySpan(it)?.value == token }
        }

        private fun isFinalLine(line: String): Boolean = line.substringBefore(',').trim().equals("FINAL", ignoreCase = true)
        private fun isSection(line: String): Boolean = line.equals("[Rule]", ignoreCase = true) || line.equals("[filter_local]", ignoreCase = true)
        private fun isIgnored(line: String): Boolean = line.isEmpty() || line.startsWith("#") || line.startsWith(";") || line.startsWith("//")
    }
}
