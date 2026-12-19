package com.v2ray.ang.core

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType

/**
 * Pure outbound assembly for routing rulesets.
 * Keeps single nodes independent and builds saved PROXYCHAIN profiles as real dialerProxy chains.
 */
object CoreCustomOutboundBuilder {
    fun validateTagAvailable(
        tag: String,
        existingOutboundTags: Set<String>,
        existingBalancerTags: Set<String>,
    ) {
        if (tag.isBlank()) {
            error("Outbound tag is empty")
        }
        if (tag in AppConfig.BUILTIN_OUTBOUND_TAGS) {
            error("Outbound tag '$tag' conflicts with a built-in outbound")
        }
        if (tag in existingOutboundTags || tag in existingBalancerTags) {
            error("Outbound tag '$tag' conflicts with an existing outbound or balancer")
        }
    }

    /**
     * Appends one custom rule outbound and returns the newly added outbounds.
     * For PROXYCHAIN, validates all members and builds the full chain in core dialer order.
     * For normal profiles, only that profile is appended and existing outbounds stay untouched.
     */
    fun appendCustomOutbound(
        existingOutbounds: MutableList<V2rayConfig.OutboundBean>,
        existingBalancerTags: Set<String>,
        tag: String,
        profile: ProfileItem,
        lookup: (String) -> ProfileItem?,
        convert: (ProfileItem) -> V2rayConfig.OutboundBean?,
        validateMember: (ProfileItem) -> String? = CoreProxyChainSupport::defaultMemberError,
    ): List<V2rayConfig.OutboundBean> {
        val existingTags = existingOutbounds.mapTo(mutableSetOf()) { it.tag }
        validateTagAvailable(tag, existingTags, existingBalancerTags)

        return when (profile.configType) {
            EConfigType.POLICYGROUP -> error("Policy group '$tag' must be injected with its group balancer")
            EConfigType.PROXYCHAIN -> {
                val savedMembers = CoreProxyChainSupport.resolveChainMembers(
                    chainTag = tag,
                    raw = profile.proxyChainProfiles,
                    lookup = lookup,
                    validate = validateMember,
                )
                val chainOutbounds = CoreProxyChainSupport.buildChainOutbounds(
                    chainTag = tag,
                    savedMembers = savedMembers,
                    convert = convert,
                    existingTags = existingTags,
                    existingBalancerTags = existingBalancerTags,
                )
                existingOutbounds.addAll(chainOutbounds)
                chainOutbounds
            }

            else -> {
                val outbound = convert(profile)
                    ?: error("Could not convert profile '$tag' to outbound")
                outbound.tag = tag
                existingOutbounds.add(outbound)
                listOf(outbound)
            }
        }
    }
}
