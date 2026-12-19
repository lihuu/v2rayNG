package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.util.HttpUtil

object RuleSubscriptionOutbounds {
    fun availableTags(): Set<String> {
        val tags = LinkedHashSet(AppConfig.BUILTIN_OUTBOUND_TAGS)
        val profiles = MmkvManager.decodeAllServerList()
            .mapNotNull { MmkvManager.decodeServerConfig(it) }
            .filter { it.remarks.isNotBlank() && it.configType != com.v2ray.ang.enums.EConfigType.CUSTOM }
        val counts = profiles.groupingBy { it.remarks.trim() }.eachCount()
        profiles
            .map { it.remarks.trim() }
            .filter { it !in AppConfig.BUILTIN_OUTBOUND_TAGS && counts[it] == 1 }
            .forEach { tags.add(it) }
        return tags
    }
}

class HttpRuleSubscriptionFetcher : RuleSubscriptionFetcher {
    override fun fetch(url: String): String {
        return HttpUtil.getUrlContentWithUserAgent(
            UrlContentRequest(
                url = url,
                timeout = 15000,
                userAgent = "v2rayNG/${BuildConfig.VERSION_NAME} rule-subscription",
            )
        )
    }
}

object RuleSubscriptionManager {
    private fun coordinator() = RuleSubscriptionCoordinator(
        store = MmkvRuleSubscriptionStore(),
        fetcher = HttpRuleSubscriptionFetcher(),
        availableOutboundTags = RuleSubscriptionOutbounds::availableTags,
    )

    fun list() = coordinator().list()

    fun add(name: String, url: String, outboundTag: String) =
        coordinator().add(name, url, outboundTag)

    fun update(id: String, name: String, url: String, outboundTag: String) =
        coordinator().update(id, name, url, outboundTag)

    fun refresh(id: String) = coordinator().refresh(id)

    fun remove(id: String) = coordinator().remove(id)

    fun sanitizeUrlForDisplay(url: String) = RuleSubscriptionUrl.sanitizeForDisplay(url)
}
