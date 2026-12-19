package com.v2ray.ang.handler

import com.v2ray.ang.dto.entities.RuleSubscriptionItem
import com.v2ray.ang.dto.entities.RulesetItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RuleSubscriptionCoordinatorTest {
    private class MemoryStore : RuleSubscriptionStore {
        val subscriptions = mutableListOf<RuleSubscriptionItem>()
        val rulesets = mutableListOf<RulesetItem>()
        var saveSubscriptionsCalls = 0
        var saveRulesetsCalls = 0
        var failRulesetSave = false

        override fun loadSubscriptions(): MutableList<RuleSubscriptionItem> =
            subscriptions.map { it.copy() }.toMutableList()

        override fun saveSubscriptions(items: List<RuleSubscriptionItem>) {
            saveSubscriptionsCalls++
            subscriptions.clear()
            subscriptions.addAll(items.map { it.copy() })
        }

        override fun loadRulesets(): MutableList<RulesetItem> =
            rulesets.map { it.copy() }.toMutableList()

        override fun saveRulesets(items: List<RulesetItem>) {
            saveRulesetsCalls++
            if (failRulesetSave) throw IllegalStateException("disk full")
            rulesets.clear()
            rulesets.addAll(items.map { it.copy() })
        }
    }

    private val sampleContent = """
        DOMAIN,exact.example.com
        DOMAIN-SUFFIX,example.org
        IP-CIDR,10.0.0.0/8
    """.trimIndent()

    private fun coordinator(
        store: MemoryStore,
        tags: Set<String> = setOf("direct", "proxy", "block", "HK Node", "My Group"),
        fetcher: RuleSubscriptionFetcher = RuleSubscriptionFetcher { sampleContent },
    ) = RuleSubscriptionCoordinator(
        store = store,
        fetcher = fetcher,
        availableOutboundTags = { tags },
        idGenerator = { "sub-1" },
        now = { 123456L },
    )

    @Test
    fun addAppendsMaterializedRuleAndKeepsExistingOrder() {
        val store = MemoryStore()
        store.rulesets.add(RulesetItem(remarks = "manual", domain = listOf("domain:manual.com"), outboundTag = "block"))

        val result = coordinator(store).add("Twitter", "https://example.com/twitter.list", "direct")

        assertTrue(result.success)
        assertEquals("sub-1", result.item?.id)
        assertEquals(2, result.item?.ruleCount)
        assertEquals(1, result.item?.ignoredLines)
        assertEquals(123456L, result.item?.lastUpdatedAt)

        assertEquals(listOf("manual", "Twitter"), store.rulesets.map { it.remarks })
        assertEquals(listOf("domain:manual.com"), store.rulesets[0].domain)
        val materialized = store.rulesets[1]
        assertEquals(listOf("full:exact.example.com", "domain:example.org"), materialized.domain)
        assertEquals("direct", materialized.outboundTag)
        assertEquals("sub-1", materialized.ruleSubscriptionId)
        assertTrue(materialized.enabled)
    }

    @Test
    fun addFetchFailureEmptyOrMissingOutboundDoesNotWrite() {
        val fetchFailureStore = MemoryStore()
        val fetchFailure = coordinator(
            fetchFailureStore,
            fetcher = RuleSubscriptionFetcher { throw IllegalStateException("network down") },
        ).add("Twitter", "https://example.com/rules.list", "direct")
        assertFalse(fetchFailure.success)
        assertEquals(RuleSubscriptionError.FETCH_FAILED, fetchFailure.error)
        assertTrue(fetchFailureStore.subscriptions.isEmpty())
        assertTrue(fetchFailureStore.rulesets.isEmpty())
        assertEquals(0, fetchFailureStore.saveSubscriptionsCalls)
        assertEquals(0, fetchFailureStore.saveRulesetsCalls)

        val emptyStore = MemoryStore()
        val empty = coordinator(
            emptyStore,
            fetcher = RuleSubscriptionFetcher { "IP-CIDR,1.1.1.1/32" },
        ).add("Twitter", "https://example.com/rules.list", "direct")
        assertFalse(empty.success)
        assertEquals(RuleSubscriptionError.EMPTY_RULES, empty.error)
        assertTrue(emptyStore.subscriptions.isEmpty())
        assertTrue(emptyStore.rulesets.isEmpty())

        val missingStore = MemoryStore()
        val missing = coordinator(missingStore).add("Twitter", "https://example.com/rules.list", "Missing")
        assertFalse(missing.success)
        assertEquals(RuleSubscriptionError.OUTBOUND_MISSING, missing.error)
        assertTrue(missingStore.subscriptions.isEmpty())

        val invalidUrlStore = MemoryStore()
        val invalidUrl = coordinator(invalidUrlStore).add("Twitter", "http://example.com/rules.list", "direct")
        assertFalse(invalidUrl.success)
        assertEquals(RuleSubscriptionError.INVALID_URL, invalidUrl.error)
        assertTrue(invalidUrlStore.subscriptions.isEmpty())
    }

    @Test
    fun refreshReplacesDomainsInPlaceAndPreservesUserSelections() {
        val store = MemoryStore()
        store.subscriptions.add(
            RuleSubscriptionItem(
                id = "sub-1",
                name = "Twitter",
                url = "https://example.com/twitter.list",
                outboundTag = "My Group",
                ruleCount = 1,
                lastUpdatedAt = 10L,
            )
        )
        store.rulesets.add(RulesetItem(remarks = "manual-a", domain = listOf("domain:a.com"), outboundTag = "block"))
        store.rulesets.add(
            RulesetItem(
                remarks = "Twitter",
                domain = listOf("full:old.example"),
                outboundTag = "HK Node",
                enabled = false,
                locked = true,
                ruleSubscriptionId = "sub-1",
            )
        )
        store.rulesets.add(RulesetItem(remarks = "manual-b", domain = listOf("domain:b.com"), outboundTag = "direct"))

        val result = coordinator(store).refresh("sub-1")

        assertTrue(result.success)
        assertEquals(2, result.item?.ruleCount)
        assertEquals(1, result.item?.ignoredLines)
        assertEquals(123456L, result.item?.lastUpdatedAt)
        assertEquals("My Group", store.subscriptions.single().outboundTag)
        assertEquals(listOf("manual-a", "Twitter", "manual-b"), store.rulesets.map { it.remarks })
        assertEquals(listOf("domain:a.com"), store.rulesets[0].domain)
        assertEquals(listOf("domain:b.com"), store.rulesets[2].domain)
        val refreshed = store.rulesets[1]
        assertEquals(listOf("full:exact.example.com", "domain:example.org"), refreshed.domain)
        assertEquals("HK Node", refreshed.outboundTag)
        assertFalse(refreshed.enabled)
        assertEquals(true, refreshed.locked)
    }

    @Test
    fun refreshFailureKeepsLastValidVersionUnchanged() {
        val store = MemoryStore()
        store.subscriptions.add(
            RuleSubscriptionItem(
                id = "sub-1",
                name = "Twitter",
                url = "https://example.com/twitter.list",
                outboundTag = "direct",
                ruleCount = 1,
                lastUpdatedAt = 10L,
            )
        )
        store.rulesets.add(
            RulesetItem(
                remarks = "Twitter",
                domain = listOf("full:old.example"),
                outboundTag = "direct",
                ruleSubscriptionId = "sub-1",
            )
        )
        val beforeSubscriptions = store.subscriptions.map { it.copy() }
        val beforeRulesets = store.rulesets.map { it.copy() }

        val failed = coordinator(
            store,
            fetcher = RuleSubscriptionFetcher { throw RuntimeException("boom") },
        ).refresh("sub-1")
        assertFalse(failed.success)
        assertEquals(RuleSubscriptionError.FETCH_FAILED, failed.error)
        assertEquals(beforeSubscriptions, store.subscriptions)
        assertEquals(beforeRulesets, store.rulesets)

        val empty = coordinator(
            store,
            fetcher = RuleSubscriptionFetcher { "# only comments\nIP-CIDR,10.0.0.0/8" },
        ).refresh("sub-1")
        assertFalse(empty.success)
        assertEquals(RuleSubscriptionError.EMPTY_RULES, empty.error)
        assertEquals(beforeSubscriptions, store.subscriptions)
        assertEquals(beforeRulesets, store.rulesets)
    }

    @Test
    fun refreshMissingOutboundFailsExplicitlyWithoutFetching() {
        val store = MemoryStore()
        store.subscriptions.add(
            RuleSubscriptionItem(
                id = "sub-1",
                name = "Twitter",
                url = "https://example.com/twitter.list",
                outboundTag = "Deleted Node",
            )
        )
        store.rulesets.add(
            RulesetItem(
                remarks = "Twitter",
                domain = listOf("full:old.example"),
                outboundTag = "Deleted Node",
                ruleSubscriptionId = "sub-1",
            )
        )
        var fetchCount = 0
        val result = coordinator(
            store,
            fetcher = RuleSubscriptionFetcher {
                fetchCount++
                sampleContent
            },
        ).refresh("sub-1")

        assertFalse(result.success)
        assertEquals(RuleSubscriptionError.OUTBOUND_MISSING, result.error)
        assertEquals(0, fetchCount)
        assertEquals(listOf("full:old.example"), store.rulesets.single().domain)
    }

    @Test
    fun updateSyncsLinkedRuleInPlaceAndRemoveOnlyDropsLinkedRule() {
        val store = MemoryStore()
        store.subscriptions.add(
            RuleSubscriptionItem(
                id = "sub-1",
                name = "Old",
                url = "https://example.com/old.list",
                outboundTag = "direct",
                ruleCount = 1,
            )
        )
        store.rulesets.add(RulesetItem(remarks = "keep-first", domain = listOf("domain:first.com"), outboundTag = "block"))
        store.rulesets.add(
            RulesetItem(
                remarks = "Old",
                domain = listOf("full:old.example"),
                outboundTag = "direct",
                ruleSubscriptionId = "sub-1",
            )
        )
        store.rulesets.add(RulesetItem(remarks = "keep-last", domain = listOf("domain:last.com"), outboundTag = "proxy"))

        val invalid = coordinator(store).update("sub-1", "New", "https://example.com/new.list", "Missing")
        assertFalse(invalid.success)
        assertEquals(RuleSubscriptionError.OUTBOUND_MISSING, invalid.error)
        assertEquals("Old", store.rulesets[1].remarks)

        val update = coordinator(store).update("sub-1", "New", "https://example.com/new.list", "My Group")
        assertTrue(update.success)
        assertEquals(listOf("keep-first", "New", "keep-last"), store.rulesets.map { it.remarks })
        assertEquals("My Group", store.rulesets[1].outboundTag)
        assertEquals(listOf("full:old.example"), store.rulesets[1].domain)
        assertEquals("New", store.subscriptions.single().name)
        assertEquals("My Group", store.subscriptions.single().outboundTag)

        val removed = coordinator(store).remove("sub-1")
        assertTrue(removed.success)
        assertEquals(listOf("keep-first", "keep-last"), store.rulesets.map { it.remarks })
        assertTrue(store.subscriptions.isEmpty())
        assertNull(store.rulesets.firstOrNull { it.ruleSubscriptionId == "sub-1" })
    }

    @Test
    fun storageFailureRestoresBothSubscriptionsAndRules() {
        val store = MemoryStore()
        store.rulesets.add(RulesetItem(remarks = "manual", domain = listOf("domain:manual.com"), outboundTag = "block"))
        val beforeSubscriptions = store.subscriptions.map { it.copy() }
        val beforeRulesets = store.rulesets.map { it.copy() }
        store.failRulesetSave = true

        val result = coordinator(store).add("Twitter", "https://example.com/twitter.list", "direct")

        assertFalse(result.success)
        assertEquals(RuleSubscriptionError.STORAGE_FAILED, result.error)
        assertEquals(beforeSubscriptions, store.subscriptions)
        assertEquals(beforeRulesets, store.rulesets)
    }
}
