package com.v2ray.ang.handler

import com.v2ray.ang.dto.entities.RuleSubscriptionItem
import com.v2ray.ang.dto.entities.RulesetItem

interface RuleSubscriptionStore {
    fun loadSubscriptions(): MutableList<RuleSubscriptionItem>
    fun saveSubscriptions(items: List<RuleSubscriptionItem>)
    fun loadRulesets(): MutableList<RulesetItem>
    fun saveRulesets(items: List<RulesetItem>)
}

class MmkvRuleSubscriptionStore : RuleSubscriptionStore {
    override fun loadSubscriptions(): MutableList<RuleSubscriptionItem> =
        MmkvManager.decodeRuleSubscriptions()

    override fun saveSubscriptions(items: List<RuleSubscriptionItem>) {
        check(MmkvManager.encodeRuleSubscriptions(items)) { "Rule subscription storage rejected the write" }
    }

    override fun loadRulesets(): MutableList<RulesetItem> =
        MmkvManager.decodeRoutingRulesets() ?: mutableListOf()

    override fun saveRulesets(items: List<RulesetItem>) {
        check(MmkvManager.encodeRoutingRulesets(items.toMutableList())) {
            "Routing rule storage rejected the write"
        }
    }
}

fun interface RuleSubscriptionFetcher {
    fun fetch(url: String): String
}
