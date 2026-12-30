package com.v2ray.ang.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.RulesetItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.NetworkType
import java.util.Base64
import java.util.Locale

/**
 * Pure mapping from a saved node profile and the existing local routing rules to the
 * optional direct-core v2 JSON contract.
 *
 * This adapter deliberately does not translate unsupported protocols, transports,
 * security settings or rule conditions. Callers must fail explicitly instead of
 * falling back to Xray or direct connectivity.
 */
internal object DirectCoreProfileMapper {
    const val DEFAULT_DNS_TTL_SECONDS = 60
    const val MIN_MTU = 1280
    const val MAX_MTU = 9000
    const val MIN_DNS_TTL_SECONDS = 1
    const val MAX_DNS_TTL_SECONDS = 86400
    const val DNS_RESOLUTION_TIMEOUT_MS = 4_000L

    private const val PRIMARY_OUTBOUND = "primary"
    private const val MAX_TEXT_RULES = 100000
    private const val MAX_TEXT_BYTES = 16 * 1024 * 1024
    private const val MAX_CONFIG_BYTES = 1024 * 1024

    private val allowedFingerprints = setOf(
        "chrome", "chrome_psk", "chrome_psk_shuffle", "chrome_padding_psk_shuffle",
        "chrome_pq", "chrome_pq_psk", "firefox", "edge", "safari", "360", "qq",
        "ios", "android", "random", "randomized",
    )

    sealed interface Result {
        data class Success(val json: String) : Result
        data class Failure(val message: String) : Result
    }

    fun failure(message: String): Result.Failure = Result.Failure(message)

    /**
     * Independent blank-rules configuration: the selected profile is the only outbound and the
     * rule text contains only FINAL to that primary outbound. It accepts no legacy rules or
     * policy groups so old routing data cannot affect this mode.
     */
    fun buildBlankRulesConfig(
        profile: ProfileItem,
        dnsUpstream: String,
        mtu: Int,
        dnsTtlSeconds: Int = DEFAULT_DNS_TTL_SECONDS,
        endpointResolver: DirectCoreEndpointResolver? = null,
        isCancelled: () -> Boolean = { false },
    ): Result = buildConfig(
        profile = profile,
        rules = emptyList(),
        outboundProfiles = emptyMap(),
        dnsUpstream = dnsUpstream,
        mtu = mtu,
        dnsTtlSeconds = dnsTtlSeconds,
        endpointResolver = endpointResolver,
        isCancelled = isCancelled,
    )

