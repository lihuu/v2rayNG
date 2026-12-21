package com.v2ray.ang.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JsonViewerHelperTest {

    @Test
    fun tokenizeClassifiesKeysValuesAndPreservesOffsets() {
        val sample = """{"tag": "proxy", "port": 10808, "enabled": true, "extra": null, "note": "a\"b"}"""
        val tokens = JsonViewerHelper.tokenize(sample)

        // Ensure strictly non-overlapping ascending indices inside bounds
        for (i in tokens.indices) {
            val t = tokens[i]
            assertTrue(t.start >= 0 && t.end <= sample.length && t.start < t.end)
            if (i > 0) {
                assertTrue(t.start >= tokens[i - 1].end)
            }
        }

        val byText = tokens.map { sample.substring(it.start, it.end) to it.kind }
        assertTrue(byText.contains("\"tag\"" to JsonTokenKind.KEY))
        assertTrue(byText.contains("\"proxy\"" to JsonTokenKind.STRING))
        assertTrue(byText.contains("10808" to JsonTokenKind.NUMBER))
        assertTrue(byText.contains("true" to JsonTokenKind.BOOLEAN))
        assertTrue(byText.contains("null" to JsonTokenKind.NULL))
        assertTrue(byText.contains("\"a\\\"b\"" to JsonTokenKind.STRING))
    }

    @Test
    fun tokenizeHandlesPartialMalformedJsonSafely() {
        val broken = """{"dns": {"servers": ["1.1.1.1", 123, tr"""
        val tokens = JsonViewerHelper.tokenize(broken)
        assertTrue(tokens.isNotEmpty())
        assertEquals(JsonTokenKind.KEY, tokens.first { broken.substring(it.start, it.end) == "\"dns\"" }.kind)
        assertEquals(JsonTokenKind.TEXT, tokens.last().kind)
    }

    @Test
    fun parseAndFlattenSupportsDefaultTopLevelCollapseAndSmartSummaries() {
        val json = """
            {
              "stats": {},
              "dns": {
                "servers": ["1.1.1.1", "223.5.5.5"]
              },
              "outbounds": [
                {"tag": "proxy", "protocol": "vless"},
                {"tag": "direct", "protocol": "freedom"}
              ],
              "routing": {
                "domainStrategy": "IPIfNonMatch",
                "rules": [
                  {"outboundTag": "direct", "domain": ["geosite:cn"]}
                ]
              }
            }
        """.trimIndent()

        val tree = JsonViewerHelper.parseTree(json)
        assertNotNull(tree)
        val topCollapsed = JsonViewerHelper.collectTopLevelCollapsiblePaths(tree!!)
        // Empty "stats": {} must not be collapsible
        assertFalse(topCollapsed.contains("\$.stats"))
        assertEquals(setOf("\$.dns", "\$.outbounds", "\$.routing"), topCollapsed)

        val collapsedRows = JsonViewerHelper.flattenTree(tree, topCollapsed)
        // Root open + stats + dns + outbounds + routing + root close = 6 lines
        assertEquals(6, collapsedRows.size)

        val outboundsRow = collapsedRows.first { it.key == "outbounds" }
        assertTrue(outboundsRow.isCollapsed)
        assertEquals("2 项 · proxy, direct", outboundsRow.summary)

        val routingRow = collapsedRows.first { it.key == "routing" }
        assertTrue(routingRow.isCollapsed)
        assertEquals("IPIfNonMatch · 2 项", routingRow.summary)

        // Expand only outbounds while keeping dns and routing collapsed
        val expandedOutbounds = JsonViewerHelper.flattenTree(tree, topCollapsed - "\$.outbounds")
        assertTrue(expandedOutbounds.any { it.nodePath == "\$.outbounds[0]" && !it.isCollapsed })
        assertTrue(expandedOutbounds.first { it.key == "dns" }.isCollapsed)
    }

    @Test
    fun parseTreeReturnsNullOnInvalidJson() {
        assertNull(JsonViewerHelper.parseTree("{broken"))
        assertNull(JsonViewerHelper.parseTree("   "))
    }

    @Test
    fun buildExportFileNameSanitizesUnsafeCharacters() {
        assertEquals("xray-HK-01.json", JsonViewerHelper.buildExportFileName("HK/01"))
        assertEquals("xray-config.json", JsonViewerHelper.buildExportFileName("   ///  "))
        assertTrue(JsonViewerHelper.buildExportFileName("a".repeat(80)).length <= 58)
    }

    @Test
    fun formatByteSizeFormatsBytesAndKilobytes() {
        assertEquals("512 B", JsonViewerHelper.formatByteSize(512))
        assertEquals("2.0 KB", JsonViewerHelper.formatByteSize(2048))
    }
}
