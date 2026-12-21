package com.v2ray.ang.core

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.util.LogUtil
import com.google.gson.JsonParser
import java.net.InetAddress
import java.util.Locale

/** Maps the existing v2rayNG default and global preset assets to independent rule text.
 * No Xray runtime is required; the already packaged CN/private data is decoded as data only.
 */
internal object DirectCorePresetRules {
    const val DEFAULT_ALIAS = "默认代理"
    const val WHITE = "custom_routing_white"
    const val GLOBAL = "custom_routing_global"
    data class Preset(val text: String, val ruleSets: List<DirectCoreRuleSet>)

    /** Only seed a genuinely empty local configuration. Persist a draft even if no
     * node exists at first launch; validation then promotes a bound draft explicitly.
     */
    @Synchronized
    internal fun initializeIfAbsent(
        repository: DirectCoreRulesRepository,
        createContent: () -> DirectCoreRuleContent,
        validate: (DirectCoreRuleSnapshot) -> DirectCoreValidationResult,
    ): DirectCoreRulesState {
        val state = repository.load()
        if (state.draft != null || state.pending != null || state.lastSuccessful != null) return state
        val content = createContent()
        if (content.bindings.isNotEmpty() && content.bindings.all { it.guid.isNotBlank() }) {
            val queued = repository.queuePending(content, validate)
            if (queued is DirectCoreRuleQueueResult.Accepted) return queued.state
        }
        return when (val saved = repository.saveDraft(content)) {
            is DirectCoreRuleDraftResult.Success -> saved.state
            is DirectCoreRuleDraftResult.Failure -> saved.state
        }
    }

