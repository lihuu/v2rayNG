package com.v2ray.ang.core

import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.entities.RulesetItem
import com.v2ray.ang.util.JsonUtil

/**
 * Pure mapping helpers between stored routing rulesets and core routing rules.
 */
object RoutingDomainInput {
    enum class MatchType {
        SUFFIX,
        EXACT,
    }

    fun hasExplicitRuleType(token: String): Boolean {
        val value = token.trim()
        if (value.isEmpty()) return false
        return value.contains(':') || value.contains('@')
    }

    fun normalize(
        raw: String?,
        matchType: MatchType,
        existing: Collection<String> = emptyList(),
    ): List<String>? {
        val tokens = raw.orEmpty()
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null

        val existingSet = existing.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val result = LinkedHashSet<String>()
        tokens.forEach { token ->
            val mapped = when {
                token in existingSet -> token
                hasExplicitRuleType(token) -> token
                matchType == MatchType.EXACT -> "full:$token"
                else -> "domain:$token"
            }
            result.add(mapped)
        }
        return result.toList()
    }
}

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
        policyGroupBalancerTags: Map<String, String>,
    ) {
        val tag = rule.outboundTag?.trim()
        if (tag.isNullOrBlank()) return
        // Route rules targeting a custom policy-group tag should hit its balancer.
        val policyGroupBalancer = policyGroupBalancerTags[tag]
        if (policyGroupBalancer != null) {
            rule.outboundTag = null
            rule.balancerTag = policyGroupBalancer
            return
        }
        if (tag in builtinTags) {
            rule.outboundTag = tag
            return
        }
        if (tag in balancerTags) {
            rule.outboundTag = null
            rule.balancerTag = tag
            return
        }
        if (tag !in outboundTags) {
            throw IllegalStateException("Outbound tag '$tag' is not available")
        }
        rule.outboundTag = tag
    }
}
