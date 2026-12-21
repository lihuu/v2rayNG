package com.v2ray.ang.core

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.CoreConfigContext
import com.v2ray.ang.dto.entities.ProfileEntry
import com.v2ray.ang.enums.BalancerStrategyType
import com.v2ray.ang.enums.CoreResolvedType
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isComplexType
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.util.LogUtil

/**
 * Build runtime context from the selected profile.
 *
 * All outbound type analysis is completed here for both the selected profile
 * and routing targets. Custom profiles are returned immediately without
 * entering the normal analysis flow.
 */
object CoreConfigContextBuilder {

    /**
     * Load one profile and produce a fully analyzed context.
     *
     * Null is returned only when the selected profile cannot be loaded.
     */
    fun build(context: Context, guid: String): CoreConfigContext? {
        val config = MmkvManager.decodeServerConfig(guid) ?: return null

        // CUSTOM: return immediately — CoreConfigManager handles this path on its own.
        if (config.configType == EConfigType.CUSTOM) {
            return CoreConfigContext(context = context, guid = guid, isCustom = true)
        }

        // Step 1: Resolve the main outbound (always tag = TAG_PROXY).
        val primaryResolvedOutbound = resolveOutbound(
            AppConfig.TAG_PROXY,
            ProfileEntry(guid, config),
            allowGroupChain = true,
        ) ?: run {
            LogUtil.e(AppConfig.TAG, "Failed to resolve main outbound for '${config.remarks}'")
            return null
        }

        // Step 2: Resolve all non-builtin routing outbound tags.
        val routingResolvedOutbounds = resolveRoutingOutbounds()
        val resolvedOutbounds = listOf(primaryResolvedOutbound) + routingResolvedOutbounds
        val fallbackResolvedOutbounds = resolveFallbackOutbounds(resolvedOutbounds)
        val routingDomainRules = collectRoutingDomainRulesForDns()
        val routingRegion = calculateRoutingRegionForDns()

        return CoreConfigContext(
            context = context,
            guid = guid,
            routingRegion = routingRegion,
            resolvedOutbounds = resolvedOutbounds + fallbackResolvedOutbounds,
            routingDomainRules = routingDomainRules,
        )
    }

    /**
     * Resolve one outbound target into a normalized outbound entry.
     *
     * Custom profiles are ignored at this stage and produce no entry.
     */
    private fun resolveOutbound(
        tag: String,
        entry: ProfileEntry,
        allowGroupChain: Boolean,
    ): CoreConfigContext.ResolvedOutbound? {
        if (entry.profile.configType == EConfigType.CUSTOM) {
            return null
        }

        val (resolvedEntries, resolvedType) = when (entry.profile.configType) {
            EConfigType.POLICYGROUP -> {
                val members = resolvePolicyGroupEntries(entry)
                if (members.isEmpty()) {
                    error("Policy group '${entry.profile.remarks}' has no valid outbounds")
                }
                Pair(members, CoreResolvedType.POLICYGROUP)
            }

            EConfigType.PROXYCHAIN -> Pair(
                resolveProxyChainEntries(entry),
                CoreResolvedType.PROXYCHAIN,
            )

            else -> {
                // A routing rule bound to a normal node stays single-hop, even when that node's
                // subscription uses entry/exit group chaining for the main profile.
                val chainEntries = if (allowGroupChain) {
                    resolveProxyChainEntriesFromGroup(entry)
                } else {
                    listOf(entry)
                }
                val type = if (chainEntries.size <= 1) CoreResolvedType.NORMAL else CoreResolvedType.PROXYCHAIN
                Pair(chainEntries, type)
            }
        }

        return CoreConfigContext.ResolvedOutbound(
            tag = tag,
            entry = entry,
            resolvedEntries = resolvedEntries,
            resolvedType = resolvedType,
        )
    }