    /**
     * Independent text-rule configuration. The snapshot supplies rule text, local set bodies and
     * explicit alias -> stable node GUID bindings; node credentials are mapped from the resolved
     * profile map only and never appear in the snapshot. Preflight may keep domain endpoints
     * unresolved so the kernel reports pending_resolution without any network access.
     */
    fun buildRuleTextConfig(
        ruleText: String,
        ruleSets: List<DirectCoreRuleSet>,
        bindings: List<DirectCorePolicyBinding>,
        profilesByGuid: Map<String, ProfileItem>,
        dnsUpstream: String,
        mtu: Int,
        dnsTtlSeconds: Int = DEFAULT_DNS_TTL_SECONDS,
        allowUnresolvedServer: Boolean = false,
        endpointResolver: DirectCoreEndpointResolver? = null,
        isCancelled: () -> Boolean = { false },
        ruleSetFiles: List<DirectCoreRuleSetFile> = emptyList(),
        fakeIP: Boolean = true,
        sniffing: Boolean = false,
        fragment: Boolean = false,
        remoteDns: String = "1.1.1.1:53",
        mux: Boolean = false,
    ): Result {
        if (mtu !in MIN_MTU..MAX_MTU) return failure("direct-core: mtu out of range")
        if (dnsTtlSeconds !in MIN_DNS_TTL_SECONDS..MAX_DNS_TTL_SECONDS) {
            return failure("direct-core: dns ttl out of range")
        }
        val upstream = normalizeUpstreamOrNull(dnsUpstream)
            ?: return failure("direct-core: dns upstream must be a literal IP with port")
        val remote = normalizeUpstreamOrNull(remoteDns)
            ?: return failure("direct-core: remote DNS must be a literal IP with port")
        if (bindings.isEmpty()) return failure("direct-core: at least one policy binding is required")

        val outbounds = JsonArray()
        val groups = JsonObject()
        val resolvedHosts = mutableMapOf<String, String>()
        val guidToOutbound = linkedMapOf<String, String>()
        val seenAliases = mutableSetOf<String>()
        for (binding in bindings) {
            val alias = binding.alias.trim()
            if (alias.isEmpty()) return failure("direct-core: policy alias is required")
            val lowAlias = alias.lowercase(Locale.ROOT)
            if (lowAlias == "direct" || lowAlias == "reject" || lowAlias == "final") {
                return failure("direct-core: policy alias conflicts with a reserved name")
            }
            if (!seenAliases.add(lowAlias)) return failure("direct-core: duplicate policy alias")
            val guid = binding.guid.trim()
            if (guid.isEmpty()) return failure("direct-core: policy binding requires a stable node GUID")
            val outboundName = guidToOutbound.getOrPut(guid) {
                val target = profilesByGuid[guid]
                    ?: return failure("direct-core: bound node is missing or was replaced")
                val name = "node-${guidToOutbound.size + 1}"
                val hopGuids = if (target.configType == EConfigType.PROXYCHAIN) {
                    target.proxyChainProfileList?.takeIf { it.size == 2 && it.distinct().size == it.size }
                        ?: return failure("direct-core: invalid proxy chain members")
                } else listOf(guid)
                var previous: String? = null
                for ((index, hopGuid) in hopGuids.withIndex()) {
                    val hop = profilesByGuid[hopGuid] ?: return failure("direct-core: missing chain member")
                    val hopName = if (index == hopGuids.lastIndex) name else "$name-hop-${index + 1}"
                    when (val mapped = mapOutbound(
                        profile = hop,
                        name = hopName,
                        endpointResolver = endpointResolver,
                        resolvedHosts = resolvedHosts,
                        isCancelled = isCancelled,
                        // Inner endpoint names are resolved by the preceding proxy, never
                        // by the phone's physical DNS (activation validates Via graph).
                        allowUnresolvedServer = allowUnresolvedServer || previous != null,
                    )) {
                        is OutboundResult.Success -> {
                            previous?.let { mapped.json.addProperty("via", it) }
                            outbounds.add(mapped.json)
                        }
                        is OutboundResult.Failure -> return failure(mapped.message)
                    }
                    previous = hopName
                }
                name
            }
            if (seenAliases.any { it != lowAlias && it == outboundName.lowercase(Locale.ROOT) }) {
                return failure("direct-core: policy alias conflicts with a node outbound")
            }
            groups.addProperty(alias, outboundName)
        }

        val ruleSetsObject = JsonObject()
        val ruleSetFilesObject = JsonObject()
        val seenSetIds = mutableSetOf<String>()
        for (set in ruleSets) {
            val id = set.id.trim()
            if (id.isEmpty() || id.any { it.isISOControl() }) {
                return failure("direct-core: invalid rule set id")
            }
            if (!seenSetIds.add(id.lowercase(Locale.ROOT))) return failure("direct-core: duplicate rule set id")
            if (!set.enabled) continue
            ruleSetsObject.addProperty(id, set.body)
        }
        for (file in ruleSetFiles) {
            val id = file.id.trim()
            if (id.isEmpty() || id.any { it.isISOControl() }) {
                return failure("direct-core: invalid rule set file id")
            }
            if (!seenSetIds.add(id.lowercase(Locale.ROOT))) {
                return failure("direct-core: duplicate rule set id")
            }
            val path = file.path.trim()
            val sha = file.sha256.trim().lowercase(Locale.ROOT)
            if (path.isEmpty() || path.any { it.isISOControl() }) {
                return failure("direct-core: invalid rule set file path")
            }
            if (sha.length != 64 || sha.any { it !in "0123456789abcdef" }) {
                return failure("direct-core: invalid rule set file digest")
            }
            ruleSetFilesObject.add(
                id,
                JsonObject().apply {
                    addProperty("path", path)
                    addProperty("sha256", sha)
                },
            )
        }

        val dns = JsonObject().apply {
            addProperty("upstream", upstream)
            addProperty("ttl", dnsTtlSeconds)
            addProperty("fakeIP", fakeIP)
            addProperty("remote", remote)
        }
        val root = JsonObject().apply {
            addProperty("version", 2)
            addProperty("sniffing", sniffing)
            addProperty("fragment", fragment)
            addProperty("mux", mux)
            addProperty("mtu", mtu)
            add("dns", dns)
            add("outbounds", outbounds)
            addProperty("ruleText", ruleText)
            if (ruleSetsObject.size() > 0) add("ruleSets", ruleSetsObject)
            if (ruleSetFilesObject.size() > 0) add("ruleSetFiles", ruleSetFilesObject)
            add("groups", groups)
        }
        val json = root.toString()
        if (json.toByteArray(Charsets.UTF_8).size > MAX_CONFIG_BYTES) {
            return failure("direct-core: configuration exceeds native size limit")
        }
        return Result.Success(json)
    }

