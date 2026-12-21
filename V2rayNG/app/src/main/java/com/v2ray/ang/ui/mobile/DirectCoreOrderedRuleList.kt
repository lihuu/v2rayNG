package com.v2ray.ang.ui.mobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontFamily
import com.v2ray.ang.R
import com.v2ray.ang.core.DirectCorePolicyBinding
import com.v2ray.ang.core.DirectCorePresetRules
import com.v2ray.ang.core.DirectCoreRuleSet
import com.v2ray.ang.ui.mobile.compose.EmeraldSpacing
import com.v2ray.ang.ui.mobile.compose.EmeraldRadii
import com.v2ray.ang.ui.mobile.compose.emeraldFieldColors
import com.v2ray.ang.ui.mobile.compose.LocalEmeraldPalette
import com.v2ray.ang.ui.mobile.compose.SelectListDialog
import com.v2ray.ang.ui.mobile.compose.reorderableDragHandle
import com.v2ray.ang.ui.mobile.compose.NavigationBarsBottomPadding
import com.v2ray.ang.ui.mobile.compose.verticalScrollbar
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

private data class CardOutlet(val label: String, val alias: String, val guid: String? = null)

/** The user edits semantic cards, not the native serialized text. Each card
 * owns ordered conditions and one outbound. The parent stores the same validated
 * snapshot used by the Go engine. */
