package com.v2ray.ang.util

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.util.Locale

enum class JsonTokenKind {
    KEY,
    STRING,
    NUMBER,
    BOOLEAN,
    NULL,
    PUNCTUATION,
    TEXT,
}

data class JsonToken(
    val start: Int,
    val end: Int,
    val kind: JsonTokenKind,
)

sealed class JsonTreeNode {
    abstract val path: String

    data class Entry(
        val key: String,
        val value: JsonTreeNode,
    )

    data class ObjectNode(
        override val path: String,
        val entries: List<Entry>,
    ) : JsonTreeNode()

    data class ArrayNode(
        override val path: String,
        val items: List<JsonTreeNode>,
    ) : JsonTreeNode()

    data class PrimitiveNode(
        override val path: String,
        val literal: String,
        val tokenKind: JsonTokenKind,
    ) : JsonTreeNode()
}

data class JsonDisplayRow(
    val id: String,
    val nodePath: String,
    val depth: Int,
    val key: String?,
    val isContainer: Boolean,
    val isClosing: Boolean,
    val isCollapsed: Boolean,
    val isCollapsible: Boolean,
    val openingText: String,
    val primitiveKind: JsonTokenKind? = null,
    val closingText: String = "",
    val summary: String? = null,
    val hasTrailingComma: Boolean = false,
)

object JsonViewerHelper {

    /**
     * Lexes arbitrary (including partially edited or malformed) JSON text into
     * non-overlapping tokens while preserving exact character indices so it is
     * safe to back a Compose VisualTransformation with OffsetMapping.Identity.
     */
    fun tokenize(input: String): List<JsonToken> {
        val tokens = ArrayList<JsonToken>()
        val n = input.length
        var i = 0
        while (i < n) {
            val c = input[i]
            when {
                c.isWhitespace() -> i++
                c == '"' -> {
                    val start = i
                    i++
                    while (i < n) {
                        val ch = input[i]
                        if (ch == '\\' && i + 1 < n) {
                            i += 2
                        } else if (ch == '"') {
                            i++
                            break
                        } else {
                            i++
                        }
                    }
                    var look = i
                    while (look < n && input[look].isWhitespace()) look++
                    val kind = if (look < n && input[look] == ':') JsonTokenKind.KEY else JsonTokenKind.STRING
                    tokens.add(JsonToken(start, i, kind))
                }
                c == '{' || c == '}' || c == '[' || c == ']' || c == ':' || c == ',' -> {
                    tokens.add(JsonToken(i, i + 1, JsonTokenKind.PUNCTUATION))
                    i++
                }
                c == 't' && matchesKeyword(input, i, "true") -> {
                    tokens.add(JsonToken(i, i + 4, JsonTokenKind.BOOLEAN))
                    i += 4
                }
                c == 'f' && matchesKeyword(input, i, "false") -> {
                    tokens.add(JsonToken(i, i + 5, JsonTokenKind.BOOLEAN))
                    i += 5
                }
                c == 'n' && matchesKeyword(input, i, "null") -> {
                    tokens.add(JsonToken(i, i + 4, JsonTokenKind.NULL))
                    i += 4
                }
                c == '-' || c in '0'..'9' -> {
                    val start = i
                    val end = scanNumberEnd(input, i)
                    if (end > start) {
                        tokens.add(JsonToken(start, end, JsonTokenKind.NUMBER))
                        i = end
                    } else {
                        tokens.add(JsonToken(start, start + 1, JsonTokenKind.TEXT))
                        i = start + 1
                    }
                }
                else -> {
                    val start = i
                    i++
                    while (i < n) {
                        val ch = input[i]
                        if (ch.isWhitespace() || ch == '"' || ch == '{' || ch == '}' || ch == '[' || ch == ']' || ch == ':' || ch == ',') {
                            break
                        }
                        i++
                    }
                    tokens.add(JsonToken(start, i, JsonTokenKind.TEXT))
                }
            }
        }
        return tokens
    }

    private fun matchesKeyword(input: String, start: Int, keyword: String): Boolean {
        if (!input.regionMatches(start, keyword, 0, keyword.length)) return false
        val after = start + keyword.length
        if (after >= input.length) return true
        val ch = input[after]
        return !ch.isLetterOrDigit() && ch != '_'
    }

    private fun scanNumberEnd(input: String, start: Int): Int {
        val n = input.length
        var i = start
        if (i < n && input[i] == '-') i++
        val intStart = i
        while (i < n && input[i] in '0'..'9') i++
        if (i == intStart) return start
        if (i < n && input[i] == '.') {
            val dotPos = i
            i++
            val fracStart = i
            while (i < n && input[i] in '0'..'9') i++
            if (i == fracStart) return dotPos
        }
        if (i < n && (input[i] == 'e' || input[i] == 'E')) {
            val expPos = i
            i++
            if (i < n && (input[i] == '+' || input[i] == '-')) i++
            val expStart = i
            while (i < n && input[i] in '0'..'9') i++
            if (i == expStart) return expPos
        }
        return i
    }