    fun buildConfig(
        profile: ProfileItem,
        rules: List<RulesetItem> = emptyList(),
        outboundProfiles: Map<String, ProfileItem> = emptyMap(),
        dnsUpstream: String,
        mtu: Int,
        dnsTtlSeconds: Int = DEFAULT_DNS_TTL_SECONDS,
        endpointResolver: DirectCoreEndpointResolver? = null,
        isCancelled: () -> Boolean = { false },
    ): Result {
        if (mtu !in MIN_MTU..MAX_MTU) return failure("direct-core: mtu out of range")
        if (dnsTtlSeconds !in MIN_DNS_TTL_SECONDS..MAX_DNS_TTL_SECONDS) {
            return failure("direct-core: dns ttl out of range")
        }
        val upstream = normalizeUpstreamOrNull(dnsUpstream)
            ?: return failure("direct-core: dns upstream must be a literal IP with port")

        val outbounds = JsonArray()
        val resolvedHosts = mutableMapOf<String, String>()
        val primary = when (val mapped = mapOutbound(profile, PRIMARY_OUTBOUND, endpointResolver, resolvedHosts, isCancelled)) {
            is OutboundResult.Success -> mapped.json
            is OutboundResult.Failure -> return failure(mapped.message)
        }
        outbounds.add(primary)

        val selectedTag = profile.remarks.trim()
        val tagToName = mutableMapOf<String, String>()
        tagToName[AppConfig.TAG_PROXY] = PRIMARY_OUTBOUND
        if (selectedTag.isNotEmpty()) tagToName[selectedTag] = PRIMARY_OUTBOUND

        val ruleLines = mutableListOf<String>()
        var generatedOutbounds = 0
        for (rule in rules) {
            if (!rule.enabled) continue
            validateRuleConditions(rule)?.let { return failure(it) }

            val rawTag = rule.outboundTag.trim()
            if (rawTag.isEmpty()) return failure("direct-core: rule outbound is unsupported")
            val policy = when (rawTag) {
                AppConfig.TAG_DIRECT -> "direct"
                AppConfig.TAG_BLOCKED, "reject", "REJECT" -> "reject"
                AppConfig.TAG_PROXY -> PRIMARY_OUTBOUND
                selectedTag -> PRIMARY_OUTBOUND
                else -> tagToName.getOrPut(rawTag) {
                    val target = outboundProfiles[rawTag]
                        ?: return failure("direct-core: rule outbound is unsupported")
                    val name = "node-${++generatedOutbounds}"
                    when (val mapped = mapOutbound(target, name, endpointResolver, resolvedHosts, isCancelled)) {
                        is OutboundResult.Success -> outbounds.add(mapped.json)
                        is OutboundResult.Failure -> return failure(mapped.message)
                    }
                    name
                }
            }

            val hasDomain = !rule.domain.isNullOrEmpty()
            val hasIp = !rule.ip.isNullOrEmpty()
            val hasPort = !rule.port.isNullOrBlank()
            val hasNetwork = !rule.network.isNullOrBlank()
            if (hasPort || hasNetwork || (hasDomain && hasIp)) {
                val conditions = JsonObject()
                if (hasDomain) {
                    val domains = JsonArray()
                    rule.domain.orEmpty().forEach { rawToken ->
                        val matcher = parseDomainToken(rawToken)
                            ?: return failure("direct-core: unsupported or invalid domain rule")
                        domains.add(matcher.renderToken())
                    }
                    conditions.add("domains", domains)
                }
                if (hasIp) {
                    val cidrs = JsonArray()
                    rule.ip.orEmpty().forEach { rawCidr ->
                        val cidr = rawCidr.trim()
                        if (cidr.isEmpty()) return failure("direct-core: empty cidr rule")
                        if (!isCanonicalCidr(cidr)) return failure("direct-core: invalid cidr rule")
                        cidrs.add(cidr)
                    }
                    conditions.add("cidrs", cidrs)
                }
                if (hasPort) conditions.addProperty("port", rule.port!!.trim())
                if (hasNetwork) conditions.addProperty("network", normalizeNetworkOrNull(rule.network!!)!!)
                ruleLines.add("MATCH,$conditions,$policy")
            } else {
                rule.ip.orEmpty().forEach { rawCidr ->
                    val cidr = rawCidr.trim()
                    if (cidr.isEmpty()) return failure("direct-core: empty cidr rule")
                    if (!isCanonicalCidr(cidr)) return failure("direct-core: invalid cidr rule")
                    val type = if (cidr.contains(':')) "IP-CIDR6" else "IP-CIDR"
                    ruleLines.add("$type,$cidr,$policy,no-resolve")
                }
                rule.domain.orEmpty().forEach { rawToken ->
                    val matcher = parseDomainToken(rawToken)
                        ?: return failure("direct-core: unsupported or invalid domain rule")
                    ruleLines.add(matcher.renderLine(policy))
                }
            }
        }

        val ruleText = buildString {
            appendLine("[Rule]")
            ruleLines.forEach { appendLine(it) }
            appendLine("FINAL,$PRIMARY_OUTBOUND")
        }
        if (ruleLines.size + 2 > MAX_TEXT_RULES || ruleText.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) {
            return failure("direct-core: too many routing rules")
        }

        val dns = JsonObject().apply {
            addProperty("upstream", upstream)
            addProperty("ttl", dnsTtlSeconds)
        }
        val root = JsonObject().apply {
            addProperty("version", 2)
            addProperty("mtu", mtu)
            add("dns", dns)
            add("outbounds", outbounds)
            addProperty("ruleText", ruleText)
        }
        return Result.Success(root.toString())
    }