@Composable
internal fun DirectCoreOrderedRuleList(
    initialText: String,
    ruleSets: List<DirectCoreRuleSet>,
    bindings: List<DirectCorePolicyBinding>,
    nodes: List<DirectCoreNodeChoice>,
    onTextChange: (String) -> Unit,
    onBindingsChange: (List<DirectCorePolicyBinding>) -> Unit,
    busy: Boolean,
    addRequest: Long,
    statusMessage: String,
    modifier: Modifier = Modifier,
) {
    val em = LocalEmeraldPalette.current
    val directLabel = stringResource(R.string.outbound_kind_direct)
    val rejectLabel = stringResource(R.string.outbound_kind_block)
    val defaultLabel = stringResource(R.string.routing_settings_policy_default_label)
    val defaultAlias = DirectCorePresetRules.DEFAULT_ALIAS
    var model by remember { mutableStateOf(DirectCoreOrderedRules.parse(initialText)) }
    var editingId by remember { mutableStateOf<Long?>(null) }
    var adding by remember { mutableStateOf(false) }
    var overrideBeforeId by remember { mutableStateOf<Long?>(null) }
    var editingTitle by remember { mutableStateOf("") }
    var editingText by remember { mutableStateOf("") }
    var editingOutlet by remember { mutableStateOf<CardOutlet?>(null) }
    var choosingDraftOutlet by remember { mutableStateOf(false) }
    var deletingId by remember { mutableStateOf<Long?>(null) }
    var choosingPolicyId by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(initialText) {
        if (model.text() != initialText) model = DirectCoreOrderedRules.parse(initialText)
    }

    var consumedAddRequest by remember { mutableStateOf(addRequest) }
    LaunchedEffect(addRequest) {
        if (addRequest != consumedAddRequest) {
            consumedAddRequest = addRequest
            if (!busy && model.canReorder) {
                editingTitle = ""
                editingText = ""
                editingOutlet = null
                overrideBeforeId = null
                adding = true
            }
        }
    }

    fun update(next: DirectCoreOrderedRules) {
        if (next != model) {
            model = next
            onTextChange(next.text())
        }
    }

    fun localSet(card: DirectCoreOrderedRules.Card): DirectCoreRuleSet? =
        card.setId?.let { id -> ruleSets.firstOrNull { it.id.equals(id, true) } }

    fun labelFor(policy: String?): String {
        if (policy.equals("DIRECT", true)) return directLabel
        if (policy.equals("REJECT", true)) return rejectLabel
        val binding = bindings.firstOrNull { it.alias.equals(policy, true) }
        val node = nodes.firstOrNull { it.guid == binding?.guid }?.label?.substringBefore(" · ")
        return if (policy == defaultAlias) (node?.let { "$defaultLabel · $it" } ?: defaultLabel)
        else node ?: policy.orEmpty()
    }

    fun edit(card: DirectCoreOrderedRules.Card) {
        if (card.isFinal) {
            choosingPolicyId = card.id
            return
        }
        editingId = card.id
        overrideBeforeId = null
        editingOutlet = null
        editingTitle = card.title
        editingText = localSet(card)?.body ?: card.rows.mapNotNull { it.condition }.joinToString("\n")
    }

    val listState = rememberLazyListState()
    val reorderableState = rememberReorderableLazyListState(listState) { from, to ->
        val fromId = from.key as? Long
        val toId = to.key as? Long
        if (!busy && fromId != null && toId != null) update(model.moveCard(fromId, toId))
    }
    val navBottom = NavigationBarsBottomPadding().calculateBottomPadding()
    LazyColumn(
        modifier = modifier.fillMaxSize().verticalScrollbar(listState),
        state = listState,
        contentPadding = PaddingValues(start = EmeraldSpacing.lg, end = EmeraldSpacing.lg,
            top = EmeraldSpacing.md, bottom = navBottom + EmeraldSpacing.xl),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "rule-list-header") {
            Column(modifier = Modifier.padding(start = EmeraldSpacing.xs, top = EmeraldSpacing.sm, bottom = EmeraldSpacing.md)) {
                Text(stringResource(R.string.routing_settings_rule_title), style = MaterialTheme.typography.titleSmall, color = em.textSecondary)
                Spacer(Modifier.height(2.dp))
                Text(stringResource(R.string.routing_settings_rule_section_hint), fontSize = 12.sp, color = em.textSecondary)
                if (statusMessage.isNotBlank()) {
                    Spacer(Modifier.height(EmeraldSpacing.xs))
                    Text(statusMessage, style = MaterialTheme.typography.bodySmall, color = em.textPrimary)
                }
            }
        }
        items(model.cards(), key = { it.id }) { card ->
            ReorderableItem(reorderableState, key = card.id, enabled = !busy && model.canReorder && !card.isFinal) { dragging ->
                    val title = if (card.isFinal) defaultLabel else card.title.ifBlank {
                        card.rows.firstOrNull()?.condition.orEmpty()
                    }
                    val count = localSet(card)?.body?.lineSequence()?.count { it.isNotBlank() && !it.trim().startsWith("#") } ?: card.rows.size
                    val summary = if (card.isFinal) "" else stringResource(R.string.rule_subscription_count, count)
                    val label = if (!card.isFinal && card.policy == defaultAlias) defaultLabel else labelFor(card.policy)
                    RoutingRuleCardSurface(
                        title = title, summary = summary, outboundText = label,
                        outboundKind = card.policy.orEmpty(), locked = card.sourceBacked, enabled = !busy,
                        onClick = { edit(card) },
                        modifier = with(this@ReorderableItem) { reorderableDragHandle(!busy && model.canReorder && !card.isFinal) },
                        shadowElevation = if (dragging) 4.dp else 0.dp, compact = true,
                        lockedDescription = stringResource(R.string.direct_core_rule_source_locked),
                    ) {
                        if (!card.isFinal) {
                            var openMenu by remember(card.id) { mutableStateOf(false) }
                            Box {
                                IconButton(onClick = { openMenu = true }, enabled = !busy, modifier = Modifier.size(36.dp)) {
                                    Icon(painterResource(R.drawable.ic_more_vert_24dp), stringResource(R.string.acc_more),
                                        tint = em.textSecondary, modifier = Modifier.size(18.dp))
                                }
                                DropdownMenu(expanded = openMenu, onDismissRequest = { openMenu = false },
                                    containerColor = MaterialTheme.colorScheme.surface) {
                                    DropdownMenuItem(text = { Text(stringResource(R.string.routing_settings_rule_title)) },
                                        onClick = { openMenu = false; edit(card) })
                                    DropdownMenuItem(text = { Text(stringResource(R.string.outbound_picker_title)) },
                                        onClick = { openMenu = false; choosingPolicyId = card.id })
                                    DropdownMenuItem(text = { Text(stringResource(R.string.acc_delete)) },
                                        onClick = { openMenu = false; deletingId = card.id })
                                }
                            }
                        } else {
                            IconButton(onClick = { choosingPolicyId = card.id }, enabled = !busy, modifier = Modifier.size(36.dp)) {
                                Icon(painterResource(R.drawable.ic_edit_24dp), stringResource(R.string.outbound_picker_title),
                                    tint = em.textSecondary, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
            }
        }
    }

    if (adding || editingId != null) {
        val original = model.cards().firstOrNull { it.id == editingId }
        val locked = original?.sourceBacked == true
        val policy = editingOutlet?.alias ?: original?.policy ?: defaultAlias
        val conditions = editingText.lineSequence().map(String::trim).filter { it.isNotBlank() && !it.startsWith("#") }.toList()
        val valid = locked || (editingTitle.isNotBlank() && conditions.isNotEmpty() &&
            conditions.all { DirectCoreOrderedRules.conditionToRule(it, policy) != null })
        AlertDialog(
            onDismissRequest = { adding = false; editingId = null; overrideBeforeId = null },
            containerColor = em.surface, shape = RoundedCornerShape(EmeraldRadii.card),
            title = { Text(stringResource(if (adding) R.string.routing_settings_add_rule else R.string.routing_settings_rule_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(EmeraldSpacing.sm),
                ) {
                    OutlinedTextField(editingTitle, { editingTitle = it }, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.rule_subscription_name)) }, singleLine = true, readOnly = locked,
                        shape = RoundedCornerShape(EmeraldRadii.input), colors = emeraldFieldColors())
                    OutlinedTextField(editingText, { editingText = it }, Modifier.fillMaxWidth().heightIn(max = 350.dp),
                        label = { Text(stringResource(R.string.direct_core_rule_conditions)) }, minLines = 4, maxLines = 10, readOnly = locked,
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        shape = RoundedCornerShape(EmeraldRadii.input), colors = emeraldFieldColors())
                    OutlinedButton(onClick = { choosingDraftOutlet = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.routing_rule_outbound_line,
                            stringResource(R.string.routing_settings_rule_outbound), editingOutlet?.label ?: labelFor(policy)),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(stringResource(if (locked) R.string.direct_core_rule_source_locked else R.string.direct_core_rule_condition_help),
                        style = MaterialTheme.typography.bodySmall, color = em.textSecondary)
                    if (locked) {
                        OutlinedButton(onClick = {
                            overrideBeforeId = original.id
                            editingId = null
                            editingTitle = ""
                            editingText = ""
                            editingOutlet = null
                            adding = true
                        }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.direct_core_add_override_before)) }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = valid, onClick = {
                    if (editingOutlet?.guid != null) {
                        val choice = requireNotNull(editingOutlet)
                        onBindingsChange(bindings.filterNot { it.alias == choice.alias } +
                            DirectCorePolicyBinding(choice.alias, requireNotNull(choice.guid)))
                    }
                    if (adding) {
                        update(model.addCard(editingTitle, conditions, policy, overrideBeforeId))
                    } else if (original != null && locked) {
                        update(model.assignCardPolicy(original.id, policy))
                    } else if (original != null) {
                        update(model.replaceCard(original.id, editingTitle, conditions, policy))
                    }
                    overrideBeforeId = null
                    adding = false
                    editingId = null
                }) { Text(stringResource(R.string.routing_settings_save)) }
            },
            dismissButton = { TextButton(onClick = { adding = false; editingId = null; overrideBeforeId = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }

    if (choosingDraftOutlet) {
        val options = listOf(
            CardOutlet(directLabel, "DIRECT"), CardOutlet(rejectLabel, "REJECT"), CardOutlet(labelFor(defaultAlias), defaultAlias)
        ) + nodes.map { node ->
            val existing = bindings.firstOrNull { it.guid == node.guid && it.alias != defaultAlias }
            CardOutlet(node.label.substringBefore(" · "), existing?.alias ?: "node-${node.guid}", node.guid)
        }
        SelectListDialog(title = stringResource(R.string.outbound_picker_title), options = options,
            selectedOption = editingOutlet, optionText = { it.label },
            onSelected = { editingOutlet = it; choosingDraftOutlet = false },
            onDismiss = { choosingDraftOutlet = false }, showRadio = true)
    }

    choosingPolicyId?.let { id ->
        val card = model.cards().firstOrNull { it.id == id }
        if (card != null) {
            val options = (if (card.isFinal) emptyList() else listOf(
                CardOutlet(directLabel, "DIRECT"), CardOutlet(rejectLabel, "REJECT"), CardOutlet(labelFor(defaultAlias), defaultAlias)
            )) + nodes.map { node ->
                val existing = bindings.firstOrNull { it.guid == node.guid && it.alias != defaultAlias }
                CardOutlet(node.label.substringBefore(" · "), if (card.isFinal) defaultAlias else existing?.alias ?: "node-${node.guid}", node.guid)
            }
            val currentGuid = bindings.firstOrNull { it.alias == card.policy }?.guid
            SelectListDialog(
                title = stringResource(R.string.outbound_picker_title), options = options,
                selectedOption = options.firstOrNull { if (card.isFinal) it.guid == currentGuid else
                    it.alias == card.policy && (it.guid == null || it.guid == currentGuid) },
                optionText = { it.label },
                onSelected = { choice ->
                    val updated = model.assignCardPolicy(id, choice.alias)
                    if (updated.cards().firstOrNull { it.id == id }?.policy == choice.alias) {
                        if (choice.guid != null) onBindingsChange(bindings.filterNot { it.alias == choice.alias } +
                            DirectCorePolicyBinding(choice.alias, choice.guid))
                        update(updated)
                    }
                    choosingPolicyId = null
                },
                onDismiss = { choosingPolicyId = null }, showRadio = true,
            )
        }
    }

    deletingId?.let { id ->
        AlertDialog(
            onDismissRequest = { deletingId = null },
            containerColor = em.surface, shape = RoundedCornerShape(EmeraldRadii.card),
            text = { Text(stringResource(R.string.confirm_delete_routing_rule)) },
            confirmButton = { TextButton(onClick = { update(model.deleteCard(id)); deletingId = null }) { Text(stringResource(R.string.acc_delete)) } },
            dismissButton = { TextButton(onClick = { deletingId = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}
