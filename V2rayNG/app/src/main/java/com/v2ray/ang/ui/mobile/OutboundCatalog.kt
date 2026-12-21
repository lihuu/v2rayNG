package com.v2ray.ang.ui.mobile

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.ProfileEntry
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.MmkvManager

enum class OutboundKind {
    DEFAULT_PROXY,
    DIRECT,
    BLOCK,
    NODE,
    CHAIN,
    POLICY_GROUP,
    CUSTOM,
    MISSING,
    CONFLICT,
    UNSUPPORTED,
}

data class OutboundDisplay(
    val tag: String,
    val kind: OutboundKind,
    val title: String,
    val path: String,
) {
    val summary: String
        get() = "$title · $path"
}

data class OutboundSnapshot(
    val entries: List<ProfileEntry> = emptyList(),
    val selected: ProfileItem? = null,
) {
    val entriesByRemarks: Map<String, List<ProfileEntry>> =
        entries.groupBy { it.profile.remarks.trim() }
}

data class PolicyOverview(
    val snapshot: OutboundSnapshot = OutboundSnapshot(),
    val totalRules: Int = 0,
    val enabledRules: Int = 0,
    val subscriptionCount: Int = 0,
    val chains: List<ProfileEntry> = emptyList(),
)

object OutboundCatalog {
    fun entries(): List<ProfileEntry> {
        return MmkvManager.decodeAllServerList().mapNotNull { guid ->
            val profile = MmkvManager.decodeServerConfig(guid) ?: return@mapNotNull null
            if (profile.remarks.isBlank()) return@mapNotNull null
            ProfileEntry(guid, profile)
        }
    }

    fun selectedProfile(): ProfileItem? {
        return MmkvManager.getSelectServer()?.let { MmkvManager.decodeServerConfig(it) }
    }

    fun snapshot(): OutboundSnapshot {
        return OutboundSnapshot(
            entries = entries(),
            selected = selectedProfile(),
        )
    }

    fun overview(): PolicyOverview {
        val snapshot = snapshot()
        val rules = MmkvManager.decodeRoutingRulesets().orEmpty()
        return PolicyOverview(
            snapshot = snapshot,
            totalRules = rules.size,
            enabledRules = rules.count { it.enabled },
            subscriptionCount = MmkvManager.decodeRuleSubscriptions().size,
            chains = snapshot.entries.filter { it.profile.configType == EConfigType.PROXYCHAIN },
        )
    }

    fun choices(context: Context, snapshot: OutboundSnapshot = snapshot()): List<OutboundDisplay> {
        val result = mutableListOf<OutboundDisplay>()
        result.add(describe(context, AppConfig.TAG_PROXY, snapshot))
        result.add(describe(context, AppConfig.TAG_DIRECT, snapshot))
        result.add(describe(context, AppConfig.TAG_BLOCKED, snapshot))

        val seen = mutableSetOf<String>()
        val ordered = snapshot.entries.sortedBy { entry ->
            when (entry.profile.configType) {
                EConfigType.PROXYCHAIN -> 0
                EConfigType.POLICYGROUP -> 2
                else -> 1
            }
        }
        ordered.forEach { entry ->
            val profile = entry.profile
            val tag = profile.remarks.trim()
            if (tag in AppConfig.BUILTIN_OUTBOUND_TAGS || !seen.add(tag)) return@forEach
            if (profile.configType == EConfigType.CUSTOM) return@forEach
            if (snapshot.entriesByRemarks[tag].orEmpty().size != 1) return@forEach
            result.add(describeProfile(context, profile))
        }
        return result
    }

    fun describeSelected(context: Context, selected: ProfileItem): OutboundDisplay {
        return describeProfile(context, selected)
    }

