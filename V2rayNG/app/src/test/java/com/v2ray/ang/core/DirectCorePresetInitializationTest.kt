package com.v2ray.ang.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectCorePresetInitializationTest {
    private class Store : DirectCoreRulesPersistence {
        var editor: DirectCoreEditorSnapshot? = null
        var activation: DirectCoreActivationSnapshot? = null
        var writeCount = 0
        override fun readEditor() = editor
        override fun writeEditor(editor: DirectCoreEditorSnapshot): Boolean {
            this.editor = editor
            writeCount++
            return true
        }
        override fun readActivation() = activation
        override fun writeActivation(activation: DirectCoreActivationSnapshot): Boolean {
            this.activation = activation
            return true
        }
    }

    private val defaults = DirectCoreRuleContent("GEOSITE,cn,DIRECT\nFINAL,默认代理\n", bindings = listOf(DirectCorePolicyBinding("默认代理", "")), dnsUpstream = "1.1.1.1:53", mtu = 1500)
    @Test
    fun `first initialization persists rules without a selected node and never overwrites edits`() {
        val store = Store()
        val repo = DirectCoreRulesRepository(store)
        var loads = 0
        val result = DirectCorePresetRules.initializeIfAbsent(repo, { loads++; defaults }, { error("no bound node") })
        assertEquals(defaults.ruleText, result.draft?.ruleText)
        assertEquals(defaults.bindings, result.draft?.bindings)
        assertNull(result.activationCandidate())
        assertEquals(1, loads)
        assertEquals(1, store.writeCount)
        val edited = defaults.copy(ruleText = "DOMAIN,example.test,REJECT\nFINAL,默认代理\n")
        assertTrue(repo.saveDraft(edited) is DirectCoreRuleDraftResult.Success)
        val again = DirectCorePresetRules.initializeIfAbsent(repo, { error("already configured") }, { error("already configured") })
        assertEquals(edited.ruleText, again.draft?.ruleText)
        assertEquals(2, store.writeCount)
    }

    @Test
    fun `existing pending and activation snapshots are not overwritten`() {
        val store = Store()
        val old = DirectCoreRuleSnapshot(9, "FINAL,ISP", dnsUpstream = "1.1.1.1:53", mtu = 1500)
        store.activation = DirectCoreActivationSnapshot(lastSuccessful = old)
        val repo = DirectCoreRulesRepository(store)
        assertEquals(old, DirectCorePresetRules.initializeIfAbsent(repo, { error("already configured") }, { error("already configured") }).lastSuccessful)
        assertEquals(0, store.writeCount)
    }
}
