package com.v2ray.ang.core

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.RulesetItem

internal sealed interface DirectCoreOutboundPlanResult {
    data class Success(val profiles: Map<String, ProfileItem>) : DirectCoreOutboundPlanResult
    data class Failure(val message: String) : DirectCoreOutboundPlanResult
}

internal sealed interface DirectCoreSnapshotResult {
    data class Success(val snapshot: DirectCoreSessionSnapshot) : DirectCoreSnapshotResult
    data class Failure(val message: String) : DirectCoreSnapshotResult
}

/**
 * Chooses between the preserved legacy-rule compatibility mapping and the independent
 * blank-rules configuration. In blank-rules mode the legacy loaders are never invoked, so old
 * routing lists, policy groups and subscription rules cannot leak into the new configuration.
 */
internal object DirectCoreConfigPlanner {
    fun createIndependentSnapshot(
        isDirectTestAvailable: Boolean,
        independentEnabled: Boolean,
        selectedGuid: String?,
        loadProfile: (String) -> ProfileItem?,
        mtu: Int,
        dnsUpstream: String,
        version: Long,
    ): DirectCoreSnapshotResult {
        if (!isDirectTestAvailable) {
            return DirectCoreSnapshotResult.Failure("direct-core: independent test package required")
        }
        if (!independentEnabled) {
            return DirectCoreSnapshotResult.Failure("direct-core: independent test mode is not enabled")
        }
        val guid = selectedGuid?.trim().orEmpty()
        if (guid.isEmpty()) {
            return DirectCoreSnapshotResult.Failure("direct-core: no profile selected")
        }
        val profile = loadProfile(guid)
            ?: return DirectCoreSnapshotResult.Failure("direct-core: selected profile unavailable")
        if (mtu !in DirectCoreProfileMapper.MIN_MTU..DirectCoreProfileMapper.MAX_MTU) {
            return DirectCoreSnapshotResult.Failure("direct-core: mtu out of range")
        }
        val upstream = DirectCoreProfileMapper.normalizeUpstreamOrNull(dnsUpstream)
            ?: return DirectCoreSnapshotResult.Failure("direct-core: literal DNS upstream is required")
        return DirectCoreSnapshotResult.Success(
            DirectCoreSessionSnapshot(
                guid = guid,
                profile = profile,
                mode = DirectCoreGateMode.BLANK_RULES,
                mtu = mtu,
                dnsUpstream = upstream,
                version = version,
            )
        )
    }

    fun prepareRuleSession(
        ruleSnapshot: DirectCoreRuleSnapshot,
        repository: DirectCoreNodeRepository,
        inspector: DirectCoreInspector,
        geositeProvider: DirectCoreGeoSiteProvider = AndroidDirectCoreGeoSiteProvider,
    ): DirectCoreSnapshotResult {
        if (ruleSnapshot.mtu !in DirectCoreProfileMapper.MIN_MTU..DirectCoreProfileMapper.MAX_MTU) {
            return DirectCoreSnapshotResult.Failure("direct-core: mtu out of range")
        }
        val upstream = DirectCoreProfileMapper.normalizeUpstreamOrNull(ruleSnapshot.dnsUpstream)
            ?: return DirectCoreSnapshotResult.Failure("direct-core: literal DNS upstream is required")
        return when (val validation = DirectCoreRuleEngine.validateCandidate(
            ruleSnapshot, repository, inspector, geositeProvider
        )) {
            is DirectCoreValidationResult.Invalid -> DirectCoreSnapshotResult.Failure(
                formatRuleValidationError(validation)
            )

            is DirectCoreValidationResult.Valid -> {
                val resolvedSnapshot = validation.snapshot ?: ruleSnapshot
                val firstGuid = resolvedSnapshot.bindings.firstOrNull()?.guid?.trim().orEmpty()
                val firstProfile = validation.profilesByGuid[firstGuid]
                if (firstGuid.isEmpty() || firstProfile == null) {
                    DirectCoreSnapshotResult.Failure("direct-core: bound node is missing or was replaced")
                } else {
                    DirectCoreSnapshotResult.Success(
                        DirectCoreSessionSnapshot(
                            guid = firstGuid,
                            profile = firstProfile,
                            mode = DirectCoreGateMode.RULE_TEXT,
                            mtu = resolvedSnapshot.mtu,
                            dnsUpstream = upstream,
                            version = resolvedSnapshot.version,
                            ruleSnapshot = resolvedSnapshot,
                            boundProfiles = validation.profilesByGuid,
                        )
                    )
                }
            }
        }
    }

    private fun formatRuleValidationError(invalid: DirectCoreValidationResult.Invalid): String {
        val report = invalid.report ?: return invalid.message
        val location = buildString {
            if (report.sourceId.isNotBlank()) append(report.sourceId)
            if (report.topLine > 0) {
                if (isNotEmpty()) append(' ')
                append("line ").append(report.topLine)
            }
            if (report.setLine > 0) {
                if (isNotEmpty()) append(' ')
                append("set line ").append(report.setLine)
            }
        }
        return if (location.isEmpty()) invalid.message else "${invalid.message} ($location)"
    }

    fun buildIndependent(
        snapshot: DirectCoreSessionSnapshot,
        endpointResolver: DirectCoreEndpointResolver? = null,
        isCancelled: () -> Boolean = { false },
        geositeProvider: DirectCoreGeoSiteProvider = AndroidDirectCoreGeoSiteProvider,
    ): DirectCoreProfileMapper.Result {
        return when (snapshot.mode) {
            DirectCoreGateMode.BLANK_RULES -> DirectCoreProfileMapper.buildBlankRulesConfig(
                profile = snapshot.profile,
                dnsUpstream = snapshot.dnsUpstream,
                mtu = snapshot.mtu,
                endpointResolver = endpointResolver,
                isCancelled = isCancelled,
            )

            DirectCoreGateMode.RULE_TEXT -> {
                val rule = snapshot.ruleSnapshot
                    ?: return DirectCoreProfileMapper.failure("direct-core: rule snapshot is required")
                if (snapshot.boundProfiles.isEmpty()) {
                    return DirectCoreProfileMapper.failure("direct-core: bound node is missing or was replaced")
                }
                DirectCoreRuleEngine.buildActivationConfig(
                    snapshot = rule,
                    profilesByGuid = snapshot.boundProfiles,
                    endpointResolver = endpointResolver,
                    isCancelled = isCancelled,
                    geositeProvider = geositeProvider,
                )
            }
        }
    }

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