    fun parseTree(json: String): JsonTreeNode? {
        if (json.isBlank()) return null
        val element = runCatching { JsonParser.parseString(json) }.getOrNull() ?: return null
        return buildNode(element, "$")
    }

    private fun buildNode(element: JsonElement, path: String): JsonTreeNode {
        return when {
            element.isJsonObject -> {
                val obj = element.asJsonObject
                val entries = obj.entrySet().map { (k, v) ->
                    JsonTreeNode.Entry(k, buildNode(v, "$path.${escapePathKey(k)}"))
                }
                JsonTreeNode.ObjectNode(path, entries)
            }
            element.isJsonArray -> {
                val arr = element.asJsonArray
                val items = arr.mapIndexed { idx, item ->
                    buildNode(item, "$path[$idx]")
                }
                JsonTreeNode.ArrayNode(path, items)
            }
            element.isJsonNull -> JsonTreeNode.PrimitiveNode(path, "null", JsonTokenKind.NULL)
            element.isJsonPrimitive -> {
                val prim = element.asJsonPrimitive
                when {
                    prim.isBoolean -> JsonTreeNode.PrimitiveNode(path, prim.asBoolean.toString(), JsonTokenKind.BOOLEAN)
                    prim.isNumber -> JsonTreeNode.PrimitiveNode(path, prim.asString, JsonTokenKind.NUMBER)
                    else -> JsonTreeNode.PrimitiveNode(path, JsonUtil.toJson(prim), JsonTokenKind.STRING)
                }
            }
            else -> JsonTreeNode.PrimitiveNode(path, element.toString(), JsonTokenKind.TEXT)
        }
    }

    private fun escapePathKey(key: String): String {
        return key.replace("\\", "\\\\").replace(".", "\\.")
    }

    /**
     * Default fold state: keep the root expanded and collapse every top-level
     * non-empty container so sections like dns / outbounds / routing fit on one screen.
     */
    fun collectTopLevelCollapsiblePaths(root: JsonTreeNode): Set<String> {
        val result = linkedSetOf<String>()
        when (root) {
            is JsonTreeNode.ObjectNode -> root.entries.forEach { entry ->
                if (isNonEmptyContainer(entry.value)) result.add(entry.value.path)
            }
            is JsonTreeNode.ArrayNode -> root.items.forEach { item ->
                if (isNonEmptyContainer(item)) result.add(item.path)
            }
            is JsonTreeNode.PrimitiveNode -> Unit
        }
        return result
    }

    private fun isNonEmptyContainer(node: JsonTreeNode): Boolean {
        return when (node) {
            is JsonTreeNode.ObjectNode -> node.entries.isNotEmpty()
            is JsonTreeNode.ArrayNode -> node.items.isNotEmpty()
            is JsonTreeNode.PrimitiveNode -> false
        }
    }

    fun flattenTree(root: JsonTreeNode, collapsedPaths: Set<String>): List<JsonDisplayRow> {
        val rows = ArrayList<JsonDisplayRow>()
        appendNode(rows, root, key = null, depth = 0, hasTrailingComma = false, collapsedPaths = collapsedPaths)
        return rows
    }

