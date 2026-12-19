package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.util.HttpUtil

object RuleSubscriptionOutbounds {
    fun availableTags(): Set<String> {
        val tags = LinkedHashSet(AppConfig.BUILTIN_OUTBOUND_TAGS)
        val profiles = MmkvManager.decodeAllServerList()
            .mapNotNull { MmkvManager.decodeServerConfig(it) }
            .filter {
                it.remarks.isNotBlank() &&
                        it.configType != EConfigType.CUSTOM &&
                        it.configType != EConfigType.CUSTOM_OUTBOUND
            }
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
    private val lock = Any()

    private fun coordinator() = RuleSubscriptionCoordinator(
        store = MmkvRuleSubscriptionStore(),
        fetcher = HttpRuleSubscriptionFetcher(),
        availableOutboundTags = RuleSubscriptionOutbounds::availableTags,
    )

    fun list() = synchronized(lock) { coordinator().list() }

    fun add(name: String, url: String, outboundTag: String) =
        synchronized(lock) { coordinator().add(name, url, outboundTag) }

    fun update(id: String, name: String, url: String, outboundTag: String) =
        synchronized(lock) { coordinator().update(id, name, url, outboundTag) }

    fun refresh(id: String) = synchronized(lock) { coordinator().refresh(id) }

    fun remove(id: String) = synchronized(lock) { coordinator().remove(id) }

    fun sanitizeUrlForDisplay(url: String) = RuleSubscriptionUrl.sanitizeForDisplay(url)
}
