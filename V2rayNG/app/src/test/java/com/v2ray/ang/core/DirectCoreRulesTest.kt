package com.v2ray.ang.core

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectCoreRulesTest {
    private val uuid = "00000000-0000-4000-8000-000000000001"
    private val publicKey = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"

    private fun profile(
        remarks: String = "node",
        server: String = "192.0.2.5",
        serverName: String = "www.example.org",
    ) = ProfileItem.create(EConfigType.VLESS).apply {
        this.remarks = remarks
        this.server = server
        serverPort = "443"
        password = uuid
        method = "none"
        security = AppConfig.REALITY
        network = "tcp"
        headerType = "none"
        sni = serverName
        this.publicKey = this@DirectCoreRulesTest.publicKey
        shortId = "0123456789abcdef"
        fingerPrint = "chrome"
        flow = "xtls-rprx-vision"
    }

    private fun record(
        guid: String,
        profile: ProfileItem,
        subscription: SubscriptionItem? = null,
    ) = DirectCoreNodeRecord(guid, profile, subscription)

    private class FakeRepository(
        val records: MutableMap<String, DirectCoreNodeRecord> = linkedMapOf(),
    ) : DirectCoreNodeRepository {
        var guidLookups = 0
        override fun findByGuid(guid: String): DirectCoreNodeRecord? {
            guidLookups++
            return records[guid.trim()]
        }

        override fun findByRemarks(remarks: String): List<DirectCoreNodeRecord> =
            records.values.filter { it.profile.remarks.trim() == remarks.trim() }
    }

    private class FakeInspector(
        var preflightHandler: (String) -> DirectCorePreflightReport = { config ->
            val root = JsonParser.parseString(config).asJsonObject
            val hasDomainServer = root.getAsJsonArray("outbounds").any { item ->
                val server = item.asJsonObject.get("server").asString
                server.any { it.isLetter() } && !server.any { it == ':' && false }
            }
            if (hasDomainServer) {
                DirectCorePreflightReport(
                    ok = true,
                    status = DirectCorePreflightStatus.PENDING,
                    configReady = false,
                    pendingResolution = true,
                    pendingOutboundIds = listOf("outbound-123456789abc"),
                    ruleText = DirectCoreRuleStats(valid = 2, ignored = 0),
                    finalLine = 3,
                )
            } else {
                DirectCorePreflightReport(
                    ok = true,
                    status = DirectCorePreflightStatus.READY,
                    configReady = true,
                    ruleText = DirectCoreRuleStats(valid = 2, ignored = 0),
                    finalLine = 3,
                )
            }
        },
        var explainHandler: (String, String, Int, String) -> DirectCoreExplainReport = { _, _, _, _ ->
            DirectCoreExplainReport(
                ok = true,
                status = "ok",
                expectedAction = "proxy",
                policyAlias = "AI服务",
                outboundId = "outbound-abcdef123456",
                sourceId = "ruleText",
                topLine = 2,
                matched = true,
            )
        },
    ) : DirectCoreInspector {
        var preflightCalls = 0
        var explainCalls = 0
        var lastConfig: String? = null
        var lastExplainArgs: List<Any>? = null

        override fun preflight(configJson: String): DirectCorePreflightReport {
            preflightCalls++
            lastConfig = configJson
            return preflightHandler(configJson)
        }

        override fun explain(
            configJson: String,
            host: String,
            port: Int,
            network: String,
        ): DirectCoreExplainReport {
            explainCalls++
            lastConfig = configJson
            lastExplainArgs = listOf(host, port, network)
            return explainHandler(configJson, host, port, network)
        }
    }

    private class MemoryPersistence : DirectCoreRulesPersistence {
        var editor: DirectCoreEditorSnapshot? = null
        var activation: DirectCoreActivationSnapshot? = null
        var failEditorWrite = false
        var failActivationWrite = false
        var editorWrites = 0
        var activationWrites = 0

        override fun readEditor(): DirectCoreEditorSnapshot? = editor
        override fun writeEditor(editor: DirectCoreEditorSnapshot): Boolean {
            editorWrites++
            if (failEditorWrite) return false
            this.editor = editor
            return true
        }

        override fun readActivation(): DirectCoreActivationSnapshot? = activation
        override fun writeActivation(activation: DirectCoreActivationSnapshot): Boolean {
            activationWrites++
            if (failActivationWrite) return false
            this.activation = activation
            return true
        }
    }

    private fun content(
        ruleText: String = defaultRules(),
        ruleSets: List<DirectCoreRuleSet> = emptyList(),
        bindings: List<DirectCorePolicyBinding> = listOf(
            DirectCorePolicyBinding("AI服务", "guid-a"),
            DirectCorePolicyBinding("流媒体", "guid-b"),
            DirectCorePolicyBinding("默认代理", "guid-b"),
        ),
        dns: String = "192.0.2.53:53",
        mtu: Int = 1500,
    ) = DirectCoreRuleContent(ruleText, ruleSets, bindings, dns, mtu)

    private fun defaultRules() = """
        [Rule]
        DOMAIN-SUFFIX,openai.com,AI服务
        DOMAIN-SUFFIX,youtube.com,流媒体
        DOMAIN-KEYWORD,adtracker,REJECT
        IP-CIDR,192.168.0.0/16,DIRECT,no-resolve
        FINAL,默认代理
    """.trimIndent()

    private fun snapshotA(
        version: Long = 1L,
        text: String = defaultRules(),
        bindings: List<DirectCorePolicyBinding> = listOf(
            DirectCorePolicyBinding("AI服务", "guid-a"),
            DirectCorePolicyBinding("流媒体", "guid-b"),
            DirectCorePolicyBinding("默认代理", "guid-b"),
        ),
    ) = DirectCoreRuleSnapshot(version, text, emptyList(), bindings, "192.0.2.53:53", 1500)

    @Test
    fun coreOptionsPersistAndMapToNativeConfiguration() {
        val snapshot = snapshotA().copy(fakeIP = false, sniffing = true, fragment = true, remoteDns = "192.0.2.54:53", mux = true)
        val editor = DirectCoreEditorSnapshot(nextVersion = 2L, draft = snapshot, pending = snapshot)
        val roundTrip = DirectCoreRulesCodec.decodeEditor(DirectCoreRulesCodec.encodeEditor(editor))!!
        assertEquals(snapshot, roundTrip.pending)
        assertEquals(snapshot.fakeIP, roundTrip.draft!!.content().fakeIP)
        val repo = FakeRepository(linkedMapOf("guid-a" to record("guid-a", profile()), "guid-b" to record("guid-b", profile())))
        val (config, error) = DirectCoreRuleEngine.buildPreflightConfig(snapshot, repo)
        assertNull(error)
        val root = JsonParser.parseString(config!!).asJsonObject
        assertTrue(root.get("sniffing").asBoolean)
        assertTrue(root.get("fragment").asBoolean)
        assertTrue(root.get("mux").asBoolean)
        assertFalse(root.getAsJsonObject("dns").get("fakeIP").asBoolean)
        assertEquals("192.0.2.54:53", root.getAsJsonObject("dns").get("remote").asString)
        val activation = DirectCoreRuleEngine.buildActivationConfig(snapshot, mapOf("guid-a" to profile(), "guid-b" to profile()), null)
        assertTrue(activation is DirectCoreProfileMapper.Result.Success)
        assertEquals(root, JsonParser.parseString((activation as DirectCoreProfileMapper.Result.Success).json).asJsonObject)
    }

    @Test
    fun regressionRestoredOptionsSurviveProcessRestartAndReactivation() {
        val profiles = mapOf("guid-a" to profile(), "guid-b" to profile())
        val repo = FakeRepository(linkedMapOf(
            "guid-a" to record("guid-a", profiles.getValue("guid-a")),
            "guid-b" to record("guid-b", profiles.getValue("guid-b")),
        ))
        for (bits in 0 until 16) {
            val restored = snapshotA(version = 13L).copy(
                fakeIP = bits and 1 != 0,
                sniffing = bits and 2 != 0,
                fragment = bits and 4 != 0,
                mux = bits and 8 != 0,
            )
            val previous = restored.copy(version = 12L, fakeIP = !restored.fakeIP)
            val persistence = MemoryPersistence()
            persistence.editor = DirectCoreRulesCodec.decodeEditor(
                DirectCoreRulesCodec.encodeEditor(DirectCoreEditorSnapshot(14L, restored, restored))
            )
            persistence.activation = DirectCoreRulesCodec.decodeActivation(
                DirectCoreRulesCodec.encodeActivation(DirectCoreActivationSnapshot(previous, null))
            )
            val first = DirectCoreRulesRepository(persistence)
            assertEquals(restored, first.load().activationCandidate(), "pending bits=$bits")
            assertTrue(first.recordActivationSuccess(restored))
            assertTrue(first.recordStopped())
            persistence.editor = DirectCoreRulesCodec.decodeEditor(
                DirectCoreRulesCodec.encodeEditor(persistence.editor!!)
            )
            persistence.activation = DirectCoreRulesCodec.decodeActivation(
                DirectCoreRulesCodec.encodeActivation(persistence.activation!!)
            )
            val restart = DirectCoreRulesRepository(persistence).load()
            assertNull(restart.pending, "pending should clear")
            assertNull(restart.activeVersion, "stopped should not be marked active")
            val candidate = restart.activationCandidate()!!
            assertEquals(restored, candidate, "restored bits=$bits")
            val (preflight, error) = DirectCoreRuleEngine.buildPreflightConfig(candidate, repo)
            assertNull(error)
            val active = DirectCoreRuleEngine.buildActivationConfig(candidate, profiles, null)
            assertTrue(active is DirectCoreProfileMapper.Result.Success)
            assertEquals(JsonParser.parseString(preflight!!),
                JsonParser.parseString((active as DirectCoreProfileMapper.Result.Success).json))
        }
    }

    @Test
    fun buildsGroupsOutboundsAndPreservesRuleTextForTwoNodes() {
        val profiles = mapOf(
            "guid-a" to profile("A节点", "192.0.2.5"),
            "guid-b" to profile("B节点", "192.0.2.6", "b.example.org"),
        )
        val snapshot = snapshotA()
        val result = DirectCoreProfileMapper.buildRuleTextConfig(
            ruleText = snapshot.ruleText,
            ruleSets = snapshot.ruleSets,
            bindings = snapshot.bindings,
            profilesByGuid = profiles,
            dnsUpstream = snapshot.dnsUpstream,
            mtu = snapshot.mtu,
            allowUnresolvedServer = true,
        )
        assertTrue(result is DirectCoreProfileMapper.Result.Success, (result as? DirectCoreProfileMapper.Result.Failure)?.message)
        val root = JsonParser.parseString((result as DirectCoreProfileMapper.Result.Success).json).asJsonObject
        assertEquals(snapshot.ruleText, root.get("ruleText").asString)
        assertEquals(2, root.getAsJsonArray("outbounds").size())
        val groups = root.getAsJsonObject("groups")
        assertEquals("node-1", groups.get("AI服务").asString)
        assertEquals("node-2", groups.get("流媒体").asString)
        assertEquals("node-2", groups.get("默认代理").asString)
        assertEquals("192.0.2.5", root.getAsJsonArray("outbounds")[0].asJsonObject.get("server").asString)
        assertEquals("192.0.2.6", root.getAsJsonArray("outbounds")[1].asJsonObject.get("server").asString)
    }

    @Test
    fun snapshotPersistsOnlyGuidsAndRulesNotCredentials() {
        val persistence = MemoryPersistence()
        val repository = DirectCoreRulesRepository(persistence)
        val saved = repository.saveDraft(content()) as DirectCoreRuleDraftResult.Success
        val encoded = DirectCoreRulesCodec.encodeEditor(persistence.editor!!)
        assertTrue(encoded.contains("guid-a") && encoded.contains("guid-b"))
        assertFalse(encoded.contains(uuid), "snapshot must not persist credentials")
        assertFalse(encoded.contains(publicKey), "snapshot must not persist public key")
        assertFalse(encoded.contains("\"server\""), "snapshot must not persist node endpoints")
        assertFalse(encoded.contains("192.0.2.6"), "snapshot must not persist node endpoints")
        val decoded = DirectCoreRulesCodec.decodeEditor(encoded)!!
        assertEquals(saved.snapshot.ruleText, decoded.draft?.ruleText)
        assertEquals(saved.snapshot.bindings, decoded.draft?.bindings)
        assertEquals(saved.snapshot.version, decoded.draft?.version)
    }

    @Test
    fun swappingBindingsDoesNotRewriteRuleTextOrRules() {
        val base = snapshotA()
        val swapped = snapshotA(
            text = base.ruleText,
            bindings = listOf(
                DirectCorePolicyBinding("AI服务", "guid-b"),
                DirectCorePolicyBinding("流媒体", "guid-a"),
                DirectCorePolicyBinding("默认代理", "guid-a"),
            ),
        )
        val profiles = mapOf(
            "guid-a" to profile("A节点", "192.0.2.5"),
            "guid-b" to profile("B节点", "192.0.2.6", "b.example.org"),
        )
        fun build(s: DirectCoreRuleSnapshot): JsonObject {
            val result = DirectCoreProfileMapper.buildRuleTextConfig(
                s.ruleText, s.ruleSets, s.bindings, profiles, s.dnsUpstream, s.mtu, allowUnresolvedServer = true,
            ) as DirectCoreProfileMapper.Result.Success
            return JsonParser.parseString(result.json).asJsonObject
        }
        val first = build(base)
        val second = build(swapped)
        assertEquals(first.get("ruleText").asString, second.get("ruleText").asString)
        assertEquals("node-1", first.getAsJsonObject("groups").get("AI服务").asString)
        assertEquals("192.0.2.5", first.getAsJsonArray("outbounds")[0].asJsonObject.get("server").asString)
        assertEquals("node-1", second.getAsJsonObject("groups").get("AI服务").asString)
        assertEquals("192.0.2.6", second.getAsJsonArray("outbounds")[0].asJsonObject.get("server").asString)
    }

    @Test
    fun preflightPendingResolutionIsQueuedWithoutNetworkResolution() {
        val repo = FakeRepository(
            linkedMapOf(
                "guid-a" to record("guid-a", profile("A", "node.example")),
                "guid-b" to record("guid-b", profile("B", "192.0.2.6")),
            )
        )
        val inspector = FakeInspector()
        val persistence = MemoryPersistence()
        val store = DirectCoreRulesRepository(persistence)
        val result = store.queuePending(content(bindings = listOf(
            DirectCorePolicyBinding("AI服务", "guid-a"),
            DirectCorePolicyBinding("默认代理", "guid-b"),
        ))) { candidate ->
            DirectCoreRuleEngine.validateCandidate(candidate, repo, inspector)
        }
        assertTrue(result is DirectCoreRuleQueueResult.Accepted, (result as? DirectCoreRuleQueueResult.Rejected)?.validation?.message)
        val accepted = result as DirectCoreRuleQueueResult.Accepted
        assertEquals(1, inspector.preflightCalls)
        val config = JsonParser.parseString(inspector.lastConfig!!).asJsonObject
        assertEquals("node.example", config.getAsJsonArray("outbounds")[0].asJsonObject.get("server").asString)
        val validation = DirectCoreRuleEngine.validateCandidate(accepted.snapshot, repo, inspector) as DirectCoreValidationResult.Valid
        assertTrue(validation.report.pending)
        assertFalse(validation.report.configReady)
        assertTrue(accepted.snapshot.ruleText.contains("FINAL,默认代理"))
        assertEquals(1L, accepted.snapshot.version)
    }

    @Test
    fun preflightErrorBlocksPendingAndKeepsLastSuccessfulAndPending() {
        val repo = FakeRepository(
            linkedMapOf(
                "guid-a" to record("guid-a", profile("A")),
                "guid-b" to record("guid-b", profile("B", "192.0.2.6")),
            )
        )
        val inspector = FakeInspector()
        val persistence = MemoryPersistence()
        val old = snapshotA(version = 4L)
        persistence.activation = DirectCoreActivationSnapshot(lastSuccessful = old, activeVersion = null)
        persistence.editor = DirectCoreEditorSnapshot(nextVersion = 5L, draft = old, pending = old)
        val store = DirectCoreRulesRepository(persistence)
        val badReport = DirectCorePreflightReport(
            ok = false,
            status = DirectCorePreflightStatus.ERROR,
            error = "route: ruleText line 2: unknown policy",
            sourceId = "ruleText",
            topLine = 2,
            ruleText = DirectCoreRuleStats(errors = 1),
        )
        inspector.preflightHandler = { badReport }
        val rejected = store.queuePending(content()) { candidate ->
            DirectCoreRuleEngine.validateCandidate(candidate, repo, inspector)
        }
        assertTrue(rejected is DirectCoreRuleQueueResult.Rejected)
        val state = (rejected as DirectCoreRuleQueueResult.Rejected).state
        assertEquals(old, state.lastSuccessful)
        assertEquals(old, state.pending)
        assertEquals(4L, state.draft?.version)
        assertNull(state.activeVersion)
        val validation = (rejected.validation)
        assertEquals("route: ruleText line 2: unknown policy", validation.message)
        assertEquals(2, validation.report?.topLine)
        assertEquals("ruleText", validation.report?.sourceId)
        assertEquals(1, validation.report?.ruleText?.errors)
    }

    @Test
    fun draftAndPendingWhileRunningDoNotReplaceActiveSnapshot() {
        val persistence = MemoryPersistence()
        val old = snapshotA(version = 1L)
        persistence.activation = DirectCoreActivationSnapshot(lastSuccessful = old, activeVersion = 1L)
        persistence.editor = DirectCoreEditorSnapshot(nextVersion = 2L, draft = old, pending = null)
        val store = DirectCoreRulesRepository(persistence)
        val draft = store.saveDraft(content(ruleText = defaultRules() + "\n# edited while running"))
            as DirectCoreRuleDraftResult.Success
        assertEquals(2L, draft.snapshot.version)
        assertEquals(1L, draft.state.activeVersion)
        assertEquals(old, draft.state.lastSuccessful)
        assertNull(draft.state.pending)

        val inspector = FakeInspector()
        val queued = store.queuePending(content(ruleText = defaultRules() + "\n# pending next start")) { candidate ->
            DirectCoreRuleEngine.validateCandidate(
                candidate,
                FakeRepository(
                    linkedMapOf(
                        "guid-a" to record("guid-a", profile("A")),
                        "guid-b" to record("guid-b", profile("B", "192.0.2.6")),
                    )
                ),
                inspector,
            )
        } as DirectCoreRuleQueueResult.Accepted
        assertEquals(3L, queued.snapshot.version)
        assertEquals(1L, queued.state.activeVersion)
        assertEquals(old, queued.state.lastSuccessful)
        assertEquals(3L, queued.state.pending?.version)
        assertTrue(queued.snapshot.ruleText.endsWith("# pending next start"))
        assertEquals(0, persistence.activationWrites, "saving while running must not rewrite activation")
    }

    @Test
    fun activationSuccessIsRecordedOnlyAfterStartAndStopClearsActive() {
        val persistence = MemoryPersistence()
        val old = snapshotA(version = 1L)
        persistence.activation = DirectCoreActivationSnapshot(lastSuccessful = old, activeVersion = null)
        val pending = snapshotA(version = 2L, text = defaultRules() + "\n# next")
        persistence.editor = DirectCoreEditorSnapshot(nextVersion = 3L, draft = pending, pending = pending)
        val store = DirectCoreRulesRepository(persistence)
        assertTrue(store.recordActivationSuccess(pending))
        val state = store.load()
        assertEquals(pending, state.lastSuccessful)
        assertEquals(2L, state.activeVersion)
        assertNull(state.pending)
        assertTrue(store.recordStopped())
        val stopped = store.load()
        assertEquals(pending, stopped.lastSuccessful)
        assertNull(stopped.activeVersion)
    }

    @Test
    fun activationWriteFailureDoesNotRecordSuccessAndKeepsPending() {
        val persistence = MemoryPersistence()
        val old = snapshotA(version = 1L)
        val pending = snapshotA(version = 2L)
        persistence.activation = DirectCoreActivationSnapshot(lastSuccessful = old, activeVersion = null)
        persistence.editor = DirectCoreEditorSnapshot(nextVersion = 3L, draft = pending, pending = pending)
        persistence.failActivationWrite = true
        val store = DirectCoreRulesRepository(persistence)
        assertFalse(store.recordActivationSuccess(pending))
        val state = store.load()
        assertEquals(old, state.lastSuccessful)
        assertNull(state.activeVersion)
        assertEquals(pending, state.pending)
        persistence.failEditorWrite = true
        val draftFail = store.saveDraft(content())
        assertTrue(draftFail is DirectCoreRuleDraftResult.Failure)
        assertEquals(old, store.load().lastSuccessful)
    }

    @Test
    fun deletedOrReplacedNodeBlocksActivationWithoutGuessing() {
        val persistence = MemoryPersistence()
        val old = snapshotA(version = 1L)
        persistence.activation = DirectCoreActivationSnapshot(lastSuccessful = old, activeVersion = null)
        persistence.editor = DirectCoreEditorSnapshot(nextVersion = 2L, draft = old, pending = old)
        val repo = FakeRepository(
            linkedMapOf(
                "guid-a" to record("guid-a", profile("A")),
                // guid-b replaced by a new GUID with the same remarks; never guess by name
                "guid-new" to record("guid-new", profile("B", "192.0.2.6")),
            )
        )
        val result = DirectCoreConfigPlanner.prepareRuleSession(old, repo)
        assertTrue(result is DirectCoreSnapshotResult.Failure)
        assertTrue((result as DirectCoreSnapshotResult.Failure).message.contains("missing or was replaced"))
        assertEquals(old, DirectCoreRulesRepository(persistence).load().lastSuccessful)
    }

    @Test
    fun renamedNodeKeepsStableGuidBindingAndRuleText() {
        val repo = FakeRepository(
            linkedMapOf(
                "guid-a" to record("guid-a", profile("A-renamed", "192.0.2.5")),
                "guid-b" to record("guid-b", profile("B-renamed", "192.0.2.6")),
            )
        )
        val snapshot = snapshotA()
        val validation = DirectCoreRuleEngine.validateCandidate(snapshot, repo, FakeInspector())
        assertTrue(validation is DirectCoreValidationResult.Valid)
        val valid = validation as DirectCoreValidationResult.Valid
        assertEquals(snapshot.ruleText, valid.configJson.let { JsonParser.parseString(it).asJsonObject.get("ruleText").asString })
        assertEquals("A-renamed", valid.profilesByGuid["guid-a"]?.remarks)
        assertEquals("B-renamed", valid.profilesByGuid["guid-b"]?.remarks)
    }

    @Test
    fun duplicateNodeNamesUseGuidButAmbiguousRemarksFail() {
        val repo = FakeRepository(
            linkedMapOf(
                "guid-a" to record("guid-a", profile("重名节点", "192.0.2.5")),
                "guid-b" to record("guid-b", profile("重名节点", "192.0.2.6")),
            )
        )
        val snapshot = snapshotA(bindings = listOf(
            DirectCorePolicyBinding("AI服务", "guid-a"),
            DirectCorePolicyBinding("默认代理", "guid-b"),
        ))
        val validation = DirectCoreRuleEngine.validateCandidate(snapshot, repo, FakeInspector())
        assertTrue(validation is DirectCoreValidationResult.Valid)
        val (resolved, error) = DirectCoreRuleEngine.resolveNodeByRemarks("重名节点", repo)
        assertNull(resolved)
        assertTrue(error.orEmpty().contains("ambiguous"))
        val missing = DirectCoreRuleEngine.resolveBindingProfiles(
            snapshotA(bindings = listOf(DirectCorePolicyBinding("AI服务", "guid-missing"))),
            repo,
        )
        assertTrue(missing.second.orEmpty().contains("missing or was replaced"))
    }

    @Test
    fun explicitChainResolvesStableMembersAndUsesShadowsocksLanding() {
        val first = profile("首跳")
        val landing = ProfileItem.create(EConfigType.SHADOWSOCKS).apply {
            remarks = "落地"
            server = "landing.example"
            serverPort = "8388"
            method = "aes-256-gcm"
            password = "fixture-password"
            network = "tcp"
            security = "none"
        }
        val chain = ProfileItem.create(EConfigType.PROXYCHAIN).apply {
            remarks = "两跳"
            proxyChainProfileList = listOf("首跳", "落地")
        }
        val repo = FakeRepository(linkedMapOf(
            "first-guid" to record("first-guid", first),
            "landing-guid" to record("landing-guid", landing),
            "chain-guid" to record("chain-guid", chain),
        ))
        val snapshot = snapshotA(bindings = listOf(DirectCorePolicyBinding("默认代理", "chain-guid")))
        val (profiles, error) = DirectCoreRuleEngine.resolveBindingProfiles(snapshot, repo)
        assertNull(error)
        assertEquals(listOf("first-guid", "landing-guid"), profiles["chain-guid"]?.proxyChainProfileList)
        assertEquals(listOf("首跳", "落地"), chain.proxyChainProfileList)
        val mapped = DirectCoreRuleEngine.buildActivationConfig(snapshot, profiles, endpointResolver = null)
        assertTrue(mapped is DirectCoreProfileMapper.Result.Success)
        val root = JsonParser.parseString((mapped as DirectCoreProfileMapper.Result.Success).json).asJsonObject
        val hops = root.getAsJsonArray("outbounds")
        assertEquals(2, hops.size())
        val hop1 = hops[0].asJsonObject
        val hop2 = hops[1].asJsonObject
        assertEquals(hop1.get("name").asString, hop2.get("via").asString)
        assertEquals("shadowsocks", hop2.get("protocol").asString)
        assertEquals("landing.example", hop2.get("server").asString)
        assertEquals("aes-256-gcm", hop2.get("method").asString)
        assertEquals(hop2.get("name").asString, root.getAsJsonObject("groups").get("默认代理").asString)
        // User-facing chains support exactly two hops, without truncating old data.
        chain.proxyChainProfileList = listOf("首跳", "落地", "第三跳")
        assertTrue(DirectCoreRuleEngine.resolveBindingProfiles(snapshot, repo).second.orEmpty().contains("exactly 2"))
        assertEquals(3, chain.proxyChainProfileList?.size)
        chain.proxyChainProfileList = listOf("首跳", "落地")
        // Missing or duplicate remarks must not shorten a path.
        repo.records.remove("landing-guid")
        assertTrue(DirectCoreRuleEngine.resolveBindingProfiles(snapshot, repo).second.orEmpty().contains("missing"))
        repo.records["landing-guid"] = record("landing-guid", landing)
        chain.proxyChainProfileList = listOf("首跳", "首跳")
        assertTrue(DirectCoreRuleEngine.resolveBindingProfiles(snapshot, repo).second.orEmpty().contains("duplicate"))
    }

    @Test
    fun implicitSubscriptionChainAndBrowserDialerAreExplicitFailures() {
        val subscription = SubscriptionItem().apply {
            prevProfile = "front-node"
            nextProfile = "landing-node"
        }
        val chainRepo = FakeRepository(
            linkedMapOf("guid-a" to record("guid-a", profile("A"), subscription))
        )
        val chainResult = DirectCoreRuleEngine.validateCandidate(
            snapshotA(bindings = listOf(DirectCorePolicyBinding("默认代理", "guid-a"))),
            chainRepo,
            FakeInspector(),
        )
        assertTrue(chainResult is DirectCoreValidationResult.Invalid)
        assertTrue((chainResult as DirectCoreValidationResult.Invalid).message.contains("implicit subscription chain"))

        val dialerRepo = FakeRepository(
            linkedMapOf("guid-a" to record("guid-a", profile("A").apply { browserDialerMode = "OKHTTP" }))
        )
        val dialerResult = DirectCoreRuleEngine.validateCandidate(
            snapshotA(bindings = listOf(DirectCorePolicyBinding("默认代理", "guid-a"))),
            dialerRepo,
            FakeInspector(),
        )
        assertTrue(dialerResult is DirectCoreValidationResult.Invalid)
        assertTrue((dialerResult as DirectCoreValidationResult.Invalid).message.contains("browser dialer"))
    }

    @Test
    fun activationResolvesNodeDomainAndFailsClosedWithoutFallback() {
        val profileA = profile("A", "node.example")
        val profileB = profile("B", "192.0.2.6")
        val repo = FakeRepository(
            linkedMapOf(
                "guid-a" to record("guid-a", profileA),
                "guid-b" to record("guid-b", profileB),
            )
        )
        val inspector = FakeInspector()
        val snapshot = snapshotA(bindings = listOf(
            DirectCorePolicyBinding("AI服务", "guid-a"),
            DirectCorePolicyBinding("默认代理", "guid-b"),
        ))
        assertTrue(DirectCoreRuleEngine.validateCandidate(snapshot, repo, inspector) is DirectCoreValidationResult.Valid)
        assertEquals(1, inspector.preflightCalls)
        val session = DirectCoreConfigPlanner.prepareRuleSession(snapshot, repo)
        assertEquals(1, inspector.preflightCalls, "activation preparation must not compile rules before native start")
        assertTrue(session is DirectCoreSnapshotResult.Success)
        val sessionSnapshot = (session as DirectCoreSnapshotResult.Success).snapshot
        assertEquals(DirectCoreGateMode.RULE_TEXT, sessionSnapshot.mode)
        assertEquals("guid-a", sessionSnapshot.guid)
        assertFalse(sessionSnapshot.profile.remarks.contains("B"))

        val calls = mutableListOf<String>()
        val resolver = object : DirectCoreEndpointResolver {
            override fun resolve(host: String, timeoutMillis: Long, isCancelled: () -> Boolean): DirectCoreResolveResult {
                calls.add(host)
                return DirectCoreResolveResult.Success("192.0.2.9")
            }
        }
        val built = DirectCoreConfigPlanner.buildIndependent(sessionSnapshot, resolver)
        assertTrue(built is DirectCoreProfileMapper.Result.Success)
        val root = JsonParser.parseString((built as DirectCoreProfileMapper.Result.Success).json).asJsonObject
        assertEquals("192.0.2.9", root.getAsJsonArray("outbounds")[0].asJsonObject.get("server").asString)
        assertEquals(listOf("node.example"), calls)

        val failingResolver = object : DirectCoreEndpointResolver {
            override fun resolve(host: String, timeoutMillis: Long, isCancelled: () -> Boolean): DirectCoreResolveResult =
                DirectCoreResolveResult.Failure(DirectCoreResolveFailure.TIMEOUT)
        }
        val failed = DirectCoreConfigPlanner.buildIndependent(sessionSnapshot, failingResolver)
        assertTrue(failed is DirectCoreProfileMapper.Result.Failure)
        assertTrue((failed as DirectCoreProfileMapper.Result.Failure).message.contains("timed out"))
    }

    @Test
    fun previewPassesTargetPortNetworkToGoInspectorAndParsesHitLocation() {
        val repo = FakeRepository(
            linkedMapOf(
                "guid-a" to record("guid-a", profile("A")),
                "guid-b" to record("guid-b", profile("B", "192.0.2.6")),
            )
        )
        val inspector = FakeInspector()
        val result = DirectCoreRuleEngine.preview(snapshotA(), repo, inspector, "openai.com", 443, "TCP")
        assertTrue(result is DirectCorePreviewResult.Success)
        assertEquals(listOf<Any>("openai.com", 443, "tcp"), inspector.lastExplainArgs)
        val report = (result as DirectCorePreviewResult.Success).report
        assertEquals("proxy", report.expectedAction)
        assertEquals("AI服务", report.policyAlias)
        assertEquals("outbound-abcdef123456", report.outboundId)
        assertEquals("ruleText", report.sourceId)
        assertEquals(2, report.topLine)
        assertTrue(report.matched)

        val badPort = DirectCoreRuleEngine.preview(snapshotA(), repo, inspector, "openai.com", 0, "tcp")
        assertTrue(badPort is DirectCorePreviewResult.Failure)
        assertEquals(1, inspector.explainCalls)
        val badNetwork = DirectCoreRuleEngine.preview(snapshotA(), repo, inspector, "openai.com", 443, "icmp")
        assertTrue(badNetwork is DirectCorePreviewResult.Failure)
        assertEquals(1, inspector.explainCalls)
    }

    @Test
    fun parsesStructuredPreflightAndExplainJsonWithoutLeakingContent() {
        val preflightJson = """
            {"ok":false,"status":"error","error":"route: ruleSets[bad] line 2: FINAL is not allowed",
             "sourceId":"bad","topLine":1,"setLine":2,"stats":{"valid":0,"duplicate":0,"ignored":1,"errors":1},
             "configReady":false}
        """.trimIndent()
        val preflight = DirectCoreInspectorJson.parsePreflight(preflightJson)
        assertFalse(preflight.ok)
        assertEquals("bad", preflight.sourceId)
        assertEquals(1, preflight.topLine)
        assertEquals(2, preflight.setLine)
        assertEquals(1, preflight.ruleText?.errors)
        assertEquals(1, preflight.ruleText?.ignored)

        val pendingJson = """
            {"ok":true,"status":"pending_resolution","configReady":false,"pendingResolution":true,
             "pendingOutboundIds":["outbound-123456789abc"],"ruleText":{"valid":3,"duplicate":0,"ignored":1,"errors":0},
             "ruleSets":{"geosite:google":{"valid":2,"duplicate":1,"ignored":0,"errors":0}},"finalLine":4,"version":2}
        """.trimIndent()
        val pending = DirectCoreInspectorJson.parsePreflight(pendingJson)
        assertTrue(pending.valid && pending.pending)
        assertFalse(pending.ready)
        assertTrue(pending.pendingResolution)
        assertEquals(listOf("outbound-123456789abc"), pending.pendingOutboundIds)
        assertEquals(2, pending.ruleSets["geosite:google"]?.valid)
        assertEquals(1, pending.ruleSets["geosite:google"]?.duplicate)
        assertEquals(4, pending.finalLine)

        val explainJson = """
            {"ok":true,"status":"ok","version":2,"network":"udp","port":443,
             "expectedAction":"reject","policyAlias":"REJECT","sourceId":"ruleText","topLine":3,
             "matched":true,"pendingResolution":false}
        """.trimIndent()
        val explain = DirectCoreInspectorJson.parseExplain(explainJson)
        assertTrue(explain.ok)
        assertEquals("reject", explain.expectedAction)
        assertEquals("REJECT", explain.policyAlias)
        assertEquals(3, explain.topLine)
        assertTrue(explain.matched)

        val malformed = DirectCoreInspectorJson.parsePreflight("{not-json")
        assertFalse(malformed.ok)
        assertEquals("direct-core: invalid preflight response", malformed.error)
    }

    @Test
    fun localRuleSetsKeepIdsAndExcludeDisabledSetsFromConfig() {
        val profiles = mapOf(
            "guid-a" to profile("A"),
            "guid-b" to profile("B", "192.0.2.6"),
        )
        val sets = listOf(
            DirectCoreRuleSet("geosite:google", "google.com\n", enabled = true),
            DirectCoreRuleSet("broken-disabled", "# only comment\nFINAL,DIRECT\n", enabled = false),
        )
        val result = DirectCoreProfileMapper.buildRuleTextConfig(
            ruleText = "RULE-SET,geosite:google,AI服务\nFINAL,默认代理\n",
            ruleSets = sets,
            bindings = listOf(
                DirectCorePolicyBinding("AI服务", "guid-a"),
                DirectCorePolicyBinding("默认代理", "guid-b"),
            ),
            profilesByGuid = profiles,
            dnsUpstream = "192.0.2.53:53",
            mtu = 1500,
        )
        assertTrue(result is DirectCoreProfileMapper.Result.Success)
        val root = JsonParser.parseString((result as DirectCoreProfileMapper.Result.Success).json).asJsonObject
        assertEquals("google.com\n", root.getAsJsonObject("ruleSets").get("geosite:google").asString)
        assertFalse(root.getAsJsonObject("ruleSets").has("broken-disabled"))

        val duplicate = DirectCoreProfileMapper.buildRuleTextConfig(
            ruleText = "FINAL,默认代理\n",
            ruleSets = listOf(DirectCoreRuleSet("dup", "a"), DirectCoreRuleSet("dup", "b")),
            bindings = listOf(DirectCorePolicyBinding("默认代理", "guid-a")),
            profilesByGuid = profiles,
            dnsUpstream = "192.0.2.53:53",
            mtu = 1500,
        )
        assertTrue(duplicate is DirectCoreProfileMapper.Result.Failure)
        assertTrue((duplicate as DirectCoreProfileMapper.Result.Failure).message.contains("duplicate rule set id"))
    }

    @Test
    fun disabledOrBlankModesNeverSelectLegacyAndRuleModeIsExplicit() {
        assertEquals(
            DirectCoreTestMode.BLANK_RULES,
            DirectCoreTestSelection.resolveTestMode(true, true, "guid-a", hasRuleCandidate = true),
        )
        assertEquals(
            DirectCoreTestMode.RULE_TEXT,
            DirectCoreTestSelection.resolveTestMode(true, false, null, hasRuleCandidate = true),
        )
        assertEquals(
            DirectCoreTestMode.OFF,
            DirectCoreTestSelection.resolveTestMode(true, false, "guid-a", hasRuleCandidate = false),
        )
        assertEquals(
            DirectCoreTestMode.OFF,
            DirectCoreTestSelection.resolveTestMode(false, false, "guid-a", hasRuleCandidate = true),
        )
    }

    @Test
    fun activeSnapshotReloadDoesNotReadDraftOrNewSelection() {
        var startBuilds = 0
        val runtime = object : DirectCoreRuntime {
            var running = false
            override fun startEngine(configJson: String, tunFd: Int): Boolean {
                running = true
                return true
            }

            override fun stop(): Boolean {
                running = false
                return true
            }

            override fun isRunning(): Boolean = running
            override fun lastError(): String = ""
        }
        val controller = DirectCoreIndependentController(DirectCoreBackendController(runtime))
        val profiles = mapOf(
            "guid-a" to profile("A"),
            "guid-b" to profile("B", "192.0.2.6"),
        )
        val snapshot = DirectCoreRuleSnapshot(
            version = 7L,
            ruleText = defaultRules(),
            bindings = listOf(
                DirectCorePolicyBinding("AI服务", "guid-a"),
                DirectCorePolicyBinding("默认代理", "guid-b"),
            ),
            dnsUpstream = "192.0.2.53:53",
            mtu = 1500,
        )
        val session = DirectCoreSessionSnapshot(
            guid = "guid-a",
            profile = profiles.getValue("guid-a"),
            mode = DirectCoreGateMode.RULE_TEXT,
            mtu = 1500,
            dnsUpstream = "192.0.2.53:53",
            version = 7L,
            ruleSnapshot = snapshot,
            boundProfiles = profiles,
        )
        val started = controller.start(session, 11, false) { active ->
            startBuilds++
            assertNotNull(active.ruleSnapshot)
            DirectCoreProfileMapper.Result.Success("{}")
        }
        assertTrue(started is DirectCoreStartResult.Success)
        val reloaded = controller.reload(11, false) { active ->
            assertEquals(7L, active.version)
            assertEquals(snapshot, active.ruleSnapshot)
            DirectCoreProfileMapper.Result.Success("{\"reload\":true}")
        }
        assertTrue(reloaded is DirectCoreStartResult.Success)
        assertEquals(1, startBuilds)
        assertEquals(session, controller.activeSnapshot())
    }

    private class FakeGeoSiteProvider(
        var fail: String? = null,
        var materializedBody: String = "DOMAIN-SUFFIX,google.com\nDOMAIN,www.google.com\n",
    ) : DirectCoreGeoSiteProvider {
        var calls = 0
        var lastReferences: List<String> = emptyList()
        var lastPinned: List<DirectCoreGeoSiteRef> = emptyList()

        override fun resolve(
            references: List<String>,
            pinned: List<DirectCoreGeoSiteRef>,
        ): DirectCoreGeoSiteResolveResult {
            calls++
            lastReferences = references
            lastPinned = pinned
            fail?.let { return DirectCoreGeoSiteResolveResult.Failure(it) }
            val dir = java.nio.file.Files.createTempDirectory("geosite-kotlin-")
            val file = dir.resolve("rules.txt")
            java.nio.file.Files.write(file, materializedBody.toByteArray(Charsets.UTF_8))
            val bodySha = com.v2ray.ang.directcore.GeoSiteCatalog.sha256Hex(materializedBody)
            val refs = references.map { token ->
                DirectCoreGeoSiteRef(
                    token = token,
                    category = token.substringBefore('@').uppercase(),
                    version = "fixture-tag",
                    rawSha256 = "a".repeat(64),
                    bodySha256 = bodySha,
                    rules = 2,
                )
            }
            val files = references.map { token ->
                DirectCoreRuleSetFile("geosite:$token", file.toAbsolutePath().toString(), bodySha)
            }
            return DirectCoreGeoSiteResolveResult.Success(refs, files)
        }
    }

    @Test
    fun initialActivationReusesFrozenGeoSitePathsButReloadRevalidates() {
        val repo = FakeRepository(linkedMapOf("guid-a" to record("guid-a", profile("A"))))
        val provider = FakeGeoSiteProvider()
        val rule = snapshotA(bindings = listOf(DirectCorePolicyBinding("默认代理", "guid-a"))).copy(
            ruleText = "GEOSITE,google,DIRECT\nFINAL,默认代理\n",
        )
        val session = (DirectCoreConfigPlanner.prepareRuleSession(rule, repo, provider)
            as DirectCoreSnapshotResult.Success).snapshot
        assertEquals(1, provider.calls)
        val initial = DirectCoreConfigPlanner.buildIndependent(session, geositeProvider = provider, initialActivation = true)
        assertTrue(initial is DirectCoreProfileMapper.Result.Success)
        assertEquals(1, provider.calls, "initial activation must not reread already verified materialization")
        val file = JsonParser.parseString((initial as DirectCoreProfileMapper.Result.Success).json)
            .asJsonObject.getAsJsonObject("ruleSetFiles").getAsJsonObject("geosite:google")
        assertEquals(session.ruleSnapshot!!.geositeRefs.single().bodySha256, file.get("sha256").asString)
        assertTrue(java.nio.file.Files.isRegularFile(java.nio.file.Path.of(file.get("path").asString)))
        provider.fail = "direct-core: materialized geosite rule set missing or corrupt"
        val reload = DirectCoreConfigPlanner.buildIndependent(session, geositeProvider = provider)
        assertTrue(reload is DirectCoreProfileMapper.Result.Failure)
        assertEquals(2, provider.calls)
    }

    @Test
    fun geositeReferenceExtractorPreservesAttributesAndCategoryNames() {
        val text = """
            [Rule]
            # GEOSITE,commented,DIRECT
            GEOSITE,GEOLOCATION-!CN,DIRECT
            GEOSITE,google@cn@ads,AI服务
            GEOSITE,google@!cn,DIRECT
            FINAL,默认代理
        """.trimIndent()
        assertEquals(
            listOf("geolocation-!cn", "google@cn@ads", "google@!cn"),
            DirectCoreGeoSiteReferenceExtractor.extract(text),
        )
    }

    @Test
    fun geositeRefsPersistInSnapshotAndDriveFileBackedPreflightAndActivation() {
        val repo = FakeRepository(
            linkedMapOf(
                "guid-a" to record("guid-a", profile("A")),
                "guid-b" to record("guid-b", profile("B", "192.0.2.6")),
            )
        )
        val inspector = FakeInspector()
        val provider = FakeGeoSiteProvider()
        val persistence = MemoryPersistence()
        val store = DirectCoreRulesRepository(persistence)
        val content = content(
            ruleText = "GEOSITE,google@cn,AI服务\nFINAL,默认代理\n",
            bindings = listOf(
                DirectCorePolicyBinding("AI服务", "guid-a"),
                DirectCorePolicyBinding("默认代理", "guid-b"),
            ),
        )
        val queued = store.queuePending(content) { candidate ->
            DirectCoreRuleEngine.validateCandidate(candidate, repo, inspector, provider)
        }
        assertTrue(queued is DirectCoreRuleQueueResult.Accepted, (queued as? DirectCoreRuleQueueResult.Rejected)?.validation?.message)
        val accepted = queued as DirectCoreRuleQueueResult.Accepted
        assertEquals(listOf("google@cn"), provider.lastReferences)
        assertEquals(1, accepted.snapshot.geositeRefs.size)
        val config = JsonParser.parseString(inspector.lastConfig!!).asJsonObject
        assertFalse(config.has("ruleSets"))
        val files = config.getAsJsonObject("ruleSetFiles")
        assertNotNull(files)
        val fileSpec = files.getAsJsonObject("geosite:google@cn")
        assertEquals(64, fileSpec.get("sha256").asString.length)
        assertTrue(fileSpec.get("path").asString.endsWith("rules.txt"))
        assertTrue(config.get("ruleText").asString.contains("GEOSITE,google@cn,AI服务"))
        assertTrue(inspector.lastConfig!!.toByteArray(Charsets.UTF_8).size < 1024 * 1024)
        assertFalse(inspector.lastConfig!!.contains("DOMAIN-SUFFIX,google.com"))

        // Persisted snapshot keeps immutable refs and decodes them.
        val encoded = DirectCoreRulesCodec.encodeEditor(persistence.editor!!)
        assertTrue(encoded.contains("geositeRefs") && encoded.contains("fixture-tag"))
        val decoded = DirectCoreRulesCodec.decodeEditor(encoded)!!
        assertEquals(accepted.snapshot.geositeRefs, decoded.pending?.geositeRefs)
        assertEquals(accepted.snapshot.geositeRefs, decoded.draft?.geositeRefs)

        // Activation re-verifies pinned refs via provider, not a new current source.
        val sessionResult = DirectCoreConfigPlanner.prepareRuleSession(
            accepted.snapshot, repo, provider
        )
        assertTrue(sessionResult is DirectCoreSnapshotResult.Success)
        val session = (sessionResult as DirectCoreSnapshotResult.Success).snapshot
        assertEquals(accepted.snapshot.geositeRefs, session.ruleSnapshot?.geositeRefs)
        val pinnedCalls = provider.calls
        val built = DirectCoreConfigPlanner.buildIndependent(
            session, geositeProvider = provider
        )
        assertTrue(built is DirectCoreProfileMapper.Result.Success)
        assertEquals(pinnedCalls + 1, provider.calls)
        assertEquals(accepted.snapshot.geositeRefs, provider.lastPinned)
        val activationRoot = JsonParser.parseString((built as DirectCoreProfileMapper.Result.Success).json).asJsonObject
        assertTrue(activationRoot.getAsJsonObject("ruleSetFiles").has("geosite:google@cn"))

        // Materialization/provider failure blocks activation explicitly, no fallback.
        provider.fail = "direct-core: materialized geosite rule set missing or corrupt"
        val failed = DirectCoreConfigPlanner.buildIndependent(session, geositeProvider = provider)
        assertTrue(failed is DirectCoreProfileMapper.Result.Failure)
        assertTrue((failed as DirectCoreProfileMapper.Result.Failure).message.contains("materialized geosite"))
    }

    @Test
    fun unchangedSaveSkipsNewVersionAndEditedRulesKeepPinnedGeoSite() {
        val repo = FakeRepository(linkedMapOf(
            "guid-a" to record("guid-a", profile("A")),
        ))
        val inspector = FakeInspector()
        val provider = FakeGeoSiteProvider()
        val persistence = MemoryPersistence()
        val store = DirectCoreRulesRepository(persistence)
        val initial = content(
            ruleText = "GEOSITE,google@cn,默认代理\nFINAL,默认代理\n",
            bindings = listOf(DirectCorePolicyBinding("默认代理", "guid-a")),
        )
        fun save(c: DirectCoreRuleContent) = store.queuePending(c) { candidate ->
            DirectCoreRuleEngine.validateCandidate(candidate, repo, inspector, provider)
        } as DirectCoreRuleQueueResult.Accepted
        val first = save(initial)
        val pinned = first.snapshot.geositeRefs
        assertEquals(1, pinned.size)
        val prior = first.snapshot.content()
        assertEquals(pinned, prior.geositeRefs)
        val beforeWrites = persistence.editorWrites
        val beforeCalls = inspector.preflightCalls
        assertNotNull(store.unchangedCandidate(prior))
        assertEquals(beforeWrites, persistence.editorWrites)
        assertEquals(beforeCalls, inspector.preflightCalls)
        val edit = prior.copy(ruleText = "# changed priority\n" + prior.ruleText)
        assertNull(store.unchangedCandidate(edit))
        val second = save(edit)
        assertEquals(pinned, provider.lastPinned)
        assertEquals(pinned, second.snapshot.geositeRefs)
        assertEquals(first.snapshot.version + 1, second.snapshot.version)
        // Manual update intentionally clears the references and must revalidate.
        val refresh = second.snapshot.content().copy(geositeRefs = emptyList())
        assertNull(store.unchangedCandidate(refresh))
        save(refresh)
        assertTrue(provider.lastPinned.isEmpty())
    }

    @Test
    fun geositeServiceRejectsFirstEmptyCacheAndVerifiesPinnedMaterializedFile() {
        val base = java.nio.file.Files.createTempDirectory("geosite-service-").toFile()
        val service = DirectCoreGeoSiteService(base)
        assertNull(service.status().currentVersion)
        assertNull(service.status().error)
        val empty = service.resolve(listOf("google"), emptyList())
        assertTrue(empty is DirectCoreGeoSiteResolveResult.Failure)
        assertTrue((empty as DirectCoreGeoSiteResolveResult.Failure).message.contains("not downloaded"))

        val body = "DOMAIN-SUFFIX,google.com\nDOMAIN,www.google.com\n"
        val matDir = base.resolve("materialized").toPath()
        val matPath = com.v2ray.ang.directcore.GeoSiteCatalog.materializeRuleSet(matDir, body)
        val bodySha = com.v2ray.ang.directcore.GeoSiteCatalog.sha256Hex(body)
        val pinned = DirectCoreGeoSiteRef(
            token = "google",
            category = "GOOGLE",
            version = "fixture-tag",
            rawSha256 = "b".repeat(64),
            bodySha256 = bodySha,
            rules = 2,
        )
        val ok = service.resolve(listOf("google"), listOf(pinned))
        assertTrue(ok is DirectCoreGeoSiteResolveResult.Success)
        val files = (ok as DirectCoreGeoSiteResolveResult.Success).files
        assertEquals("geosite:google", files.single().id)
        assertEquals(matPath, files.single().path)
        assertEquals(bodySha, files.single().sha256)

        java.nio.file.Files.write(java.nio.file.Paths.get(matPath), "tampered\n".toByteArray())
        val corrupt = service.resolve(listOf("google"), listOf(pinned))
        assertTrue(corrupt is DirectCoreGeoSiteResolveResult.Failure)
        assertTrue((corrupt as DirectCoreGeoSiteResolveResult.Failure).message.contains("corrupt"))
        java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(matPath))
        val missing = service.resolve(listOf("google"), listOf(pinned))
        assertTrue(missing is DirectCoreGeoSiteResolveResult.Failure)
    }
    @Test
    fun lanDirectBlockIsDefaultVisibleIdempotentAndKeepsExceptionsFirst() {
        val defaultText = DirectCoreLanRules.defaultRuleText()
        val defaultLines = defaultText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        DirectCoreLanRules.lines.forEach { line ->
            assertTrue(defaultLines.contains(line), "new draft must visibly contain $line")
        }
        assertEquals(1, defaultLines.count { it.startsWith("FINAL,", ignoreCase = true) })
        assertTrue(defaultLines.last().startsWith("FINAL,", ignoreCase = true))
        assertTrue(defaultText.contains("插入") == false)
        assertTrue(defaultText.contains("100.64.0.0/10") == false)
        assertTrue(defaultText.contains("224.0.0.0/4") == false)
        assertTrue(defaultText.contains("0.0.0.0/0") == false)

        val existingException = "[Rule]\nIP-CIDR,192.168.1.10/32,REJECT,no-resolve\nFINAL,默认代理\n"
        val inserted = DirectCoreLanRules.insert(existingException)
        val lines = inserted.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val exceptionIndex = lines.indexOf("IP-CIDR,192.168.1.10/32,REJECT,no-resolve")
        val lanIndex = lines.indexOf("IP-CIDR,192.168.0.0/16,DIRECT,no-resolve")
        assertTrue(exceptionIndex >= 0 && lanIndex > exceptionIndex, "explicit exception must precede LAN block")
        assertEquals(inserted, DirectCoreLanRules.insert(inserted), "LAN insertion must be idempotent")
        assertEquals(1, lines.count { it.startsWith("FINAL,", ignoreCase = true) })
        assertTrue(lines.last().startsWith("FINAL,", ignoreCase = true))
        assertTrue(DirectCoreLanRules.lines.all { line -> lines.count { it == line } == 1 })

        // A pre-existing REJECT for the exact same CIDR must win and must not
        // be duplicated by a second DIRECT line for that CIDR.
        val sameCidrReject = "[Rule]\nIP-CIDR,10.0.0.0/8,REJECT,no-resolve\nFINAL,默认代理\n"
        val merged = DirectCoreLanRules.insert(sameCidrReject)
        assertEquals(1, merged.lineSequence().count { it.contains("10.0.0.0/8") })

        // If a block was manually placed before a later exception, insertion
        // moves the canonical block after explicit rules so the exception wins.
        val wrongOrder = "[Rule]\n" + DirectCoreLanRules.lines.joinToString("\n") +
            "\nIP-CIDR,192.168.1.10/32,REJECT,no-resolve\nFINAL,默认代理\n"
        val fixed = DirectCoreLanRules.insert(wrongOrder)
        val fixedLines = fixed.lineSequence().map { it.trim() }.toList()
        assertTrue(
            fixedLines.indexOf("IP-CIDR,192.168.1.10/32,REJECT,no-resolve") <
                fixedLines.indexOf("IP-CIDR,192.168.0.0/16,DIRECT,no-resolve"),
            "explicit REJECT must stay before the canonical LAN block",
        )

        val duplicateFinal = "[Rule]\nFINAL,first\nDOMAIN,a.example,DIRECT\nFINAL,默认代理\n"
        val normalizedFinal = DirectCoreLanRules.insert(duplicateFinal)
        val finalLines = normalizedFinal.lineSequence().map { it.trim() }.filter { it.startsWith("FINAL,") }.toList()
        assertEquals(listOf("FINAL,默认代理"), finalLines)
        assertTrue(normalizedFinal.trimEnd().endsWith("FINAL,默认代理"))
        assertTrue(normalizedFinal.lines().indexOf("DOMAIN,a.example,DIRECT") > 0)
    }

    @Test
    fun existingSnapshotWithoutLanBlockIsNeverSilentlyRewrittenOnLoad() {
        val persistence = MemoryPersistence()
        val old = snapshotA(
            version = 3L,
            text = "[Rule]\nDOMAIN-SUFFIX,openai.com,AI服务\nFINAL,默认代理\n",
        )
        persistence.editor = DirectCoreEditorSnapshot(nextVersion = 4L, draft = old, pending = old)
        persistence.activation = DirectCoreActivationSnapshot(lastSuccessful = old, activeVersion = 3L)
        val state = DirectCoreRulesRepository(persistence).load()
        assertEquals(old.ruleText, state.draft?.ruleText)
        assertEquals(old.ruleText, state.pending?.ruleText)
        assertEquals(old.ruleText, state.lastSuccessful?.ruleText)
        assertFalse(state.draft!!.ruleText.contains("IP-CIDR"))
        val encoded = DirectCoreRulesCodec.encodeEditor(persistence.editor!!)
        val decoded = DirectCoreRulesCodec.decodeEditor(encoded)!!
        assertEquals(old.ruleText, decoded.draft?.ruleText)
        assertEquals(0, persistence.editorWrites)
        assertEquals(0, persistence.activationWrites)
    }

    @Test
    fun lanRuleBlockBuildsPreflightConfigWithFinalLast() {
        val profiles = mapOf(
            "guid-a" to profile("A", "192.0.2.5"),
            "guid-b" to profile("B", "192.0.2.6"),
        )
        val ruleText = DirectCoreLanRules.insert("DOMAIN-SUFFIX,openai.com,AI服务\nFINAL,默认代理\n")
        val result = DirectCoreProfileMapper.buildRuleTextConfig(
            ruleText = ruleText,
            ruleSets = emptyList(),
            bindings = listOf(
                DirectCorePolicyBinding("AI服务", "guid-a"),
                DirectCorePolicyBinding("默认代理", "guid-b"),
            ),
            profilesByGuid = profiles,
            dnsUpstream = "192.0.2.53:53",
            mtu = 1500,
        )
        assertTrue(result is DirectCoreProfileMapper.Result.Success)
        val root = JsonParser.parseString((result as DirectCoreProfileMapper.Result.Success).json).asJsonObject
        val text = root.get("ruleText").asString
        DirectCoreLanRules.lines.forEach { assertTrue(text.contains(it)) }
        assertTrue(text.trimEnd().endsWith("FINAL,默认代理"))
    }

}
