package com.v2ray.ang.handler

import com.v2ray.ang.dto.entities.RuleSubscriptionItem
import com.v2ray.ang.dto.entities.RulesetItem
import java.util.UUID

enum class RuleSubscriptionError {
    NOT_FOUND,
    INVALID_NAME,
    INVALID_URL,
    OUTBOUND_MISSING,
    FETCH_FAILED,
    EMPTY_RULES,
    STORAGE_FAILED,
}

data class RuleSubscriptionResult(
    val success: Boolean,
    val item: RuleSubscriptionItem? = null,
    val error: RuleSubscriptionError? = null,
    val ignoredLines: Int = 0,
) {
    companion object {
        fun ok(item: RuleSubscriptionItem, ignoredLines: Int = 0) =
            RuleSubscriptionResult(true, item = item, ignoredLines = ignoredLines)

        fun fail(error: RuleSubscriptionError) = RuleSubscriptionResult(false, error = error)
    }
}

/**
 * Coordinates rule subscriptions and their materialized entries in the existing
 * sortable routing ruleset list. Contains no Android dependencies so it can be unit tested.
 */
class RuleSubscriptionCoordinator(
    private val store: RuleSubscriptionStore,
    private val fetcher: RuleSubscriptionFetcher,
    private val availableOutboundTags: () -> Set<String>,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    fun list(): List<RuleSubscriptionItem> = store.loadSubscriptions().toList()

    fun add(name: String, url: String, outboundTag: String): RuleSubscriptionResult {
        val cleanName = name.trim()
        val cleanUrl = url.trim()
        val cleanTag = outboundTag.trim()
        validate(cleanName, cleanUrl, cleanTag)?.let { return RuleSubscriptionResult.fail(it) }

        val content = try {
            fetcher.fetch(cleanUrl)
        } catch (_: Exception) {
            return RuleSubscriptionResult.fail(RuleSubscriptionError.FETCH_FAILED)
        }
        val parsed = RuleSubscriptionParser.parse(content)
        if (parsed.domains.isEmpty()) {
            return RuleSubscriptionResult.fail(RuleSubscriptionError.EMPTY_RULES)
        }

        val item = RuleSubscriptionItem(
            id = idGenerator(),
            name = cleanName,
            url = cleanUrl,
            outboundTag = cleanTag,
            ruleCount = parsed.domains.size,
            ignoredLines = parsed.ignoredLines,
            lastUpdatedAt = now(),
        )

        val subscriptions = store.loadSubscriptions()
        subscriptions.add(item)
        val rulesets = store.loadRulesets()
        rulesets.add(
            RulesetItem(
                remarks = cleanName,
                domain = parsed.domains,
                outboundTag = cleanTag,
                ruleSubscriptionId = item.id,
                enabled = true,
            )
        )
        if (!persist(subscriptions, rulesets)) {
            return RuleSubscriptionResult.fail(RuleSubscriptionError.STORAGE_FAILED)
        }
        return RuleSubscriptionResult.ok(item, parsed.ignoredLines)
    }

    fun update(id: String, name: String, url: String, outboundTag: String): RuleSubscriptionResult {
        val subscriptions = store.loadSubscriptions()
        val index = subscriptions.indexOfFirst { it.id == id }
        if (index < 0) return RuleSubscriptionResult.fail(RuleSubscriptionError.NOT_FOUND)

        val cleanName = name.trim()
        val cleanUrl = url.trim()
        val cleanTag = outboundTag.trim()
        validate(cleanName, cleanUrl, cleanTag)?.let { return RuleSubscriptionResult.fail(it) }

        val updated = subscriptions[index].copy(
            name = cleanName,
            url = cleanUrl,
            outboundTag = cleanTag,
        )
        subscriptions[index] = updated

        val rulesets = store.loadRulesets()
        val ruleIndex = rulesets.indexOfFirst { it.ruleSubscriptionId == id }
        if (ruleIndex >= 0) {
            rulesets[ruleIndex] = rulesets[ruleIndex].copy(
                remarks = cleanName,
                outboundTag = cleanTag,
            )
        }
        if (!persist(subscriptions, rulesets)) {
            return RuleSubscriptionResult.fail(RuleSubscriptionError.STORAGE_FAILED)
        }
        return RuleSubscriptionResult.ok(updated, updated.ignoredLines)
    }

    fun refresh(id: String): RuleSubscriptionResult {
        val subscriptions = store.loadSubscriptions()
        val index = subscriptions.indexOfFirst { it.id == id }
        if (index < 0) return RuleSubscriptionResult.fail(RuleSubscriptionError.NOT_FOUND)

        val current = subscriptions[index]
        if (!RuleSubscriptionUrl.isValidHttpsUrl(current.url)) {
            return RuleSubscriptionResult.fail(RuleSubscriptionError.INVALID_URL)
        }
        if (current.outboundTag !in availableOutboundTags()) {
            return RuleSubscriptionResult.fail(RuleSubscriptionError.OUTBOUND_MISSING)
        }

        val content = try {
            fetcher.fetch(current.url)
        } catch (_: Exception) {
            return RuleSubscriptionResult.fail(RuleSubscriptionError.FETCH_FAILED)
        }
        val parsed = RuleSubscriptionParser.parse(content)
        if (parsed.domains.isEmpty()) {
            return RuleSubscriptionResult.fail(RuleSubscriptionError.EMPTY_RULES)
        }

        val updated = current.copy(
            ruleCount = parsed.domains.size,
            ignoredLines = parsed.ignoredLines,
            lastUpdatedAt = now(),
        )
        subscriptions[index] = updated

        val rulesets = store.loadRulesets()
        val ruleIndex = rulesets.indexOfFirst { it.ruleSubscriptionId == id }
        if (ruleIndex >= 0) {
            // Replace domains in place to preserve position, outbound selection, enabled and locked state.
            rulesets[ruleIndex] = rulesets[ruleIndex].copy(domain = parsed.domains)
        } else {
            rulesets.add(
                RulesetItem(
                    remarks = updated.name,
                    domain = parsed.domains,
                    outboundTag = updated.outboundTag,
                    ruleSubscriptionId = id,
                    enabled = updated.enabled,
                )
            )
        }
        if (!persist(subscriptions, rulesets)) {
            return RuleSubscriptionResult.fail(RuleSubscriptionError.STORAGE_FAILED)
        }
        return RuleSubscriptionResult.ok(updated, parsed.ignoredLines)
    }

    fun remove(id: String): RuleSubscriptionResult {
        val subscriptions = store.loadSubscriptions()
        val removed = subscriptions.firstOrNull { it.id == id }
            ?: return RuleSubscriptionResult.fail(RuleSubscriptionError.NOT_FOUND)
        subscriptions.removeAll { it.id == id }

        val rulesets = store.loadRulesets()
        rulesets.removeAll { it.ruleSubscriptionId == id }
        if (!persist(subscriptions, rulesets)) {
            return RuleSubscriptionResult.fail(RuleSubscriptionError.STORAGE_FAILED)
        }
        return RuleSubscriptionResult.ok(removed)
    }

    private fun persist(
        subscriptions: MutableList<RuleSubscriptionItem>,
        rulesets: MutableList<RulesetItem>,
    ): Boolean {
        val previousSubscriptions = store.loadSubscriptions()
        val previousRulesets = store.loadRulesets()
        return try {
            store.saveSubscriptions(subscriptions)
            store.saveRulesets(rulesets)
            true
        } catch (_: Exception) {
            runCatching { store.saveSubscriptions(previousSubscriptions) }
            runCatching { store.saveRulesets(previousRulesets) }
            false
        }
    }

    private fun validate(name: String, url: String, outboundTag: String): RuleSubscriptionError? {
        if (name.isBlank()) return RuleSubscriptionError.INVALID_NAME
        if (!RuleSubscriptionUrl.isValidHttpsUrl(url)) return RuleSubscriptionError.INVALID_URL
        if (outboundTag.isBlank() || outboundTag !in availableOutboundTags()) {
            return RuleSubscriptionError.OUTBOUND_MISSING
        }
        return null
    }
}