    /**
     * Resolve non-builtin routing targets from enabled rules.
     * Missing, duplicate or invalid targets fail explicitly instead of falling back to proxy.
     */
    private fun resolveRoutingOutbounds(): List<CoreConfigContext.ResolvedOutbound> {
        val rulesetItems = MmkvManager.decodeRoutingRulesets() ?: return emptyList()
        val resolvedOutbounds = mutableListOf<CoreConfigContext.ResolvedOutbound>()

        rulesetItems
            .filter { it.enabled }
            .mapNotNull { rule -> rule.outboundTag.trim().takeIf { tag -> tag.isNotEmpty() } }
            .filter { tag -> tag !in AppConfig.BUILTIN_OUTBOUND_TAGS }
            .distinct()
            .forEach { tag ->
                val matches = SettingsManager.getProfileEntriesViaRemarks(tag)
                if (matches.isEmpty()) {
                    error("Outbound tag '$tag' is not available")
                }
                if (matches.size > 1) {
                    error("Outbound tag '$tag' matches multiple profiles; rename duplicates")
                }
                val resolvedOutbound = resolveOutbound(
                    tag = tag,
                    entry = matches.single(),
                    allowGroupChain = false,
                ) ?: error("Outbound tag '$tag' is not available")
                if (resolvedOutbound.resolvedEntries.isEmpty()) {
                    error("Outbound tag '$tag' resolved to no valid outbounds")
                }
                resolvedOutbounds.add(resolvedOutbound)
                LogUtil.d(
                    AppConfig.TAG,
                    "Resolved routing outbound: tag='$tag', type='${resolvedOutbound.resolvedType}', profiles=${resolvedOutbound.resolvedEntries.size}"
                )
            }

        return resolvedOutbounds
    }

    private fun resolvePolicyGroupEntries(entry: ProfileEntry): List<ProfileEntry> {
        try {
            val serverList = MmkvManager.decodeAllServerList()
            return serverList
                .asSequence()
                .mapNotNull { id -> MmkvManager.decodeServerConfig(id)?.let { ProfileEntry(id, it) } }
                .filter {
                    val subscriptionId = entry.profile.policyGroupSubscriptionId
                    if (subscriptionId.isNullOrBlank()) {
                        true
                    } else {
                        it.profile.subscriptionId == subscriptionId
                    }
                }
                .filter {
                    val filter = entry.profile.policyGroupFilter
                    if (filter.isNullOrBlank()) {
                        true
                    } else {
                        try {
                            Regex(filter).containsMatchIn(it.profile.remarks)
                        } catch (_: Exception) {
                            it.profile.remarks.contains(filter)
                        }
                    }
                }
                .filter { it.profile.server.isNotNullEmpty() }
                .filter { !it.profile.configType.isComplexType() }
                .toList()
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to resolve policy group profiles for '${entry.profile.remarks}'", e)
            return emptyList()
        }
    }

    // Legacy proxyChainProfiles is migrated at startup; keep this fallback until restored backups
    // from before configVersion 4 are no longer supported.
    @Suppress("DEPRECATION")
    private fun resolveProxyChainEntries(entry: ProfileEntry): List<ProfileEntry> {
        val owner = entry.profile.remarks
        val memberRemarks = CoreProxyChainSupport.parseMemberRemarks(
            entry.profile.proxyChainProfileList,
            entry.profile.proxyChainProfiles,
        )
        val savedEntries = memberRemarks.map { remark ->
            val matches = SettingsManager.getProfileEntriesViaRemarks(remark)
            if (matches.size > 1) {
                error("Proxy chain '$owner' has duplicate member name '$remark'")
            }
            val found = matches.singleOrNull()
                ?: error("Proxy chain '$owner' is missing member '$remark'")
            val reason = CoreProxyChainSupport.defaultMemberError(found.profile)
            if (reason != null) {
                error("Proxy chain '$owner' has invalid member '$remark': $reason")
            }
            found
        }
        return CoreProxyChainSupport.dialerOrder(savedEntries)
    }

