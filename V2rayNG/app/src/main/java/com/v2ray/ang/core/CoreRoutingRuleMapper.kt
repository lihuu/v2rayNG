package com.v2ray.ang.core

import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.entities.RulesetItem
import com.v2ray.ang.util.JsonUtil

/**
 * Pure mapping helpers between stored routing rulesets and core routing rules.
 */
object CoreRoutingRuleMapper {
    fun map(item: RulesetItem): V2rayConfig.RoutingBean.RulesBean {
        return JsonUtil.fromJson(JsonUtil.toJson(item), V2rayConfig.RoutingBean.RulesBean::class.java)
            ?: error("Failed to map routing rule '${item.remarks.orEmpty()}'")
    }

    /**
     * Resolves the stored outbound tag to either an outboundTag or a balancerTag.
     * Throws when a non-built-in outbound is missing so callers never silently fall back to proxy.
     */
    fun resolveOutbound(
        rule: V2rayConfig.RoutingBean.RulesBean,
        builtinTags: Set<String>,
        outboundTags: Set<String>,
        balancerTags: Set<String>,
    ) {
        val tag = rule.outboundTag
        if (tag.isNullOrBlank() || tag in builtinTags) return
        if (tag in balancerTags) {
            rule.outboundTag = null
            rule.balancerTag = tag
            return
        }
        if (tag !in outboundTags) {
            throw IllegalStateException("Outbound tag '$tag' is not available")
        }
    }
}