    fun normalizeUpstreamOrNull(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        val host: String
        val port: Int
        when {
            value.startsWith("[") -> {
                val close = value.indexOf(']')
                if (close <= 1) return null
                host = value.substring(1, close)
                if (!isIpv6Literal(host)) return null
                val rest = value.substring(close + 1)
                port = when {
                    rest.isEmpty() -> 53
                    rest.startsWith(":") -> rest.substring(1).toIntOrNull() ?: return null
                    else -> return null
                }
            }

            value.count { it == ':' } == 0 -> {
                if (!isIpv4Literal(value)) return null
                host = value
                port = 53
            }

            value.count { it == ':' } == 1 -> {
                val split = value.split(':', limit = 2)
                if (!isIpv4Literal(split[0])) return null
                host = split[0]
                port = split[1].toIntOrNull() ?: return null
            }

            else -> {
                if (!isIpv6Literal(value)) return null
                host = value
                port = 53
            }
        }
        if (port !in 1..65535) return null
        return if (host.contains(':')) "[$host]:$port" else "$host:$port"
    }

    private sealed interface OutboundResult {
        data class Success(val json: JsonObject) : OutboundResult
        data class Failure(val message: String) : OutboundResult
    }

    private fun mapOutbound(
        profile: ProfileItem,
        name: String,
        endpointResolver: DirectCoreEndpointResolver?,
        resolvedHosts: MutableMap<String, String>,
        isCancelled: () -> Boolean,
        allowUnresolvedServer: Boolean = false,
    ): OutboundResult {
        if (profile.configType != EConfigType.VLESS && profile.configType != EConfigType.SHADOWSOCKS) {
            return OutboundResult.Failure("direct-core: unsupported profile type")
        }
        val isSs = profile.configType == EConfigType.SHADOWSOCKS
        if (isSs) {
            val method = profile.method?.trim().orEmpty()
            val supported = setOf("aes-128-gcm", "aes-192-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
                "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305")
            if (method !in supported || profile.password.isNullOrEmpty()) return OutboundResult.Failure("direct-core: unsupported Shadowsocks method or missing credential")
            if (!profile.security.isNullOrBlank() && profile.security != "none" ||
                !profile.network.isNullOrBlank() && profile.network != "tcp" ||
                !profile.headerType.isNullOrBlank() && profile.headerType != "none" ||
                !profile.host.isNullOrBlank() || !profile.path.isNullOrBlank() || !profile.flow.isNullOrBlank() ||
                !profile.finalMask.isNullOrBlank() || !profile.sni.isNullOrBlank() || !profile.alpn.isNullOrBlank()) {
                return OutboundResult.Failure("direct-core: unsupported Shadowsocks transport or plugin")
            }
        }
        val flow = profile.flow?.trim().orEmpty()
        val uuid = profile.password?.trim().orEmpty()
        val serverName = profile.sni?.trim().orEmpty()
        val publicKey = profile.publicKey?.trim().orEmpty()
        val shortId = profile.shortId?.trim().orEmpty()
        val fingerprint = profile.fingerPrint?.trim().orEmpty().ifEmpty { "chrome" }
        if (!isSs) {
            val security = profile.security?.trim().orEmpty()
            if (!security.equals(AppConfig.REALITY, ignoreCase = true)) {
                return OutboundResult.Failure("direct-core: unsupported security")
            }
            val network = profile.network?.trim().orEmpty()
            if (network.isNotEmpty() && !network.equals(NetworkType.TCP.type, ignoreCase = true)) {
                return OutboundResult.Failure("direct-core: unsupported transport")
            }
            val header = profile.headerType?.trim().orEmpty()
            if (header.isNotEmpty() && !header.equals("none", ignoreCase = true)) {
                return OutboundResult.Failure("direct-core: unsupported tcp header")
            }
            val encryption = profile.method?.trim().orEmpty()
            if (encryption.isNotEmpty() && !encryption.equals("none", ignoreCase = true)) {
                return OutboundResult.Failure("direct-core: unsupported encryption")
            }
            if (flow.isNotEmpty() && flow != "xtls-rprx-vision") {
                return OutboundResult.Failure("direct-core: unsupported flow")
            }
            if (profile.insecure == true) {
                return OutboundResult.Failure("direct-core: insecure verification is unsupported")
            }
            if (!profile.echConfigList.isNullOrBlank()
                || !profile.verifyPeerCertByName.isNullOrBlank()
                || !profile.pinnedCA256.isNullOrBlank()
                || !profile.spiderX.isNullOrBlank()
                || !profile.mldsa65Verify.isNullOrBlank()
                || !profile.alpn.isNullOrBlank()
                || !profile.finalMask.isNullOrBlank()
                || !profile.host.isNullOrBlank()
                || !profile.path.isNullOrBlank()
            ) {
                return OutboundResult.Failure("direct-core: unsupported node option")
            }
            if (!isCanonicalUuid(uuid)) return OutboundResult.Failure("direct-core: invalid uuid")
            if (serverName.isEmpty()) return OutboundResult.Failure("direct-core: serverName is required")
            if (!isValidServerName(serverName)) {
                return OutboundResult.Failure("direct-core: invalid serverName")
            }
            if (!isValidPublicKey(publicKey)) {
                return OutboundResult.Failure("direct-core: invalid publicKey")
            }
            if (!isValidShortId(shortId)) return OutboundResult.Failure("direct-core: invalid shortId")
            if (fingerprint !in allowedFingerprints) {
                return OutboundResult.Failure("direct-core: unsupported fingerprint")
            }
        }

        val rawServer = profile.server?.trim().orEmpty()
        val port = profile.serverPort?.trim()?.toIntOrNull()
            ?.takeIf { it in 1..65535 }
            ?: return OutboundResult.Failure("direct-core: invalid node port")
        val server = if (isLiteralIp(rawServer)) {
            rawServer
        } else {
            val host = normalizeEndpointDomain(rawServer)
                ?: return OutboundResult.Failure("direct-core: invalid node server")
            if (allowUnresolvedServer) {
                host
            } else if (endpointResolver == null) {
                return OutboundResult.Failure("direct-core: node server must be a literal IP or resolvable domain")
            } else {
                if (isCancelled()) {
                    return OutboundResult.Failure("direct-core: node server DNS resolution cancelled")
                }
                resolvedHosts[host] ?: run {
                    val resolved = try {
                        endpointResolver.resolve(host, DNS_RESOLUTION_TIMEOUT_MS, isCancelled)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return OutboundResult.Failure("direct-core: node server DNS resolution cancelled")
                    } catch (_: Exception) {
                        return OutboundResult.Failure("direct-core: node server DNS resolution failed")
                    }
                    when (resolved) {
                        is DirectCoreResolveResult.Success -> {
                            if (isCancelled()) {
                                return OutboundResult.Failure("direct-core: node server DNS resolution cancelled")
                            }
                            val address = resolved.address.trim()
                            if (!isUsableResolvedAddress(address)) {
                                return OutboundResult.Failure("direct-core: node server resolved to invalid address")
                            }
                            resolvedHosts[host] = address
                            address
                        }

                        is DirectCoreResolveResult.Failure -> {
                            return OutboundResult.Failure(resolutionFailureMessage(resolved.reason))
                        }
                    }
                }
            }
        }

        if (isSs) {
            return OutboundResult.Success(JsonObject().apply {
                addProperty("name", name)
                addProperty("protocol", "shadowsocks")
                addProperty("server", server)
                addProperty("port", port)
                addProperty("method", profile.method!!.trim())
                addProperty("password", profile.password!!)
            })
        }

        return OutboundResult.Success(
            JsonObject().apply {
                addProperty("name", name)
                addProperty("server", server)
                addProperty("port", port)
                addProperty("uuid", uuid)
                addProperty("serverName", serverName)
                addProperty("publicKey", publicKey)
                addProperty("shortId", shortId)
                addProperty("fingerprint", fingerprint)
                addProperty("flow", flow)
            }
        )
    }