    /**
     * Resolve chain nodes from subscription neighbors in order: next, current, prev.
     *
     * When no chain is available, return a single-node result.
     */
    private fun resolveProxyChainEntriesFromGroup(entry: ProfileEntry): List<ProfileEntry> {
        if (entry.profile.subscriptionId.isEmpty()) {
            return listOf(entry)
        }

        try {
            val subItem = MmkvManager.decodeSubscription(entry.profile.subscriptionId) ?: return listOf(entry)
            val resolved = mutableListOf<ProfileEntry>()
            SettingsManager.getProfileEntryViaRemarks(subItem.nextProfile)?.let { resolved.add(it) }
            resolved.add(entry)
            SettingsManager.getProfileEntryViaRemarks(subItem.prevProfile)?.let { resolved.add(it) }
            return resolved
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to resolve proxy chain from group for '${entry.profile.remarks}'", e)
            return listOf(entry)
        }
    }

    /**
     * Collect enabled routing domain rules in original order for DNS segmentation.
     *
     * outbounds are normalized into three tags only: proxy / direct / block.
     */
    private fun collectRoutingDomainRulesForDns(): List<CoreConfigContext.RoutingDomainRule> {
        val rulesetItems = MmkvManager.decodeRoutingRulesets() ?: return emptyList()
        val result = mutableListOf<CoreConfigContext.RoutingDomainRule>()

        rulesetItems
            .asSequence()
            .filter { it.appliesToAllApps }
            .filter { !it.domain.isNullOrEmpty() }
            .forEach { rule ->
                val normalizedOutboundTag = when (rule.outboundTag) {
                    AppConfig.TAG_DIRECT -> AppConfig.TAG_DIRECT
                    AppConfig.TAG_BLOCKED -> AppConfig.TAG_BLOCKED
                    else -> AppConfig.TAG_PROXY
                }
                result.add(
                    CoreConfigContext.RoutingDomainRule(
                        domain = rule.domain.orEmpty(),
                        outboundTag = normalizedOutboundTag
                    )
                )
            }

        return result
    }

    private fun calculateRoutingRegionForDns(): String? {
        val rulesetItems = MmkvManager.decodeRoutingRulesets()?.filter { it.appliesToAllApps } ?: return null
        if (rulesetItems.size < 2) {
            return null
        }

        val (secondLast, last) = rulesetItems.takeLast(2).let {
            it.getOrNull(0) to it.getOrNull(1)
        }
        if (secondLast?.outboundTag != AppConfig.TAG_DIRECT
            || last?.outboundTag != AppConfig.TAG_DIRECT
        ) {
            return null
        }
        val secondLastValue = secondLast.ip?.takeIf { it.size == 1 && it[0].startsWith("geoip:") }?.get(0)?.substringAfter("geoip:")
        val lastValue = last.domain?.takeIf { it.size == 1 && it[0].startsWith("geosite:") }?.get(0)?.substringAfter("geosite:")
        val region = if (secondLastValue != null && lastValue != null) {
            if (secondLastValue == lastValue) {
                secondLastValue
            } else {
                null
            }
        } else {
            null
        }
        return region
    }

    /**
     * Resolve and collect fallback outbounds from all POLICYGROUP nodes.
     *
     * Fallback targets must not overlap with already resolved tags or builtin tags.
     */
    private fun resolveFallbackOutbounds(resolvedOutbounds: List<CoreConfigContext.ResolvedOutbound>): List<CoreConfigContext.ResolvedOutbound> {
        return resolvedOutbounds
            .asSequence()
            .filter { it.resolvedType == CoreResolvedType.POLICYGROUP }
            .filter { BalancerStrategyType.from(it.entry.profile.policyGroupType).supportsObservatory && it.entry.profile.policyGroupTestOutbounds != false }
            .mapNotNull { it.entry.profile.policyGroupFallbackTag }
            .filter { it !in AppConfig.BUILTIN_OUTBOUND_TAGS && resolvedOutbounds.none { outbound -> outbound.tag == it } }
            .distinct()
            .mapNotNull { tag ->
                SettingsManager.getProfileEntryViaRemarks(tag)
                    ?.takeUnless { it.profile.configType == EConfigType.CUSTOM || it.profile.configType == EConfigType.POLICYGROUP }
                    ?.let { resolveOutbound(tag, it, allowGroupChain = false) }
            }
            .toList()
    }
}
