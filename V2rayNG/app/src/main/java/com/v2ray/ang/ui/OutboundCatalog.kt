package com.v2ray.ang.ui

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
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

data class ProfileEntry(
    val guid: String,
    val profile: ProfileItem,
)

data class OutboundSnapshot(
    val entries: List<ProfileEntry>,
    val selected: ProfileItem?,
) {
    val profiles: List<ProfileItem> = entries.map { it.profile }
    val entriesByRemarks: Map<String, List<ProfileEntry>> = entries.groupBy { it.profile.remarks }
}

object OutboundCatalog {
    fun entries(): List<ProfileEntry> {
        return MmkvManager.decodeAllServerList().mapNotNull { guid ->
            val profile = MmkvManager.decodeServerConfig(guid) ?: return@mapNotNull null
            if (profile.remarks.isBlank()) return@mapNotNull null
            ProfileEntry(guid, profile)
        }
    }

    fun profiles(): List<ProfileItem> = entries().map { it.profile }

    fun selectedProfile(): ProfileItem? {
        return MmkvManager.getSelectServer()?.let { MmkvManager.decodeServerConfig(it) }
    }

    fun snapshot(): OutboundSnapshot {
        return OutboundSnapshot(
            entries = entries(),
            selected = selectedProfile(),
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
            val tag = profile.remarks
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
        snapshot: OutboundSnapshot,
    ): OutboundDisplay {
        return when (tag) {
            AppConfig.TAG_DIRECT -> OutboundDisplay(
                tag = tag,
                kind = OutboundKind.DIRECT,
                title = context.getString(R.string.outbound_kind_direct),
                path = context.getString(R.string.outbound_path_direct),
            )

            AppConfig.TAG_BLOCKED -> OutboundDisplay(
                tag = tag,
                kind = OutboundKind.BLOCK,
                title = context.getString(R.string.outbound_kind_block),
                path = context.getString(R.string.outbound_path_block),
            )

            AppConfig.TAG_PROXY -> {
                val defaultPath = snapshot.selected?.let { profile ->
                    describeProfile(context, profile).path
                } ?: context.getString(R.string.outbound_path_no_selected)
                OutboundDisplay(
                    tag = tag,
                    kind = OutboundKind.DEFAULT_PROXY,
                    title = context.getString(R.string.outbound_kind_proxy),
                    path = context.getString(R.string.outbound_path_default, defaultPath),
                )
            }

            else -> {
                val matches = snapshot.entriesByRemarks[tag].orEmpty()
                when {
                    matches.isEmpty() -> OutboundDisplay(
                        tag = tag,
                        kind = OutboundKind.MISSING,
                        title = context.getString(R.string.outbound_kind_missing, tag),
                        path = context.getString(R.string.outbound_path_missing),
                    )

                    matches.size > 1 -> OutboundDisplay(
                        tag = tag,
                        kind = OutboundKind.CONFLICT,
                        title = context.getString(R.string.outbound_kind_conflict, tag),
                        path = context.getString(R.string.outbound_path_conflict),
                    )

                    matches[0].profile.configType == EConfigType.CUSTOM -> OutboundDisplay(
                        tag = tag,
                        kind = OutboundKind.UNSUPPORTED,
                        title = context.getString(R.string.outbound_kind_unavailable, tag),
                        path = context.getString(R.string.outbound_path_unsupported),
                    )

                    else -> describeProfile(context, matches[0].profile)
                }
            }
        }
    }

    private fun describeProfile(
        context: Context,
        profile: ProfileItem,
    ): OutboundDisplay {
        return when (profile.configType) {
            EConfigType.CUSTOM -> OutboundDisplay(
                tag = profile.remarks,
                kind = OutboundKind.CUSTOM,
                title = context.getString(R.string.outbound_kind_custom, profile.remarks),
                path = context.getString(R.string.outbound_path_custom),
            )

            EConfigType.PROXYCHAIN -> {
                val members = profile.proxyChainProfiles.orEmpty()
                    .split(",")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                val path = if (members.size >= 2) {
                    context.getString(R.string.outbound_path_chain, members.joinToString(" → "))
                } else {
                    context.getString(R.string.outbound_path_missing)
                }
                OutboundDisplay(
                    tag = profile.remarks,
                    kind = OutboundKind.CHAIN,
                    title = context.getString(R.string.outbound_kind_chain, profile.remarks),
                    path = path,
                )
            }

            EConfigType.POLICYGROUP -> OutboundDisplay(
                tag = profile.remarks,
                kind = OutboundKind.POLICY_GROUP,
                title = context.getString(R.string.outbound_kind_policy_group, profile.remarks),
                path = context.getString(R.string.outbound_path_policy_group),
            )

            else -> OutboundDisplay(
                tag = profile.remarks,
                kind = OutboundKind.NODE,
                title = context.getString(R.string.outbound_kind_node, profile.remarks),
                path = context.getString(R.string.outbound_path_node, profile.remarks),
            )
        }
    }
}

object PolicySummary {
    fun defaultText(context: Context, selected: ProfileItem? = OutboundCatalog.selectedProfile()): String {
        selected ?: return context.getString(R.string.home_policy_default_none)
        return OutboundCatalog.describeSelected(context, selected).summary
    }

    fun ruleSummary(context: Context): String {
        val rules = MmkvManager.decodeRoutingRulesets().orEmpty()
        val enabled = rules.count { it.enabled }
        val subscriptions = MmkvManager.decodeRuleSubscriptions().size
        return context.getString(
            R.string.routing_settings_policy_rules_summary,
            rules.size,
            enabled,
            subscriptions,
        )
    }
}
