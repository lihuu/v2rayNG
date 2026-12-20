package com.v2ray.ang.core

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.RulesetItem

internal sealed interface DirectCoreOutboundPlanResult {
    data class Success(val profiles: Map<String, ProfileItem>) : DirectCoreOutboundPlanResult
    data class Failure(val message: String) : DirectCoreOutboundPlanResult
}

/**
 * Chooses between the preserved legacy-rule compatibility mapping and the independent
 * blank-rules configuration. In blank-rules mode the legacy loaders are never invoked, so old
 * routing lists, policy groups and subscription rules cannot leak into the new configuration.
 */
internal object DirectCoreConfigPlanner {
    fun build(
        profile: ProfileItem,
        blankRules: Boolean,
        dnsUpstream: String,
        mtu: Int,
        loadLegacyRules: () -> List<RulesetItem>,
        resolveOutboundProfiles: (List<RulesetItem>, ProfileItem) -> DirectCoreOutboundPlanResult,
        endpointResolver: DirectCoreEndpointResolver? = null,
        isCancelled: () -> Boolean = { false },
    ): DirectCoreProfileMapper.Result {
        if (blankRules) {
            return DirectCoreProfileMapper.buildBlankRulesConfig(
                profile = profile,
                dnsUpstream = dnsUpstream,
                mtu = mtu,
                endpointResolver = endpointResolver,
                isCancelled = isCancelled,
            )
        }
        val rules = loadLegacyRules()
        val outboundProfiles = when (val resolved = resolveOutboundProfiles(rules, profile)) {
            is DirectCoreOutboundPlanResult.Success -> resolved.profiles
            is DirectCoreOutboundPlanResult.Failure -> return DirectCoreProfileMapper.failure(resolved.message)
        }
        return DirectCoreProfileMapper.buildConfig(
            profile = profile,
            rules = rules,
            outboundProfiles = outboundProfiles,
            dnsUpstream = dnsUpstream,
            mtu = mtu,
            endpointResolver = endpointResolver,
            isCancelled = isCancelled,
        )
    }

    fun resolveLegacyOutboundProfiles(
        rules: List<RulesetItem>,
        selectedProfile: ProfileItem,
        lookupProfiles: (String) -> List<ProfileItem>,
    ): DirectCoreOutboundPlanResult {
        val outboundProfiles = mutableMapOf<String, ProfileItem>()
        val selectedTag = selectedProfile.remarks.trim()
        for (rule in rules) {
            if (!rule.enabled) continue
            val tag = rule.outboundTag.trim()
            if (tag.isEmpty()
                || tag == AppConfig.TAG_PROXY
                || tag == AppConfig.TAG_DIRECT
                || tag == AppConfig.TAG_BLOCKED
                || tag == selectedTag
                || outboundProfiles.containsKey(tag)
            ) continue
            val matches = lookupProfiles(tag)
            if (matches.size != 1) {
                return DirectCoreOutboundPlanResult.Failure("direct-core: rule outbound is unsupported")
            }
            outboundProfiles[tag] = matches.single()
        }
        return DirectCoreOutboundPlanResult.Success(outboundProfiles)
    }
}
