package com.v2ray.ang.core

import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType

/**
 * Pure helpers for saved PROXYCHAIN profiles.
 *
 * Stored format (`proxyChainProfiles`) keeps the user-visible path order:
 * first item = airport first hop, last item = ISP landing hop.
 *
 * Runtime Xray config keeps the existing dialerProxy semantics:
 * the last saved hop is the entry outbound and its `dialerProxy` points to
 * the previous hop, so traffic actually travels firstHop -> ... -> lastHop.
 */
object CoreProxyChainSupport {
    private val invalidMemberTypes = setOf(
        EConfigType.CUSTOM,
        EConfigType.POLICYGROUP,
        EConfigType.PROXYCHAIN,
    )

    fun parseMemberRemarks(raw: String?): List<String> {
        if (raw.isNullOrBlank()) {
            error("Proxy chain has no members")
        }
        val members = raw.split(",").map { it.trim() }
        if (members.any { it.isEmpty() }) {
            error("Proxy chain contains an empty member")
        }
        if (members.size < 2) {
            error("Proxy chain requires at least 2 valid profiles, but only ${members.size} found")
        }
        return members
    }

    /**
     * Resolves saved chain members in stored order (first hop -> last hop).
     * Missing or invalid members fail explicitly instead of silently shortening the chain.
     */
    fun resolveChainMembers(
        chainTag: String?,
        raw: String?,
        lookup: (String) -> ProfileItem?,
        validate: (ProfileItem) -> String? = ::defaultMemberError,
    ): List<ProfileItem> {
        val owner = chainTag?.takeIf { it.isNotBlank() } ?: "proxy-chain"
        return parseMemberRemarks(raw).map { remark ->
            val profile = lookup(remark)
                ?: error("Proxy chain '$owner' is missing member '$remark'")
            val reason = validate(profile)
            if (reason != null) {
                error("Proxy chain '$owner' has invalid member '$remark': $reason")
            }
            profile
        }
    }

    fun defaultMemberError(profile: ProfileItem): String? {
        if (profile.configType in invalidMemberTypes) {
            return "unsupported member type ${profile.configType}"
        }
        if (profile.server.isNullOrBlank()) {
            return "server address is empty"
        }
        return null
    }

    /**
     * Existing core order: last saved hop is the outbound entry, earlier hops are dialed through.
     */
    fun dialerOrder(savedMembers: List<ProfileItem>): List<ProfileItem> {
        return savedMembers.reversed()
    }

    fun linkDialerProxy(outbounds: List<V2rayConfig.OutboundBean>) {
        for (index in 0 until outbounds.size - 1) {
            outbounds[index].ensureSockopt().dialerProxy = outbounds[index + 1].tag
        }
    }

    /**
     * Builds outbounds for a saved chain using a caller-provided converter.
     * All members are converted eagerly; conversion failure never shortens the chain.
     */
    fun buildChainOutbounds(
        chainTag: String,
        savedMembers: List<ProfileItem>,
        convert: (ProfileItem) -> V2rayConfig.OutboundBean?,
        existingTags: Set<String>,
        existingBalancerTags: Set<String> = emptySet(),
    ): List<V2rayConfig.OutboundBean> {
        if (chainTag.isBlank()) {
            error("Proxy chain tag is empty")
        }
        if (chainTag in existingTags || chainTag in existingBalancerTags) {
            error("Outbound tag '$chainTag' conflicts with an existing outbound or balancer")
        }
        if (savedMembers.size < 2) {
            error("Proxy chain '$chainTag' requires at least 2 valid profiles, but only ${savedMembers.size} found")
        }

        val outbounds = dialerOrder(savedMembers).map { profile ->
            convert(profile) ?: error("Could not convert chain member '${profile.remarks}' to outbound")
        }

        val usedTags = existingTags.toMutableSet()
        outbounds[0].tag = chainTag
        usedTags.add(chainTag)
        for (index in 1 until outbounds.size) {
            var candidate = "$chainTag#$index"
            while (candidate in usedTags || candidate in existingBalancerTags) {
                candidate += "#"
            }
            outbounds[index].tag = candidate
            usedTags.add(candidate)
        }
        linkDialerProxy(outbounds)
        return outbounds
    }
}
