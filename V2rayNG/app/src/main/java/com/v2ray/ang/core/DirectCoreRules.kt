package com.v2ray.ang.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.directcore.DirectCore
import com.v2ray.ang.handler.MmkvManager
import java.util.Locale

internal data class DirectCoreRuleSet(
    val id: String,
    val body: String,
    val enabled: Boolean = true,
)

internal data class DirectCorePolicyBinding(
    val alias: String,
    val guid: String,
)

internal data class DirectCoreRuleSnapshot(
    val version: Long,
    val ruleText: String,
    val ruleSets: List<DirectCoreRuleSet> = emptyList(),
    val bindings: List<DirectCorePolicyBinding> = emptyList(),
    val dnsUpstream: String,
    val mtu: Int,
    val geositeRefs: List<DirectCoreGeoSiteRef> = emptyList(),
    val fakeIP: Boolean = true,
    val sniffing: Boolean = false,
    val fragment: Boolean = false,
    val remoteDns: String = "1.1.1.1:53",
    val mux: Boolean = false,
)

internal data class DirectCoreRuleContent(
    val ruleText: String,
    val ruleSets: List<DirectCoreRuleSet> = emptyList(),
    val bindings: List<DirectCorePolicyBinding> = emptyList(),
    val dnsUpstream: String,
    val mtu: Int,
    val fakeIP: Boolean = true,
    val sniffing: Boolean = false,
    val fragment: Boolean = false,
    val remoteDns: String = "1.1.1.1:53",
    val mux: Boolean = false,
    val geositeRefs: List<DirectCoreGeoSiteRef> = emptyList(),
)

internal fun DirectCoreRuleSnapshot.content(): DirectCoreRuleContent =
    DirectCoreRuleContent(ruleText, ruleSets, bindings, dnsUpstream, mtu, fakeIP, sniffing, fragment, remoteDns, mux, geositeRefs)

/**
 * Default literal-IP LAN direct block for the standalone rule editor. It only
 * matches IP/CIDR targets (no-resolve); it does not resolve LAN domains, mDNS
 * or alter system DNS. Existing persisted snapshots are never rewritten unless
 * the user explicitly inserts the block.
 */
internal object DirectCoreLanRules {
    internal data class Entry(val type: String, val cidr: String)

    const val HEADER =
        "# LAN 直连：仅匹配字面 IP（no-resolve）；精确 IP / REJECT 例外放在此块之前；不解析 mDNS/系统 DNS"

    val entries: List<Entry> = listOf(
        Entry("IP-CIDR", "10.0.0.0/8"),
        Entry("IP-CIDR", "172.16.0.0/12"),
        Entry("IP-CIDR", "192.168.0.0/16"),
        Entry("IP-CIDR", "169.254.0.0/16"),
        Entry("IP-CIDR6", "fc00::/7"),
        Entry("IP-CIDR6", "fe80::/10"),
    )

    val lines: List<String> =
        entries.map { "${it.type},${it.cidr},DIRECT,no-resolve" }

    private const val DEFAULT_FINAL = "FINAL,默认代理"

    fun defaultRuleText(): String =
        insert("[Rule]\n# 示例：DOMAIN-SUFFIX,example.com,AI服务\n$DEFAULT_FINAL\n")

    fun insert(ruleText: String): String {
        val normalized = ruleText.replace("\r\n", "\n").replace('\r', '\n')
        val hadTrailingNewline = normalized.endsWith("\n")
        val rawLines = normalized.split('\n').let {
            if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it
        }
        val body = mutableListOf<String>()
        var finalLine = DEFAULT_FINAL
        for (raw in rawLines) {
            val trimmed = raw.trim()
            if (isFinalLine(trimmed)) {
                finalLine = trimmed
                continue
            }
            if (trimmed == HEADER) continue
            if (isCanonicalLanLine(trimmed)) continue
            body.add(raw)
        }
        while (body.isNotEmpty() && body.last().isBlank()) {
            body.removeAt(body.lastIndex)
        }
        val occupied = mutableSetOf<String>()
        for (line in body) {
            val cidr = unconditionalIpCidr(line)
            if (cidr != null) occupied.add(cidr)
        }
        val blockLines = mutableListOf<String>()
        for (entry in entries) {
            if (occupied.add(entry.cidr)) {
                blockLines.add("${entry.type},${entry.cidr},DIRECT,no-resolve")
            }
        }
        val out = mutableListOf<String>()
        out.addAll(body)
        if (blockLines.isNotEmpty()) {
            out.add(HEADER)
            out.addAll(blockLines)
        }
        out.add(finalLine)
        val joined = out.joinToString("\n")
        return if (hadTrailingNewline || normalized.isEmpty()) "$joined\n" else joined
    }

    private fun isFinalLine(trimmed: String): Boolean =
        trimmed.equals("FINAL", ignoreCase = true) ||
            trimmed.startsWith("FINAL,", ignoreCase = true)

    private fun fields(line: String): List<String> =
        line.split(',').map { it.trim() }

    private fun isCanonicalLanLine(trimmed: String): Boolean {
        val parts = fields(trimmed)
        if (parts.size != 4) return false
        if (!parts[2].equals("DIRECT", ignoreCase = true)) return false
        if (!parts[3].equals("no-resolve", ignoreCase = true)) return false
        return entries.any {
            it.type.equals(parts[0], ignoreCase = true) &&
                it.cidr.equals(parts[1], ignoreCase = true)
        }
    }

    private fun unconditionalIpCidr(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";") ||
            trimmed.startsWith("//") || (trimmed.startsWith("[") && trimmed.endsWith("]"))
        ) {
            return null
        }
        val parts = fields(trimmed)
        if (parts.size < 3) return null
        val type = parts[0].uppercase(Locale.ROOT)
        if (type != "IP-CIDR" && type != "IP-CIDR6" && type != "IP6-CIDR") return null
        if (parts[1].isEmpty() || parts[2].isEmpty()) return null
        if (parts.drop(3).any { !it.equals("no-resolve", ignoreCase = true) }) return null
        return parts[1].lowercase(Locale.ROOT)
    }
}