    /** Called off the main thread from the independent package startup and editor. */
    @Synchronized
    fun ensureInitialized(context: Context): DirectCoreRulesState {
        val repository = DirectCoreRulesRepository()
        if (!DirectCoreTestSelection.isAvailable()) return repository.load()
        return try {
            // A malformed persisted record is not a fresh installation. Retain it
            // rather than silently replacing potentially recoverable user data.
            val rawEditor = MmkvManager.decodeSettingsString(MmkvDirectCoreRulesPersistence.KEY_EDITOR)
            val rawActivation = MmkvManager.decodeSettingsString(MmkvDirectCoreRulesPersistence.KEY_ACTIVATION)
            if ((rawEditor != null && DirectCoreRulesCodec.decodeEditor(rawEditor) == null) ||
                (rawActivation != null && DirectCoreRulesCodec.decodeActivation(rawActivation) == null)) {
                LogUtil.e(AppConfig.TAG, "direct-core: invalid stored routing configuration; automatic initialization skipped")
                return repository.load()
            }
            initializeIfAbsent(repository, createContent = {
                val preset = load(context, WHITE)
                val selectedGuid = MmkvManager.getSelectServer()
                val bindings = listOf(DirectCorePolicyBinding(DEFAULT_ALIAS, selectedGuid.orEmpty()))
                DirectCoreRuleContent(
                    ruleText = preset.text,
                    ruleSets = preset.ruleSets,
                    bindings = bindings,
                    dnsUpstream = SettingsManager.getDomesticDnsServers().firstNotNullOfOrNull {
                        DirectCoreProfileMapper.normalizeUpstreamOrNull(it)
                    } ?: "1.1.1.1:53",
                    mtu = SettingsManager.getVpnMtu(),
                )
            }, validate = { candidate ->
                DirectCoreRuleEngine.validateCandidate(candidate, AndroidDirectCoreNodeRepository, AndroidDirectCoreInspector)
            })
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "direct-core: failed to initialize local routing rules", e)
            repository.load()
        }
    }

    fun load(context: Context, name: String): Preset {
        require(name == WHITE || name == GLOBAL)
        val json = context.assets.open(name).bufferedReader().use { it.readText() }
        val dat = context.assets.open("geoip-only-cn-private.dat").use { it.readBytes() }
        return convert(json, dat)
    }

    fun convert(asset: String, geoIp: ByteArray): Preset {
        val lines = mutableListOf("[Rule]")
        val categories = linkedSetOf<String>()
        for (el in JsonParser.parseString(asset).asJsonArray) {
            val item = el.asJsonObject
            require(!item.has("protocol")) { "Unsupported protocol condition" }
            val policy = when (item.get("outboundTag").asString) {
                "proxy" -> DEFAULT_ALIAS
                "direct" -> "DIRECT"
                "block" -> "REJECT"
                else -> error("Unsupported preset policy")
            }
            val domains = item.getAsJsonArray("domain")
            val ips = item.getAsJsonArray("ip")
            val port = item.get("port")?.asString
            val network = item.get("network")?.asString
            val remark = item.get("remarks")?.asString.orEmpty()
            if (remark.isNotBlank()) lines.add("# $remark")
            if (domains != null) {
                require(ips == null && port == null && network == null)
                for (domain in domains) {
                    val value = domain.asString
                    val type = when {
                        value.startsWith("geosite:") -> "GEOSITE"
                        value.startsWith("domain:") -> "DOMAIN-SUFFIX"
                        value.startsWith("full:") -> "DOMAIN"
                        value.startsWith("regexp:") -> "DOMAIN-REGEX"
                        value.startsWith("keyword:") -> "DOMAIN-KEYWORD"
                        else -> error("Unsupported preset domain type")
                    }
                    lines.add("$type,${value.substringAfter(':')},$policy")
                }
            } else if (ips != null) {
                require(port == null && network == null)
                for (ip in ips) {
                    val value = ip.asString
                    if (value.startsWith("geoip:")) {
                        val category = value.substringAfter(':').lowercase(Locale.ROOT)
                        categories.add(category)
                        lines.add("GEOIP,$category,$policy")
                    } else {
                        val type = if (':' in value) "IP-CIDR6" else "IP-CIDR"
                        val cidr = if ('/' in value) value else "$value/${if (':' in value) 128 else 32}"
                        lines.add("$type,$cidr,$policy,no-resolve")
                    }
                }
            } else if (port == "0-65535" && network == null && policy == DEFAULT_ALIAS) {
                // The old global preset has an explicit catch-all; the new format uses FINAL.
            } else {
                require(port == "443" && network == "udp" && policy == "REJECT")
                lines.add("MATCH,{\"port\":\"443\",\"network\":\"udp\"},REJECT")
            }
        }
        lines.add("FINAL,$DEFAULT_ALIAS")
        return Preset(lines.joinToString("\n", postfix = "\n"), categories.map { category ->
            DirectCoreRuleSet("geoip:$category", geoIpCategory(geoIp, category))
        })
    }

    /** Only the protobuf GeoIPList / GeoIP / CIDR data schema, with checked bounds.
     * The compact original v2rayNG CN+private asset has no inverse categories.
     */
    private class Cursor(private val bytes: ByteArray) {
        private var pos = 0
        fun hasNext() = pos < bytes.size
        fun varint(): Long {
            var out = 0L
            for (shift in 0 until 64 step 7) {
                require(pos < bytes.size)
                val b = bytes[pos++].toInt() and 255
                require(shift != 63 || b <= 1)
                out = out or ((b and 127).toLong() shl shift)
                if (b < 128) return out
            }
            error("Invalid GeoIP varint")
        }
        fun field(): Pair<Int, Any> {
            val tag = varint()
            require(tag in 1..Int.MAX_VALUE.toLong())
            val n = (tag ushr 3).toInt()
            require(n > 0)
            return when ((tag and 7).toInt()) {
                0 -> n to varint()
                2 -> {
                    val size = varint()
                    require(size in 0..(bytes.size - pos).toLong())
                    n to bytes.copyOfRange(pos, pos + size.toInt()).also { pos += size.toInt() }
                }
                else -> error("Unsupported GeoIP wire type")
            }
        }
    }

    internal fun geoIpCategory(raw: ByteArray, target: String): String {
        require(raw.size in 1..(32 * 1024 * 1024))
        val root = Cursor(raw)
        while (root.hasNext()) {
            val (field, data) = root.field()
            require(field == 1 && data is ByteArray)
            val entry = Cursor(data)
            var country = ""
            var inverse = false
            val cidrs = mutableListOf<ByteArray>()
            while (entry.hasNext()) {
                val (key, value) = entry.field()
                when (key) {
                    1 -> country = (value as ByteArray).toString(Charsets.UTF_8)
                    2 -> { require(cidrs.size < 100000); cidrs.add(value as ByteArray) }
                    3 -> inverse = (value as Long) != 0L
                    else -> error("Unsupported GeoIP entry field")
                }
            }
            if (!country.equals(target, ignoreCase = true)) continue
            require(!inverse && cidrs.isNotEmpty())
            return cidrs.joinToString("\n", postfix = "\n") { encoded ->
                val cursor = Cursor(encoded)
                var ip: ByteArray? = null
                var prefix = 0
                while (cursor.hasNext()) {
                    val (key, value) = cursor.field()
                    when (key) {
                        1 -> ip = value as ByteArray
                        2 -> { require((value as Long) in 0..128); prefix = value.toInt() }
                        else -> error("Unsupported CIDR field")
                    }
                }
                val address = requireNotNull(ip)
                require(address.size == 4 || address.size == 16)
                require(prefix <= address.size * 8)
                val host = InetAddress.getByAddress(address).hostAddress
                "$host/$prefix"
            }
        }
        error("Missing GeoIP classification: $target")
    }

}
