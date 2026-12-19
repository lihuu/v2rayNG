package com.v2ray.ang.dto.entities

data class RuleSubscriptionItem(
    var id: String = "",
    var name: String = "",
    var url: String = "",
    var outboundTag: String = "proxy",
    var enabled: Boolean = true,
    var ruleCount: Int = 0,
    var ignoredLines: Int = 0,
    var lastUpdatedAt: Long = 0L,
)