internal data class DirectCoreEditorSnapshot(
    val nextVersion: Long = 1L,
    val draft: DirectCoreRuleSnapshot? = null,
    val pending: DirectCoreRuleSnapshot? = null,
)

internal data class DirectCoreActivationSnapshot(
    val lastSuccessful: DirectCoreRuleSnapshot? = null,
    val activeVersion: Long? = null,
)

internal data class DirectCoreRulesState(
    val nextVersion: Long = 1L,
    val draft: DirectCoreRuleSnapshot? = null,
    val pending: DirectCoreRuleSnapshot? = null,
    val lastSuccessful: DirectCoreRuleSnapshot? = null,
    val activeVersion: Long? = null,
) {
    fun activationCandidate(): DirectCoreRuleSnapshot? = pending ?: lastSuccessful
}

internal fun DirectCoreRulesState.editorSnapshot(): DirectCoreEditorSnapshot =
    DirectCoreEditorSnapshot(nextVersion, draft, pending)

internal fun DirectCoreRulesState.activationSnapshot(): DirectCoreActivationSnapshot =
    DirectCoreActivationSnapshot(lastSuccessful, activeVersion)

internal fun DirectCoreRulesState.withEditor(editor: DirectCoreEditorSnapshot): DirectCoreRulesState =
    copy(
        nextVersion = editor.nextVersion,
        draft = editor.draft,
        pending = editor.pending,
    )

internal fun DirectCoreRulesState.withActivation(activation: DirectCoreActivationSnapshot): DirectCoreRulesState =
    copy(
        lastSuccessful = activation.lastSuccessful,
        activeVersion = activation.activeVersion,
    )

internal interface DirectCoreNodeRepository {
    fun findByGuid(guid: String): DirectCoreNodeRecord?
    fun findByRemarks(remarks: String): List<DirectCoreNodeRecord> = emptyList()
}

internal data class DirectCoreNodeRecord(
    val guid: String,
    val profile: ProfileItem,
    val subscription: SubscriptionItem? = null,
)

internal object AndroidDirectCoreNodeRepository : DirectCoreNodeRepository {
    override fun findByGuid(guid: String): DirectCoreNodeRecord? {
        val clean = guid.trim()
        if (clean.isEmpty()) return null
        val profile = try {
            MmkvManager.decodeServerConfig(clean)
        } catch (_: RuntimeException) {
            null
        } ?: return null
        val subscriptionId = profile.subscriptionId.trim()
        val subscription = if (subscriptionId.isEmpty()) {
            null
        } else {
            try {
                MmkvManager.decodeSubscription(subscriptionId)
            } catch (_: RuntimeException) {
                null
            }
        }
        return DirectCoreNodeRecord(clean, profile, subscription)
    }

    override fun findByRemarks(remarks: String): List<DirectCoreNodeRecord> {
        val target = remarks.trim()
        if (target.isEmpty()) return emptyList()
        return try {
            MmkvManager.decodeAllServerList().mapNotNull { guid ->
                val record = findByGuid(guid) ?: return@mapNotNull null
                if (record.profile.remarks.trim() == target) record else null
            }
        } catch (_: RuntimeException) {
            emptyList()
        }
    }
}

private fun JsonObject.stringOr(key: String, defaultValue: String): String {
    val element = get(key) ?: return defaultValue
    return if (element.isJsonPrimitive && element.asJsonPrimitive.isString) element.asString else defaultValue
}

private fun JsonObject.boolOr(key: String, defaultValue: Boolean): Boolean {
    val element = get(key) ?: return defaultValue
    return if (element.isJsonPrimitive && element.asJsonPrimitive.isBoolean) element.asBoolean else defaultValue
}

private fun JsonObject.intOr(key: String, defaultValue: Int): Int {
    val element = get(key) ?: return defaultValue
    return if (element.isJsonPrimitive && element.asJsonPrimitive.isNumber) {
        try { element.asInt } catch (_: RuntimeException) { defaultValue }
    } else {
        defaultValue
    }
}

private fun JsonObject.longOr(key: String, defaultValue: Long): Long {
    val element = get(key) ?: return defaultValue
    return if (element.isJsonPrimitive && element.asJsonPrimitive.isNumber) {
        try { element.asLong } catch (_: RuntimeException) { defaultValue }
    } else {
        defaultValue
    }
}

internal data class DirectCoreRuleStats(
    val valid: Int = 0,
    val duplicate: Int = 0,
    val ignored: Int = 0,
    val errors: Int = 0,
)

internal data class DirectCorePreflightReport(
    val ok: Boolean,
    val status: String,
    val error: String = "",
    val sourceId: String = "",
    val topLine: Int = 0,
    val setLine: Int = 0,
    val configReady: Boolean = false,
    val pendingResolution: Boolean = false,
    val pendingOutboundIds: List<String> = emptyList(),
    val ruleText: DirectCoreRuleStats? = null,
    val ruleSets: Map<String, DirectCoreRuleStats> = emptyMap(),
    val finalLine: Int = 0,
) {
    val valid: Boolean get() = ok && status != DirectCorePreflightStatus.ERROR
    val pending: Boolean get() = ok && status == DirectCorePreflightStatus.PENDING
    val ready: Boolean get() = ok && status == DirectCorePreflightStatus.READY
}

internal data class DirectCoreExplainReport(
    val ok: Boolean,
    val status: String,
    val error: String = "",
    val sourceId: String = "",
    val topLine: Int = 0,
    val setLine: Int = 0,
    val expectedAction: String = "",
    val policyAlias: String = "",
    val outboundId: String = "",
    val matched: Boolean = false,
    val pendingResolution: Boolean = false,
    val network: String = "",
    val port: Int = 0,
    val version: Int = 0,
)