    fun describe(
        context: Context,
        tag: String,
        snapshot: OutboundSnapshot = snapshot(),
    ): OutboundDisplay {
        val cleanTag = tag.trim()
        return when (cleanTag) {
            AppConfig.TAG_DIRECT -> OutboundDisplay(
                tag = cleanTag,
                kind = OutboundKind.DIRECT,
                title = context.getString(R.string.outbound_kind_direct),
                path = context.getString(R.string.outbound_path_direct),
            )

            AppConfig.TAG_BLOCKED -> OutboundDisplay(
                tag = cleanTag,
                kind = OutboundKind.BLOCK,
                title = context.getString(R.string.outbound_kind_block),
                path = context.getString(R.string.outbound_path_block),
            )

            AppConfig.TAG_PROXY, "" -> {
                val defaultPath = snapshot.selected?.let { profile ->
                    describeProfile(context, profile).path
                } ?: context.getString(R.string.outbound_path_no_selected)
                OutboundDisplay(
                    tag = AppConfig.TAG_PROXY,
                    kind = OutboundKind.DEFAULT_PROXY,
                    title = context.getString(R.string.outbound_kind_proxy),
                    path = context.getString(R.string.outbound_path_default, defaultPath),
                )
            }

            else -> {
                val matches = snapshot.entriesByRemarks[cleanTag].orEmpty()
                when {
                    matches.isEmpty() -> OutboundDisplay(
                        tag = cleanTag,
                        kind = OutboundKind.MISSING,
                        title = context.getString(R.string.outbound_kind_missing, cleanTag),
                        path = context.getString(R.string.outbound_path_missing),
                    )

                    matches.size > 1 -> OutboundDisplay(
                        tag = cleanTag,
                        kind = OutboundKind.CONFLICT,
                        title = context.getString(R.string.outbound_kind_conflict, cleanTag),
                        path = context.getString(R.string.outbound_path_conflict),
                    )

                    matches[0].profile.configType == EConfigType.CUSTOM -> OutboundDisplay(
                        tag = cleanTag,
                        kind = OutboundKind.UNSUPPORTED,
                        title = context.getString(R.string.outbound_kind_unavailable, cleanTag),
                        path = context.getString(R.string.outbound_path_unsupported),
                    )

                    else -> describeProfile(context, matches[0].profile)
                }
            }
        }
    }

    // Legacy proxyChainProfiles is migrated at startup; keep display fallback until restored
    // backups from before configVersion 4 are no longer supported.
    @Suppress("DEPRECATION")
    private fun chainMembers(profile: ProfileItem): List<String> {
        val saved = profile.proxyChainProfileList
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        if (saved.isNotEmpty()) return saved
        return profile.proxyChainProfiles.orEmpty()
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun describeProfile(
        context: Context,
        profile: ProfileItem,
    ): OutboundDisplay {
        val tag = profile.remarks.trim()
        return when (profile.configType) {
            EConfigType.CUSTOM, EConfigType.CUSTOM_OUTBOUND -> OutboundDisplay(
                tag = tag,
                kind = OutboundKind.CUSTOM,
                title = context.getString(R.string.outbound_kind_custom, tag),
                path = context.getString(R.string.outbound_path_custom),
            )

            EConfigType.PROXYCHAIN -> {
                val members = chainMembers(profile)
                val path = if (members.size >= 2) {
                    context.getString(R.string.outbound_path_chain, members.joinToString(" → "))
                } else {
                    context.getString(R.string.outbound_path_missing)
                }
                OutboundDisplay(
                    tag = tag,
                    kind = OutboundKind.CHAIN,
                    title = context.getString(R.string.outbound_kind_chain, tag),
                    path = path,
                )
            }

            EConfigType.POLICYGROUP -> OutboundDisplay(
                tag = tag,
                kind = OutboundKind.POLICY_GROUP,
                title = context.getString(R.string.outbound_kind_policy_group, tag),
                path = context.getString(R.string.outbound_path_policy_group),
            )

            else -> OutboundDisplay(
                tag = tag,
                kind = OutboundKind.NODE,
                title = context.getString(R.string.outbound_kind_node, tag),
                path = context.getString(R.string.outbound_path_node, tag),
            )
        }
    }
}

object PolicySummary {
    fun defaultText(context: Context, selected: ProfileItem? = OutboundCatalog.selectedProfile()): String {
        selected ?: return context.getString(R.string.home_policy_default_none)
        return OutboundCatalog.describeSelected(context, selected).summary
    }

    fun homeRulesText(context: Context, overview: PolicyOverview): String {
        return context.getString(
            R.string.home_policy_rules_line,
            overview.enabledRules,
            overview.subscriptionCount,
        )
    }

    fun routingRulesText(context: Context, overview: PolicyOverview): String {
        return context.getString(
            R.string.routing_settings_policy_rules_summary,
            overview.enabledRules,
            overview.totalRules,
            overview.subscriptionCount,
        )
    }
}