    private fun appendNode(
        rows: MutableList<JsonDisplayRow>,
        node: JsonTreeNode,
        key: String?,
        depth: Int,
        hasTrailingComma: Boolean,
        collapsedPaths: Set<String>,
    ) {
        val comma = if (hasTrailingComma) "," else ""
        when (node) {
            is JsonTreeNode.PrimitiveNode -> {
                rows.add(
                    JsonDisplayRow(
                        id = "${node.path}#val",
                        nodePath = node.path,
                        depth = depth,
                        key = key,
                        isContainer = false,
                        isClosing = false,
                        isCollapsed = false,
                        isCollapsible = false,
                        openingText = node.literal,
                        primitiveKind = node.tokenKind,
                        closingText = comma,
                        hasTrailingComma = hasTrailingComma,
                    )
                )
            }
            is JsonTreeNode.ObjectNode -> {
                if (node.entries.isEmpty()) {
                    rows.add(
                        JsonDisplayRow(
                            id = "${node.path}#empty",
                            nodePath = node.path,
                            depth = depth,
                            key = key,
                            isContainer = false,
                            isClosing = false,
                            isCollapsed = false,
                            isCollapsible = false,
                            openingText = "{}",
                            closingText = comma,
                            hasTrailingComma = hasTrailingComma,
                        )
                    )
                    return
                }
                val collapsed = node.path in collapsedPaths
                rows.add(
                    JsonDisplayRow(
                        id = "${node.path}#open",
                        nodePath = node.path,
                        depth = depth,
                        key = key,
                        isContainer = true,
                        isClosing = false,
                        isCollapsed = collapsed,
                        isCollapsible = true,
                        openingText = "{",
                        closingText = if (collapsed) "}$comma" else "",
                        summary = if (collapsed) summarizeObject(node) else null,
                        hasTrailingComma = hasTrailingComma,
                    )
                )
                if (!collapsed) {
                    node.entries.forEachIndexed { idx, entry ->
                        appendNode(
                            rows = rows,
                            node = entry.value,
                            key = entry.key,
                            depth = depth + 1,
                            hasTrailingComma = idx < node.entries.lastIndex,
                            collapsedPaths = collapsedPaths,
                        )
                    }
                    rows.add(
                        JsonDisplayRow(
                            id = "${node.path}#close",
                            nodePath = node.path,
                            depth = depth,
                            key = null,
                            isContainer = true,
                            isClosing = true,
                            isCollapsed = false,
                            isCollapsible = false,
                            openingText = "}$comma",
                            hasTrailingComma = hasTrailingComma,
                        )
                    )
                }
            }
            is JsonTreeNode.ArrayNode -> {
                if (node.items.isEmpty()) {
                    rows.add(
                        JsonDisplayRow(
                            id = "${node.path}#empty",
                            nodePath = node.path,
                            depth = depth,
                            key = key,
                            isContainer = false,
                            isClosing = false,
                            isCollapsed = false,
                            isCollapsible = false,
                            openingText = "[]",
                            closingText = comma,
                            hasTrailingComma = hasTrailingComma,
                        )
                    )
                    return
                }
                val collapsed = node.path in collapsedPaths
                rows.add(
                    JsonDisplayRow(
                        id = "${node.path}#open",
                        nodePath = node.path,
                        depth = depth,
                        key = key,
                        isContainer = true,
                        isClosing = false,
                        isCollapsed = collapsed,
                        isCollapsible = true,
                        openingText = "[",
                        closingText = if (collapsed) "]$comma" else "",
                        summary = if (collapsed) summarizeArray(node) else null,
                        hasTrailingComma = hasTrailingComma,
                    )
                )
                if (!collapsed) {
                    node.items.forEachIndexed { idx, item ->
                        appendNode(
                            rows = rows,
                            node = item,
                            key = null,
                            depth = depth + 1,
                            hasTrailingComma = idx < node.items.lastIndex,
                            collapsedPaths = collapsedPaths,
                        )
                    }
                    rows.add(
                        JsonDisplayRow(
                            id = "${node.path}#close",
                            nodePath = node.path,
                            depth = depth,
                            key = null,
                            isContainer = true,
                            isClosing = true,
                            isCollapsed = false,
                            isCollapsible = false,
                            openingText = "]$comma",
                            hasTrailingComma = hasTrailingComma,
                        )
                    )
                }
            }
        }
    }

    private fun summarizeObject(node: JsonTreeNode.ObjectNode): String {
        val map = node.entries.associate { it.key to it.value }
        val hints = ArrayList<String>(2)
        extractStringField(map, "tag")?.let { hints.add(it) }
        extractStringField(map, "protocol")?.let { hints.add(it) }
        if (hints.isEmpty()) {
            extractStringField(map, "outboundTag")?.let { hints.add("→ $it") }
                ?: extractStringField(map, "balancerTag")?.let { hints.add("→ $it") }
                ?: extractStringField(map, "domainStrategy")?.let { hints.add(it) }
                ?: extractStringField(map, "loglevel")?.let { hints.add(it) }
        }
        val countLabel = "${node.entries.size} 项"
        return if (hints.isEmpty()) {
            countLabel
        } else {
            val preview = hints.joinToString(" · ").take(36)
            "$preview · $countLabel"
        }
    }

    private fun summarizeArray(node: JsonTreeNode.ArrayNode): String {
        val countLabel = "${node.items.size} 项"
        if (node.items.size <= 4) {
            val tags = node.items.mapNotNull { item ->
                if (item is JsonTreeNode.ObjectNode) {
                    val map = item.entries.associate { it.key to it.value }
                    extractStringField(map, "tag")
                } else null
            }
            if (tags.size == node.items.size && tags.isNotEmpty()) {
                return "$countLabel · ${tags.joinToString(", ").take(32)}"
            }
        }
        return countLabel
    }

    private fun extractStringField(map: Map<String, JsonTreeNode>, key: String): String? {
        val node = map[key] as? JsonTreeNode.PrimitiveNode ?: return null
        if (node.tokenKind != JsonTokenKind.STRING) return null
        return runCatching { JsonParser.parseString(node.literal).asString }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun formatByteSize(bytes: Int): String {
        return if (bytes < 1024) {
            "$bytes B"
        } else {
            String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
        }
    }

    fun buildExportFileName(remarks: String): String {
        val cleaned = remarks
            .replace(Regex("""[\\/:*?"<>|\r\n\t]+"""), "-")
            .trim(' ', '.', '-', '_')
            .take(48)
        return if (cleaned.isBlank()) "xray-config.json" else "xray-$cleaned.json"
    }
}