internal object DirectCorePreflightStatus {
    const val READY = "ready"
    const val PENDING = "pending_resolution"
    const val ERROR = "error"
}

internal interface DirectCoreInspector {
    fun preflight(configJson: String): DirectCorePreflightReport
    fun explain(configJson: String, host: String, port: Int, network: String): DirectCoreExplainReport
}

internal object AndroidDirectCoreInspector : DirectCoreInspector {
    override fun preflight(configJson: String): DirectCorePreflightReport {
        val raw = try {
            DirectCore.preflight(configJson)
        } catch (_: LinkageError) {
            return directCoreInspectorFailurePreflight("direct-core: native preflight unavailable")
        } catch (_: RuntimeException) {
            return directCoreInspectorFailurePreflight("direct-core: native preflight failed")
        }
        return DirectCoreInspectorJson.parsePreflight(raw)
    }

    override fun explain(configJson: String, host: String, port: Int, network: String): DirectCoreExplainReport {
        val raw = try {
            DirectCore.explain(configJson, host, port, network)
        } catch (_: LinkageError) {
            return DirectCoreInspectorJson.failureExplain("direct-core: native explain unavailable")
        } catch (_: RuntimeException) {
            return DirectCoreInspectorJson.failureExplain("direct-core: native explain failed")
        }
        return DirectCoreInspectorJson.parseExplain(raw)
    }
}

internal fun directCoreInspectorFailurePreflight(message: String): DirectCorePreflightReport =
    DirectCorePreflightReport(ok = false, status = DirectCorePreflightStatus.ERROR, error = message)

internal object DirectCoreInspectorJson {
    fun parsePreflight(raw: String?): DirectCorePreflightReport {
        if (raw.isNullOrBlank()) {
            return directCoreInspectorFailurePreflight("direct-core: empty preflight response")
        }
        return try {
            val obj = JsonParser.parseString(raw).asJsonObject
            val ok = obj.boolOr("ok", false)
            val status = obj.stringOr("status", if (ok) DirectCorePreflightStatus.READY else DirectCorePreflightStatus.ERROR)
            val stats = (obj.get("ruleText") ?: obj.get("stats"))
                ?.takeIf { it.isJsonObject }?.asJsonObject
            val ruleSetsObj = obj.get("ruleSets")?.takeIf { it.isJsonObject }?.asJsonObject
            val setStats = linkedMapOf<String, DirectCoreRuleStats>()
            ruleSetsObj?.keySet()?.forEach { key ->
                ruleSetsObj.get(key)?.takeIf { it.isJsonObject }?.asJsonObject?.let { st ->
                    setStats[key] = parseStats(st)
                }
            }
            val pendingIds = mutableListOf<String>()
            obj.get("pendingOutboundIds")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { item ->
                if (item.isJsonPrimitive && item.asJsonPrimitive.isString) pendingIds.add(item.asString)
            }
            DirectCorePreflightReport(
                ok = ok,
                status = status,
                error = obj.stringOr("error", ""),
                sourceId = obj.stringOr("sourceId", ""),
                topLine = obj.intOr("topLine", 0),
                setLine = obj.intOr("setLine", 0),
                configReady = obj.boolOr("configReady", false),
                pendingResolution = obj.boolOr("pendingResolution", false),
                pendingOutboundIds = pendingIds,
                ruleText = stats?.let { parseStats(it) },
                ruleSets = setStats,
                finalLine = obj.intOr("finalLine", 0),
            )
        } catch (_: RuntimeException) {
            directCoreInspectorFailurePreflight("direct-core: invalid preflight response")
        }
    }

    fun parseExplain(raw: String?): DirectCoreExplainReport {
        if (raw.isNullOrBlank()) {
            return failureExplain("direct-core: empty explain response")
        }
        return try {
            val obj = JsonParser.parseString(raw).asJsonObject
            DirectCoreExplainReport(
                ok = obj.boolOr("ok", false),
                status = obj.stringOr("status", ""),
                error = obj.stringOr("error", ""),
                sourceId = obj.stringOr("sourceId", ""),
                topLine = obj.intOr("topLine", 0),
                setLine = obj.intOr("setLine", 0),
                expectedAction = obj.stringOr("expectedAction", ""),
                policyAlias = obj.stringOr("policyAlias", ""),
                outboundId = obj.stringOr("outboundId", ""),
                matched = obj.boolOr("matched", false),
                pendingResolution = obj.boolOr("pendingResolution", false),
                network = obj.stringOr("network", ""),
                port = obj.intOr("port", 0),
                version = obj.intOr("version", 0),
            )
        } catch (_: RuntimeException) {
            failureExplain("direct-core: invalid explain response")
        }
    }

    fun failureExplain(message: String): DirectCoreExplainReport =
        DirectCoreExplainReport(
            ok = false,
            status = DirectCorePreflightStatus.ERROR,
            error = message,
        )

    private fun parseStats(obj: JsonObject): DirectCoreRuleStats =
        DirectCoreRuleStats(
            valid = obj.intOr("valid", 0),
            duplicate = obj.intOr("duplicate", 0),
            ignored = obj.intOr("ignored", 0),
            errors = obj.intOr("errors", 0),
        )
}

internal object DirectCoreRulesCodec {
    private const val SCHEMA = 1

    fun encodeEditor(editor: DirectCoreEditorSnapshot): String = JsonObject().apply {
        addProperty("schema", SCHEMA)
        addProperty("nextVersion", editor.nextVersion)
        editor.draft?.let { add("draft", encodeSnapshot(it)) }
        editor.pending?.let { add("pending", encodeSnapshot(it)) }
    }.toString()