    private fun validateRuleConditions(rule: RulesetItem): String? {
        if (!rule.process.isNullOrEmpty()) return "direct-core: per-app rule is unsupported"
        if (!rule.protocol.isNullOrEmpty()) return "direct-core: rule protocol condition is unsupported"
        if (!rule.port.isNullOrBlank() && !isValidPortList(rule.port!!.trim())) {
            return "direct-core: invalid port condition"
        }
        if (!rule.network.isNullOrBlank() && normalizeNetworkOrNull(rule.network!!) == null) {
            return "direct-core: invalid network condition"
        }
        if (rule.domain.isNullOrEmpty() && rule.ip.isNullOrEmpty() &&
            rule.port.isNullOrBlank() && rule.network.isNullOrBlank()
        ) {
            return "direct-core: rule has no supported condition"
        }
        return null
    }

    private fun isValidPortList(raw: String): Boolean {
        if (raw.isEmpty()) return false
        return raw.split(',').all { part ->
            val item = part.trim()
            if (item.isEmpty()) return@all false
            when (item.count { it == '-' }) {
                0 -> parsePortNumber(item) != null
                1 -> {
                    val bounds = item.split('-', limit = 2)
                    val lo = parsePortNumber(bounds[0]) ?: return@all false
                    val hi = parsePortNumber(bounds[1]) ?: return@all false
                    lo <= hi
                }

                else -> false
            }
        }
    }

