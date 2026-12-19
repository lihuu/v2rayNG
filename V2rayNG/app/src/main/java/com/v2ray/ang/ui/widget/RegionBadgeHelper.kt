package com.v2ray.ang.ui.widget

import java.util.Locale

/**
 * Extracts a compact 2-letter badge (e.g. JP, SG, HK, US) for node cards
 * from remarks containing country names, Chinese regions, or flag emojis.
 */
object RegionBadgeHelper {
    private val keywordMap = listOf(
        listOf("日本", "东京", "大阪", "japan", "tokyo", "osaka", "jp") to "JP",
        listOf("香港", "hk", "hong kong", "hongkong") to "HK",
        listOf("新加坡", "狮城", "singapore", "sg") to "SG",
        listOf("台湾", "台北", "taiwan", "taipei", "tw") to "TW",
        listOf("美国", "洛杉矶", "圣何塞", "西雅图", "纽约", "达拉斯", "芝加哥", "usa", "united states", "us", "la", "sjc") to "US",
        listOf("韩国", "首尔", "korea", "seoul", "kr") to "KR",
        listOf("英国", "伦敦", "uk", "britain", "london", "gb") to "UK",
        listOf("德国", "法兰克福", "germany", "frankfurt", "de") to "DE",
        listOf("法国", "巴黎", "france", "paris", "fr") to "FR",
        listOf("荷兰", "阿姆斯特丹", "netherlands", "amsterdam", "nl") to "NL",
        listOf("加拿大", "多伦多", "canada", "toronto", "ca") to "CA",
        listOf("澳大利亚", "澳洲", "悉尼", "australia", "sydney", "au") to "AU",
        listOf("俄罗斯", "莫斯科", "russia", "moscow", "ru") to "RU",
        listOf("印度", "孟买", "india", "mumbai", "in") to "IN",
        listOf("土耳其", "turkey", "tr") to "TR",
        listOf("越南", "vietnam", "vn") to "VN",
        listOf("泰国", "thailand", "th") to "TH",
        listOf("马来", "malaysia", "my") to "MY",
        listOf("菲律宾", "philippines", "ph") to "PH",
        listOf("瑞士", "swiss", "zurich", "ch") to "CH"
    )

    fun extractBadge(remarks: String): String {
        val trimmed = remarks.trim()
        if (trimmed.isEmpty()) return "ND"

        // Detect Unicode regional indicator flag pair (e.g. 🇯🇵 -> JP)
        val flagCode = extractFlagIso(trimmed)
        if (flagCode != null) return flagCode

        val lower = trimmed.lowercase(Locale.ROOT)
        for ((keys, code) in keywordMap) {
            for (k in keys) {
                if (k.length <= 2) {
                    val regex = Regex("(^|[^a-z])${Regex.escape(k)}([^a-z]|$)")
                    if (regex.containsMatchIn(lower)) return code
                } else if (lower.contains(k)) {
                    return code
                }
            }
        }

        val alnum = trimmed.filter { it.isLetterOrDigit() }
        if (alnum.length >= 2) {
            return alnum.substring(0, 2).uppercase(Locale.ROOT)
        }
        return trimmed.first().uppercaseChar().toString()
    }

    private fun extractFlagIso(text: String): String? {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            if (cp in 0x1F1E6..0x1F1FF && i + charCount < text.length) {
                val cp2 = text.codePointAt(i + charCount)
                if (cp2 in 0x1F1E6..0x1F1FF) {
                    val c1 = ('A' + (cp - 0x1F1E6))
                    val c2 = ('A' + (cp2 - 0x1F1E6))
                    return "$c1$c2"
                }
            }
            i += charCount
        }
        return null
    }
}