    fun decodeEditor(raw: String?): DirectCoreEditorSnapshot? {
        if (raw.isNullOrBlank()) return null
        return try {
            val obj = JsonParser.parseString(raw).asJsonObject
            if (obj.intOr("schema", 0) != SCHEMA) return null
            DirectCoreEditorSnapshot(
                nextVersion = obj.longOr("nextVersion", 1L).coerceAtLeast(1L),
                draft = decodeSnapshot(obj.get("draft")),
                pending = decodeSnapshot(obj.get("pending")),
            )
        } catch (_: RuntimeException) {
            null
        }
    }

    fun encodeActivation(activation: DirectCoreActivationSnapshot): String = JsonObject().apply {
        addProperty("schema", SCHEMA)
        activation.lastSuccessful?.let { add("lastSuccessful", encodeSnapshot(it)) }
        activation.activeVersion?.let { addProperty("activeVersion", it) }
    }.toString()

    fun decodeActivation(raw: String?): DirectCoreActivationSnapshot? {
        if (raw.isNullOrBlank()) return null
        return try {
            val obj = JsonParser.parseString(raw).asJsonObject
            if (obj.intOr("schema", 0) != SCHEMA) return null
            DirectCoreActivationSnapshot(
                lastSuccessful = decodeSnapshot(obj.get("lastSuccessful")),
                activeVersion = if (obj.has("activeVersion") && !obj.get("activeVersion").isJsonNull) {
                    obj.get("activeVersion").asLong
                } else {
                    null
                },
            )
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun encodeSnapshot(snapshot: DirectCoreRuleSnapshot): JsonObject = JsonObject().apply {
        addProperty("version", snapshot.version)
        addProperty("ruleText", snapshot.ruleText)
        addProperty("dnsUpstream", snapshot.dnsUpstream)
        addProperty("mtu", snapshot.mtu)
        addProperty("fakeIP", snapshot.fakeIP)
        addProperty("sniffing", snapshot.sniffing)
        addProperty("fragment", snapshot.fragment)
        addProperty("remoteDns", snapshot.remoteDns)
        addProperty("mux", snapshot.mux)
        add("ruleSets", JsonArray().apply {
            snapshot.ruleSets.forEach { set ->
                add(JsonObject().apply {
                    addProperty("id", set.id)
                    addProperty("body", set.body)
                    addProperty("enabled", set.enabled)
                })
            }
        })
        add("bindings", JsonArray().apply {
            snapshot.bindings.forEach { binding ->
                add(JsonObject().apply {
                    addProperty("alias", binding.alias)
                    addProperty("guid", binding.guid)
                })
            }
        })
        add("geositeRefs", JsonArray().apply {
            snapshot.geositeRefs.forEach { ref ->
                add(JsonObject().apply {
                    addProperty("token", ref.token)
                    addProperty("category", ref.category)
                    addProperty("version", ref.version)
                    addProperty("rawSha256", ref.rawSha256)
                    addProperty("bodySha256", ref.bodySha256)
                    addProperty("rules", ref.rules)
                })
            }
        })
    }

    private fun decodeSnapshot(element: com.google.gson.JsonElement?): DirectCoreRuleSnapshot? {
        if (element == null || !element.isJsonObject) return null
        return try {
            val obj = element.asJsonObject
            val version = obj.get("version")?.asLong ?: return null
            if (version <= 0L) return null
            val ruleText = obj.get("ruleText")?.asString ?: return null
            val dnsUpstream = obj.get("dnsUpstream")?.asString ?: return null
            val mtu = obj.get("mtu")?.asInt ?: return null
            val ruleSets = mutableListOf<DirectCoreRuleSet>()
            obj.get("ruleSets")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { item ->
                if (!item.isJsonObject) return null
                val setObj = item.asJsonObject
                val id = setObj.get("id")?.asString ?: return null
                val body = setObj.get("body")?.asString ?: return null
                val enabled = setObj.get("enabled")?.asBoolean ?: true
                ruleSets.add(DirectCoreRuleSet(id, body, enabled))
            }
            val bindings = mutableListOf<DirectCorePolicyBinding>()
            obj.get("bindings")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { item ->
                if (!item.isJsonObject) return null
                val bindingObj = item.asJsonObject
                val alias = bindingObj.get("alias")?.asString ?: return null
                val guid = bindingObj.get("guid")?.asString ?: return null
                bindings.add(DirectCorePolicyBinding(alias, guid))
            }
            val geositeRefs = mutableListOf<DirectCoreGeoSiteRef>()
            obj.get("geositeRefs")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { item ->
                if (!item.isJsonObject) return null
                val refObj = item.asJsonObject
                val token = refObj.get("token")?.asString ?: return null
                val category = refObj.get("category")?.asString ?: return null
                val refVersion = refObj.get("version")?.asString ?: return null
                val rawSha = refObj.get("rawSha256")?.asString ?: return null
                val bodySha = refObj.get("bodySha256")?.asString ?: return null
                val rules = refObj.get("rules")?.asInt ?: return null
                geositeRefs.add(
                    DirectCoreGeoSiteRef(token, category, refVersion, rawSha, bodySha, rules)
                )
            }
            DirectCoreRuleSnapshot(
                version = version,
                ruleText = ruleText,
                ruleSets = ruleSets,
                bindings = bindings,
                dnsUpstream = dnsUpstream,
                mtu = mtu,
                geositeRefs = geositeRefs,
                fakeIP = obj.boolOr("fakeIP", true),
                sniffing = obj.boolOr("sniffing", false),
                fragment = obj.boolOr("fragment", false),
                remoteDns = obj.stringOr("remoteDns", "1.1.1.1:53"),
                mux = obj.boolOr("mux", false),
            )
        } catch (_: RuntimeException) {
            null
        }
    }
}

internal interface DirectCoreRulesPersistence {
    fun readEditor(): DirectCoreEditorSnapshot?
    fun writeEditor(editor: DirectCoreEditorSnapshot): Boolean
    fun readActivation(): DirectCoreActivationSnapshot?
    fun writeActivation(activation: DirectCoreActivationSnapshot): Boolean
}

internal object MmkvDirectCoreRulesPersistence : DirectCoreRulesPersistence {
    internal const val KEY_EDITOR = "pref_direct_core_rules_editor_v1"
    internal const val KEY_ACTIVATION = "pref_direct_core_rules_activation_v1"

    override fun readEditor(): DirectCoreEditorSnapshot? =
        DirectCoreRulesCodec.decodeEditor(MmkvManager.decodeSettingsString(KEY_EDITOR))

    override fun writeEditor(editor: DirectCoreEditorSnapshot): Boolean =
        MmkvManager.encodeSettings(KEY_EDITOR, DirectCoreRulesCodec.encodeEditor(editor))

    override fun readActivation(): DirectCoreActivationSnapshot? =
        DirectCoreRulesCodec.decodeActivation(MmkvManager.decodeSettingsString(KEY_ACTIVATION))

    override fun writeActivation(activation: DirectCoreActivationSnapshot): Boolean =
        MmkvManager.encodeSettings(KEY_ACTIVATION, DirectCoreRulesCodec.encodeActivation(activation))
}

internal sealed interface DirectCoreValidationResult {
    data class Valid(
        val configJson: String,
        val report: DirectCorePreflightReport,
        val profilesByGuid: Map<String, ProfileItem>,
        val snapshot: DirectCoreRuleSnapshot? = null,
        val geositeRefs: List<DirectCoreGeoSiteRef> = emptyList(),
    ) : DirectCoreValidationResult

    data class Invalid(
        val message: String,
        val report: DirectCorePreflightReport? = null,
    ) : DirectCoreValidationResult
}

internal sealed interface DirectCorePreviewResult {
    data class Success(val report: DirectCoreExplainReport) : DirectCorePreviewResult
    data class Failure(val message: String, val report: DirectCoreExplainReport? = null) : DirectCorePreviewResult
}

internal sealed interface DirectCoreRuleQueueResult {
    data class Accepted(val state: DirectCoreRulesState, val snapshot: DirectCoreRuleSnapshot) : DirectCoreRuleQueueResult
    data class Rejected(val validation: DirectCoreValidationResult.Invalid, val state: DirectCoreRulesState) : DirectCoreRuleQueueResult
    data class Failure(val message: String, val state: DirectCoreRulesState) : DirectCoreRuleQueueResult
}

internal sealed interface DirectCoreRuleDraftResult {
    data class Success(val state: DirectCoreRulesState, val snapshot: DirectCoreRuleSnapshot) : DirectCoreRuleDraftResult
    data class Failure(val message: String, val state: DirectCoreRulesState) : DirectCoreRuleDraftResult
}

internal class DirectCoreRulesRepository(
    private val persistence: DirectCoreRulesPersistence = MmkvDirectCoreRulesPersistence,
) {
    fun load(): DirectCoreRulesState {
        val editor = persistence.readEditor() ?: DirectCoreEditorSnapshot()
        val activation = persistence.readActivation() ?: DirectCoreActivationSnapshot()
        return DirectCoreRulesState(
            nextVersion = editor.nextVersion,
            draft = editor.draft,
            pending = editor.pending,
            lastSuccessful = activation.lastSuccessful,
            activeVersion = activation.activeVersion,
        ).normalizedNextVersion()
    }

    private fun DirectCoreRulesState.normalizedNextVersion(): DirectCoreRulesState {
        val minNext = listOfNotNull(draft?.version, pending?.version, lastSuccessful?.version)
            .maxOrNull()
            ?.plus(1L)
            ?: 1L
        return if (nextVersion < minNext) copy(nextVersion = minNext) else this
    }

    fun saveDraft(content: DirectCoreRuleContent): DirectCoreRuleDraftResult {
        val state = load()
        val snapshot = DirectCoreRuleSnapshot(
            version = state.nextVersion,
            ruleText = content.ruleText,
            ruleSets = content.ruleSets,
            bindings = content.bindings,
            dnsUpstream = content.dnsUpstream,
            mtu = content.mtu,
            geositeRefs = content.geositeRefs,
            fakeIP = content.fakeIP,
            sniffing = content.sniffing,
            fragment = content.fragment,
            remoteDns = content.remoteDns,
            mux = content.mux,
        )
        val editor = DirectCoreEditorSnapshot(
            nextVersion = state.nextVersion + 1L,
            draft = snapshot,
            pending = state.pending,
        )
        val next = state.withEditor(editor)
        if (!persistence.writeEditor(editor)) {
            return DirectCoreRuleDraftResult.Failure("direct-core: failed to persist rule draft", state)
        }
        return DirectCoreRuleDraftResult.Success(next, snapshot)
    }

    /** The editor may avoid work only when the exact configuration is already
     * queued or last successful. A different draft, including changed source
     * pins, must be saved/validated normally. Activation still validates independently. */
    fun unchangedCandidate(content: DirectCoreRuleContent): DirectCoreRulesState? {
        val state = load()
        val candidate = state.activationCandidate() ?: return null
        if (candidate.content() != content) return null
        if (state.draft != null && state.draft.content() != content) return null
        return state
    }

    fun queuePending(
        content: DirectCoreRuleContent,
        validate: (DirectCoreRuleSnapshot) -> DirectCoreValidationResult,
    ): DirectCoreRuleQueueResult {
        val state = load()
        val candidate = DirectCoreRuleSnapshot(
            version = state.nextVersion,
            ruleText = content.ruleText,
            ruleSets = content.ruleSets,
            bindings = content.bindings,
            dnsUpstream = content.dnsUpstream,
            mtu = content.mtu,
            geositeRefs = content.geositeRefs,
            fakeIP = content.fakeIP,
            sniffing = content.sniffing,
            fragment = content.fragment,
            remoteDns = content.remoteDns,
            mux = content.mux,
        )
        val validation = try {
            validate(candidate)
        } catch (_: RuntimeException) {
            return DirectCoreRuleQueueResult.Failure("direct-core: preflight failed", state)
        } catch (_: LinkageError) {
            return DirectCoreRuleQueueResult.Failure("direct-core: preflight failed", state)
        }
        if (validation is DirectCoreValidationResult.Invalid) {
            return DirectCoreRuleQueueResult.Rejected(validation, state)
        }
        val resolvedCandidate = (validation as? DirectCoreValidationResult.Valid)?.snapshot
            ?: candidate.copy(
                geositeRefs = (validation as? DirectCoreValidationResult.Valid)?.geositeRefs.orEmpty()
            )
        val editor = DirectCoreEditorSnapshot(
            nextVersion = state.nextVersion + 1L,
            draft = resolvedCandidate,
            pending = resolvedCandidate,
        )
        val next = state.withEditor(editor)
        if (!persistence.writeEditor(editor)) {
            return DirectCoreRuleQueueResult.Failure("direct-core: failed to persist pending rules", state)
        }
        return DirectCoreRuleQueueResult.Accepted(next, resolvedCandidate)
    }

    fun recordActivationSuccess(snapshot: DirectCoreRuleSnapshot): Boolean {
        if (snapshot.version <= 0L) return false
        val activation = DirectCoreActivationSnapshot(
            lastSuccessful = snapshot,
            activeVersion = snapshot.version,
        )
        if (!persistence.writeActivation(activation)) return false
        val editor = persistence.readEditor()
        if (editor != null && editor.pending?.version == snapshot.version) {
            // Best effort: pending is consumed once this exact version started successfully.
            persistence.writeEditor(editor.copy(pending = null))
        }
        return true
    }

    fun recordStopped(): Boolean {
        val activation = persistence.readActivation() ?: return true
        if (activation.activeVersion == null) return true
        return persistence.writeActivation(activation.copy(activeVersion = null))
    }
}

internal object DirectCoreRuleEngine {
    private const val MAX_CONFIG_BYTES = 1024 * 1024
    private const val MAX_RULE_TEXT_BYTES = 16 * 1024 * 1024

    fun resolveBindingProfiles(
        snapshot: DirectCoreRuleSnapshot,
        repository: DirectCoreNodeRepository,
    ): Pair<Map<String, ProfileItem>, String?> {
        if (snapshot.bindings.isEmpty()) {
            return emptyMap<String, ProfileItem>() to "direct-core: at least one policy binding is required"
        }
        val profiles = linkedMapOf<String, ProfileItem>()
        val seenAliases = mutableSetOf<String>()
        for (binding in snapshot.bindings) {
            val alias = binding.alias.trim()
            if (alias.isEmpty()) {
                return emptyMap<String, ProfileItem>() to "direct-core: policy alias is required"
            }
            val lowAlias = alias.lowercase(Locale.ROOT)
            if (lowAlias == "direct" || lowAlias == "reject" || lowAlias == "final") {
                return emptyMap<String, ProfileItem>() to "direct-core: policy alias conflicts with a reserved name"
            }
            if (!seenAliases.add(lowAlias)) {
                return emptyMap<String, ProfileItem>() to "direct-core: duplicate policy alias"
            }
            val guid = binding.guid.trim()
            if (guid.isEmpty()) {
                return emptyMap<String, ProfileItem>() to "direct-core: policy binding requires a stable node GUID"
            }
            val record = repository.findByGuid(guid)
                ?: return emptyMap<String, ProfileItem>() to "direct-core: bound node is missing or was replaced"
            val chainError = implicitChainError(record)
            if (chainError != null) {
                return emptyMap<String, ProfileItem>() to chainError
            }
            if (record.profile.configType == EConfigType.PROXYCHAIN) {
                val members = try {
                    CoreProxyChainSupport.parseMemberRemarks(record.profile.proxyChainProfileList, record.profile.proxyChainProfiles)
                } catch (_: Exception) {
                    return emptyMap<String, ProfileItem>() to "direct-core: invalid proxy chain members"
                }
                if (members.size != 2) return emptyMap<String, ProfileItem>() to "direct-core: proxy chain requires exactly 2 hops"
                val stableMembers = mutableListOf<String>()
                for (remark in members) {
                    val (member, error) = resolveNodeByRemarks(remark, repository)
                    if (member == null || error != null) return emptyMap<String, ProfileItem>() to (error ?: "direct-core: missing chain member")
                    if (member.guid == guid || member.guid in stableMembers ||
                        member.profile.configType == EConfigType.PROXYCHAIN || implicitChainError(member) != null) {
                        return emptyMap<String, ProfileItem>() to "direct-core: duplicate, nested or unsupported chain member"
                    }
                    stableMembers.add(member.guid)
                    profiles[member.guid] = member.profile.copy()
                }
                // In-memory activation snapshot only: freeze stable GUIDs after resolving
                // the existing UI's saved remarks. Never rewrite the stored profile.
                profiles[guid] = record.profile.copy(proxyChainProfileList = stableMembers, proxyChainProfiles = null)
            } else {
                profiles[guid] = record.profile.copy()
            }
        }
        return profiles to null
    }

    fun resolveNodeByRemarks(
        remarks: String,
        repository: DirectCoreNodeRepository,
    ): Pair<DirectCoreNodeRecord?, String?> {
        val matches = repository.findByRemarks(remarks.trim())
        return when (matches.size) {
            1 -> matches.single() to null
            0 -> null to "direct-core: bound node is missing or was replaced"
            else -> null to "direct-core: ambiguous node name; select a stable node GUID"
        }
    }

    private fun implicitChainError(record: DirectCoreNodeRecord): String? {
        val profile = record.profile
        if (!profile.browserDialerMode.isNullOrBlank()) {
            return "direct-core: browser dialer is unsupported"
        }
        if (profile.configType != EConfigType.PROXYCHAIN && (!profile.proxyChainProfiles.isNullOrBlank() || !profile.proxyChainProfileList.isNullOrEmpty())) {
            return "direct-core: proxy chain nodes are unsupported"
        }
        val subscription = record.subscription
        if (subscription != null &&
            (!subscription.prevProfile.isNullOrBlank() || !subscription.nextProfile.isNullOrBlank())
        ) {
            return "direct-core: implicit subscription chain is unsupported"
        }
        return null
    }

    private data class GeoSitePlan(
        val snapshot: DirectCoreRuleSnapshot,
        val files: List<DirectCoreRuleSetFile>,
    )

    private fun planGeoSite(
        snapshot: DirectCoreRuleSnapshot,
        provider: DirectCoreGeoSiteProvider,
    ): Pair<GeoSitePlan?, String?> {
        val references = DirectCoreGeoSiteReferenceExtractor.extract(snapshot.ruleText)
        if (references.isEmpty()) {
            return GeoSitePlan(snapshot.copy(geositeRefs = emptyList()), emptyList()) to null
        }
        val resolved = try {
            provider.resolve(references, snapshot.geositeRefs)
        } catch (_: RuntimeException) {
            return null to "direct-core: geosite resolution failed"
        } catch (_: LinkageError) {
            return null to "direct-core: geosite resolution failed"
        }
        if (resolved is DirectCoreGeoSiteResolveResult.Failure) {
            return null to resolved.message
        }
        resolved as DirectCoreGeoSiteResolveResult.Success
        if (resolved.refs.size != references.size || resolved.files.size != references.size) {
            return null to "direct-core: geosite resolution incomplete"
        }
        val refByToken = linkedMapOf<String, DirectCoreGeoSiteRef>()
        for (ref in resolved.refs) {
            val token = ref.token.lowercase(Locale.ROOT)
            if (refByToken.put(token, ref) != null) {
                return null to "direct-core: duplicate geosite reference"
            }
        }
        val fileById = linkedMapOf<String, DirectCoreRuleSetFile>()
        for (file in resolved.files) {
            val id = file.id.trim().lowercase(Locale.ROOT)
            if (fileById.put(id, file) != null) {
                return null to "direct-core: duplicate geosite rule set file"
            }
            val token = id.removePrefix("geosite:")
            val ref = refByToken[token]
                ?: return null to "direct-core: geosite resolution mismatch"
            if (file.sha256.lowercase(Locale.ROOT) != ref.bodySha256.lowercase(Locale.ROOT)) {
                return null to "direct-core: geosite resolution mismatch"
            }
        }
        val refs = mutableListOf<DirectCoreGeoSiteRef>()
        for (reference in references) {
            refs.add(refByToken[reference] ?: return null to "direct-core: geosite resolution mismatch")
        }
        return GeoSitePlan(
            snapshot = snapshot.copy(geositeRefs = refs),
            files = resolved.files,
        ) to null
    }

    fun buildPreflightConfig(
        snapshot: DirectCoreRuleSnapshot,
        repository: DirectCoreNodeRepository,
        ruleSetFiles: List<DirectCoreRuleSetFile> = emptyList(),
    ): Pair<String?, DirectCoreValidationResult.Invalid?> {
        val (profiles, error) = resolveBindingProfiles(snapshot, repository)
        if (error != null) {
            return null to DirectCoreValidationResult.Invalid(error)
        }
        return buildPreflightWithProfiles(snapshot, profiles, ruleSetFiles)
    }

    private fun buildPreflightWithProfiles(
        snapshot: DirectCoreRuleSnapshot,
        profiles: Map<String, ProfileItem>,
        ruleSetFiles: List<DirectCoreRuleSetFile>,
    ): Pair<String?, DirectCoreValidationResult.Invalid?> {
        val built = DirectCoreProfileMapper.buildRuleTextConfig(
            ruleText = snapshot.ruleText,
            ruleSets = snapshot.ruleSets,
            bindings = snapshot.bindings,
            profilesByGuid = profiles,
            dnsUpstream = snapshot.dnsUpstream,
            mtu = snapshot.mtu,
            fakeIP = snapshot.fakeIP,
            sniffing = snapshot.sniffing,
            fragment = snapshot.fragment,
            remoteDns = snapshot.remoteDns,
            mux = snapshot.mux,
            allowUnresolvedServer = true,
            ruleSetFiles = ruleSetFiles,
        )
        return when (built) {
            is DirectCoreProfileMapper.Result.Success -> built.json to null
            is DirectCoreProfileMapper.Result.Failure -> null to DirectCoreValidationResult.Invalid(built.message)
        }
    }

    fun buildActivationConfig(
        snapshot: DirectCoreRuleSnapshot,
        profilesByGuid: Map<String, ProfileItem>,
        endpointResolver: DirectCoreEndpointResolver?,
        isCancelled: () -> Boolean = { false },
        geositeProvider: DirectCoreGeoSiteProvider = AndroidDirectCoreGeoSiteProvider,
        preparedFiles: List<DirectCoreRuleSetFile>? = null,
    ): DirectCoreProfileMapper.Result {
        // First activation may reuse the exact verified path/digest manifest. Native New
        // independently reads and hashes the file at activation; no cached bytes or trust
        // in mtime. Reload must resolve/verify again before disturbing the old engine.
        val (plan, planError) = if (preparedFiles != null) GeoSitePlan(snapshot, preparedFiles) to null
            else planGeoSite(snapshot, geositeProvider)
        if (planError != null || plan == null) {
            return DirectCoreProfileMapper.failure(planError ?: "direct-core: geosite resolution failed")
        }
        return DirectCoreProfileMapper.buildRuleTextConfig(
            ruleText = plan.snapshot.ruleText,
            ruleSets = plan.snapshot.ruleSets,
            bindings = plan.snapshot.bindings,
            profilesByGuid = profilesByGuid,
            dnsUpstream = plan.snapshot.dnsUpstream,
            mtu = plan.snapshot.mtu,
            fakeIP = plan.snapshot.fakeIP,
            sniffing = plan.snapshot.sniffing,
            fragment = plan.snapshot.fragment,
            remoteDns = plan.snapshot.remoteDns,
            mux = plan.snapshot.mux,
            allowUnresolvedServer = false,
            endpointResolver = endpointResolver,
            isCancelled = isCancelled,
            ruleSetFiles = plan.files,
        )
    }

    internal data class PreparedCandidate(
        val snapshot: DirectCoreRuleSnapshot,
        val profilesByGuid: Map<String, ProfileItem>,
        val configJson: String,
        val ruleSetFiles: List<DirectCoreRuleSetFile>,
    )

    /** Resolve pinned rule data, freeze bindings and validate the configuration shape.
     *  No native compilation here: saving performs preflight, while activation performs
     *  full validation in the actual native start after endpoint resolution. */
    fun prepareCandidate(
        snapshot: DirectCoreRuleSnapshot,
        repository: DirectCoreNodeRepository,
        geositeProvider: DirectCoreGeoSiteProvider = AndroidDirectCoreGeoSiteProvider,
        onTiming: ((String, Long) -> Unit)? = null,
    ): Pair<PreparedCandidate?, DirectCoreValidationResult.Invalid?> {
        var tick = System.nanoTime()
        fun elapsed(stage: String) {
            val now = System.nanoTime()
            onTiming?.invoke(stage, (now - tick) / 1_000_000)
            tick = now
        }
        val (plan, planError) = planGeoSite(snapshot, geositeProvider)
        elapsed("geo")
        if (planError != null || plan == null) {
            return null to DirectCoreValidationResult.Invalid(planError ?: "direct-core: geosite resolution failed")
        }
        val resolved = plan.snapshot
        val (profiles, resolveError) = resolveBindingProfiles(resolved, repository)
        elapsed("nodes")
        if (resolveError != null) return null to DirectCoreValidationResult.Invalid(resolveError)
        val (config, buildError) = buildPreflightWithProfiles(resolved, profiles, plan.files)
        if (buildError != null || config == null) {
            return null to (buildError ?: DirectCoreValidationResult.Invalid("direct-core: configuration failed"))
        }
        if (config.toByteArray(Charsets.UTF_8).size > MAX_CONFIG_BYTES) {
            return null to DirectCoreValidationResult.Invalid("direct-core: configuration exceeds native size limit")
        }
        if (resolved.ruleText.toByteArray(Charsets.UTF_8).size > MAX_RULE_TEXT_BYTES) {
            return null to DirectCoreValidationResult.Invalid("direct-core: rule text is too large")
        }
        elapsed("config")
        return PreparedCandidate(resolved, profiles, config, plan.files.toList()) to null
    }

    fun validateCandidate(
        snapshot: DirectCoreRuleSnapshot,
        repository: DirectCoreNodeRepository,
        inspector: DirectCoreInspector,
        geositeProvider: DirectCoreGeoSiteProvider = AndroidDirectCoreGeoSiteProvider,
        onTiming: ((String, Long) -> Unit)? = null,
    ): DirectCoreValidationResult {
        val (prepared, error) = prepareCandidate(snapshot, repository, geositeProvider, onTiming)
        if (error != null || prepared == null) {
            return error ?: DirectCoreValidationResult.Invalid("direct-core: configuration failed")
        }
        val tick = System.nanoTime()
        val report = inspector.preflight(prepared.configJson)
        onTiming?.invoke("native", (System.nanoTime() - tick) / 1_000_000)
        if (!report.valid) {
            val message = report.error.ifBlank { "direct-core: preflight failed" }
            return DirectCoreValidationResult.Invalid(message, report)
        }
        return DirectCoreValidationResult.Valid(
            configJson = prepared.configJson,
            report = report,
            profilesByGuid = prepared.profilesByGuid,
            snapshot = prepared.snapshot,
            geositeRefs = prepared.snapshot.geositeRefs,
        )
    }

    fun preview(
        snapshot: DirectCoreRuleSnapshot,
        repository: DirectCoreNodeRepository,
        inspector: DirectCoreInspector,
        host: String,
        port: Int,
        network: String,
        geositeProvider: DirectCoreGeoSiteProvider = AndroidDirectCoreGeoSiteProvider,
    ): DirectCorePreviewResult {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) return DirectCorePreviewResult.Failure("direct-core: preview target is required")
        if (port !in 1..65535) return DirectCorePreviewResult.Failure("direct-core: preview port is out of range")
        val cleanNetwork = network.trim().lowercase(Locale.ROOT)
        if (cleanNetwork != "tcp" && cleanNetwork != "udp") {
            return DirectCorePreviewResult.Failure("direct-core: preview network must be tcp or udp")
        }
        val (plan, planError) = planGeoSite(snapshot, geositeProvider)
        if (planError != null || plan == null) {
            return DirectCorePreviewResult.Failure(
                planError ?: "direct-core: geosite resolution failed"
            )
        }
        val (config, buildError) = buildPreflightConfig(plan.snapshot, repository, plan.files)
        if (buildError != null || config == null) {
            return DirectCorePreviewResult.Failure(buildError?.message ?: "direct-core: configuration failed")
        }
        val report = inspector.explain(config, cleanHost, port, cleanNetwork)
        if (!report.ok) {
            return DirectCorePreviewResult.Failure(
                report.error.ifBlank { "direct-core: preview failed" },
                report,
            )
        }
        return DirectCorePreviewResult.Success(report)
    }
}