    private fun parsePortNumber(raw: String): Int? {
        val value = raw.trim()
        if (value.isEmpty() || value.length > 16 || value.any { it !in '0'..'9' }) return null
        val number = value.toLongOrNull() ?: return null
        if (number !in 0L..65535L) return null
        return number.toInt()
    }

    private fun normalizeNetworkOrNull(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        var tcp = false
        var udp = false
        value.split(',').forEach { part ->
            when (part.trim().lowercase(Locale.ROOT)) {
                "tcp" -> tcp = true
                "udp" -> udp = true
                else -> return null
            }
        }
        return when {
            tcp && udp -> "tcp,udp"
            tcp -> "tcp"
            udp -> "udp"
            else -> null
        }
    }

    private data class DomainMatcher(val kind: String, val value: String) {
        fun renderToken(): String = "$kind:$value"

        fun renderLine(policy: String): String = when (kind) {
            "full" -> "DOMAIN,$value,$policy"
            "domain" -> "DOMAIN-SUFFIX,$value,$policy"
            "keyword" -> "DOMAIN-KEYWORD,$value,$policy"
            "regexp" -> "DOMAIN-REGEX,$value,$policy"
            else -> error("invalid domain matcher")
        }
    }

    private fun parseDomainToken(rawToken: String): DomainMatcher? {
        val token = rawToken.trim()
        if (token.isEmpty() || token.any { it.isISOControl() || it == ',' || it == '\n' }) return null
        val colon = token.indexOf(':')
        val prefix = if (colon >= 0) token.substring(0, colon).lowercase(Locale.ROOT) else ""
        val value = if (colon >= 0) token.substring(colon + 1) else token
        if (token.contains('@')) return null
        return when (prefix) {
            "full" -> normalizeDomain(value)?.let { DomainMatcher("full", it) }
            "domain" -> normalizeDomain(value)?.let { DomainMatcher("domain", it) }
            "keyword" -> normalizeKeyword(value)?.let { DomainMatcher("keyword", it) }
            "regexp" -> {
                val pattern = value.trim()
                if (pattern.isEmpty() || pattern.any { it.isISOControl() || it == '\n' }) null
                else DomainMatcher("regexp", pattern)
            }

            "" -> {
                // Bare entries are how materialized rule subscriptions store DOMAIN-KEYWORD.
                normalizeKeyword(value)?.let { DomainMatcher("keyword", it) }
            }

            else -> null
        }
    }

    private fun normalizeDomain(raw: String): String? {
        val value = raw.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (value.isEmpty() || value.length > 253) return null
        if (value.startsWith('.') || value.endsWith('.')) return null
        if (isIpv4Literal(value) || value.contains(':')) return null
        val labels = value.split('.')
        if (labels.any { label ->
                label.isEmpty() || label.length > 63 ||
                    label.any { c -> !(c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_') }
            }
        ) return null
        return value
    }

    private fun normalizeKeyword(raw: String): String? {
        val value = raw.trim().lowercase(Locale.ROOT)
        if (value.isEmpty() || value.length > 253) return null
        if (value.any {
                it.isWhitespace() || it.isISOControl() ||
                    it == ',' || it == '/' || it == ':' || it == '#'
            }
        ) return null
        return value
    }

    private fun normalizeEndpointDomain(raw: String): String? {
        if (raw.isEmpty() || raw.length > 254) return null
        val value = if (raw.endsWith('.')) raw.dropLast(1) else raw
        if (value.isEmpty() || value.length > 253) return null
        if (value.startsWith('.') || value.endsWith('.') || value.contains("..")) return null
        if (value.contains(':') || isIpv4Literal(value)) return null
        val labels = value.split('.')
        if (labels.any { label ->
                label.isEmpty() || label.length > 63 ||
                    label.startsWith('-') || label.endsWith('-') ||
                    label.any { c ->
                        !(c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-')
                    }
            }
        ) return null
        return value.lowercase(Locale.ROOT)
    }

    private fun isUsableResolvedAddress(value: String): Boolean {
        if (value.isEmpty() || value.contains('[') || value.contains(']') || value.contains('%')) return false
        if (isIpv4Literal(value)) {
            if (value == "0.0.0.0") return false
            return true
        }
        val bytes = parseIpv6Bytes(value) ?: return false
        if (bytes.all { it.toInt() == 0 }) return false
        return true
    }

    private fun resolutionFailureMessage(reason: DirectCoreResolveFailure): String = when (reason) {
        DirectCoreResolveFailure.NO_NETWORK -> "direct-core: no authorized network for node DNS resolution"
        DirectCoreResolveFailure.NO_DNS_SERVER -> "direct-core: authorized network has no DNS server"
        DirectCoreResolveFailure.TIMEOUT -> "direct-core: node server DNS resolution timed out"
        DirectCoreResolveFailure.CANCELLED -> "direct-core: node server DNS resolution cancelled"
        DirectCoreResolveFailure.NETWORK_CHANGED -> "direct-core: network changed during node server DNS resolution"
        DirectCoreResolveFailure.FAILED -> "direct-core: node server DNS resolution failed"
    }

    private fun isCanonicalUuid(value: String): Boolean {
        if (value.length != 36) return false
        for (i in value.indices) {
            val c = value[i]
            when (i) {
                8, 13, 18, 23 -> if (c != '-') return false
                else -> if (!(c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F')) return false
            }
        }
        return true
    }

    private fun isValidPublicKey(value: String): Boolean {
        if (value.isEmpty() || value.contains('=')) return false
        if (value.any { !(it.isLetterOrDigit() || it == '-' || it == '_') }) return false
        val decoded = try {
            Base64.getUrlDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return decoded.size == 32 && decoded.any { it.toInt() != 0 }
    }

    private fun isValidShortId(value: String): Boolean {
        if (value.length > 16 || value.length % 2 != 0) return false
        return value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    private fun isValidServerName(value: String): Boolean {
        if (value.isEmpty() || value.length > 253 || value.startsWith('.') || value.endsWith('.')) return false
        if (isLiteralIp(value)) return false
        return value.split('.').all { label ->
            label.isNotEmpty() && label.length <= 63 &&
                !label.startsWith('-') && !label.endsWith('-') &&
                label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
        }
    }

    private fun isLiteralIp(value: String): Boolean =
        isIpv4Literal(value) || isIpv6Literal(value)

    private fun isIpv4Literal(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            if (part.isEmpty() || part.length > 3) return false
            if (part.length > 1 && part[0] == '0') return false
            val number = part.toIntOrNull() ?: return false
            number in 0..255
        }
    }

    private fun parseIpv6Bytes(value: String): ByteArray? {
        if (value.isEmpty() || !value.contains(':')) return null
        if (value.any { !(it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.') }) {
            return null
        }
        val doubleIndex = value.indexOf("::")
        if (doubleIndex >= 0 && value.indexOf("::", doubleIndex + 1) >= 0) return null
        val hasCompression = doubleIndex >= 0
        val headRaw = if (hasCompression) value.substring(0, doubleIndex) else value
        val tailRaw = if (hasCompression) value.substring(doubleIndex + 2) else ""
        val headParts = if (headRaw.isEmpty()) emptyList() else headRaw.split(':')
        val tailParts = if (tailRaw.isEmpty()) emptyList() else tailRaw.split(':')
        if (!hasCompression && headParts.size != 8) return null
        if (hasCompression && headParts.size + tailParts.size >= 8) return null
        if (headParts.any { it.isEmpty() } || tailParts.any { it.isEmpty() }) return null

        fun parsePart(part: String, allowIpv4: Boolean): List<Int>? {
            if (part.isEmpty()) return null
            if (part.contains('.')) {
                if (!allowIpv4 || !isIpv4Literal(part)) return null
                val octets = part.split('.').map { it.toInt() }
                return listOf((octets[0] shl 8) or octets[1], (octets[2] shl 8) or octets[3])
            }
            if (part.length > 4) return null
            val number = part.toIntOrNull(16) ?: return null
            return listOf(number)
        }

        val headGroups = mutableListOf<Int>()
        headParts.forEachIndexed { index, part ->
            val allowIpv4 = !hasCompression && index == headParts.lastIndex
            headGroups.addAll(parsePart(part, allowIpv4) ?: return null)
        }
        val tailGroups = mutableListOf<Int>()
        tailParts.forEachIndexed { index, part ->
            val allowIpv4 = index == tailParts.lastIndex
            tailGroups.addAll(parsePart(part, allowIpv4) ?: return null)
        }
        val expected = 8
        val groups = mutableListOf<Int>()
        if (!hasCompression) {
            groups.addAll(headGroups)
            if (groups.size != expected) return null
        } else {
            if (headGroups.size + tailGroups.size >= expected) return null
            groups.addAll(headGroups)
            repeat(expected - headGroups.size - tailGroups.size) { groups.add(0) }
            groups.addAll(tailGroups)
        }
        if (groups.size != expected) return null
        val bytes = ByteArray(16)
        for (i in 0 until 8) {
            bytes[i * 2] = ((groups[i] shr 8) and 0xFF).toByte()
            bytes[i * 2 + 1] = (groups[i] and 0xFF).toByte()
        }
        return bytes
    }

    private fun isIpv6Literal(value: String): Boolean = parseIpv6Bytes(value) != null

    private fun isCanonicalCidr(value: String): Boolean {
        if (value.isEmpty() || value.contains(' ')) return false
        val slash = value.indexOf('/')
        if (slash <= 0 || slash != value.lastIndexOf('/')) return false
        val host = value.substring(0, slash)
        val prefixText = value.substring(slash + 1)
        if (prefixText.isEmpty() || prefixText.length > 3) return false
        if (prefixText.length > 1 && prefixText[0] == '0') return false
        val prefix = prefixText.toIntOrNull() ?: return false
        val v4 = isIpv4Literal(host)
        val v6 = !v4 && isIpv6Literal(host)
        if (!v4 && !v6) return false
        val maxPrefix = if (v4) 32 else 128
        if (prefix !in 0..maxPrefix) return false
        val bytes = if (v4) {
            host.split('.').map { it.toInt().toByte() }.toByteArray()
        } else {
            parseIpv6Bytes(host) ?: return false
        }
        return hasZeroHostBits(bytes, prefix)
    }

    private fun hasZeroHostBits(bytes: ByteArray, prefix: Int): Boolean {
        val fullBytes = prefix / 8
        val remainingBits = prefix % 8
        if (remainingBits != 0) {
            val mask = (0xFF shl (8 - remainingBits)) and 0xFF
            if (((bytes[fullBytes].toInt() and 0xFF) and mask.inv()) != 0) return false
        }
        val start = fullBytes + if (remainingBits == 0) 0 else 1
        for (i in start until bytes.size) {
            if (bytes[i].toInt() != 0) return false
        }
        return true
    }
}
