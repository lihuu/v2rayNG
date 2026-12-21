package com.v2ray.ang.ui.mobile

import android.content.Intent
import android.os.Bundle
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.R
import com.v2ray.ang.core.DirectCoreTestSelection
import com.v2ray.ang.dto.entities.ProfileEntry
import com.v2ray.ang.dto.entities.RulesetItem
import com.v2ray.ang.enums.RoutingType
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.helper.QRCodeScanContract
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppDropdownMenuItems
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.DomainPreviewDialog
import com.v2ray.ang.ui.mobile.compose.EmeraldRadii
import com.v2ray.ang.ui.mobile.compose.EmeraldSpacing
import com.v2ray.ang.ui.mobile.compose.LocalEmeraldPalette
import com.v2ray.ang.ui.mobile.compose.NavigationBarsBottomPadding
import com.v2ray.ang.ui.mobile.compose.ReorderableListItem
import com.v2ray.ang.ui.mobile.compose.SelectListDialog
import com.v2ray.ang.ui.mobile.compose.emeraldSwitchColors
import com.v2ray.ang.ui.mobile.compose.verticalScrollbar
import com.v2ray.ang.vm.RoutingSettingsViewModel
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

private enum class RoutingMenuAction(@StringRes val labelRes: Int) {
    ImportPredefined(R.string.routing_settings_import_predefined_rulesets),
    ImportClipboard(R.string.routing_settings_import_rulesets_from_clipboard),
    ImportQRCode(R.string.routing_settings_import_rulesets_from_qrcode),
    ExportClipboard(R.string.routing_settings_export_rulesets_to_clipboard)
}

private enum class RoutingPreset(val type: RoutingType, @StringRes val labelRes: Int) {
    ChinaWhitelist(RoutingType.WHITE, R.string.routing_preset_china_whitelist),
    ChinaBlacklist(RoutingType.BLACK, R.string.routing_preset_china_blacklist),
    Global(RoutingType.GLOBAL, R.string.routing_preset_global),
    IranWhitelist(RoutingType.WHITE_IRAN, R.string.routing_preset_iran_whitelist),
    RussiaWhitelist(RoutingType.WHITE_RUSSIA, R.string.routing_preset_russia_whitelist)
}

class RoutingSettingActivity : BaseComponentActivity() {
    private val viewModel: RoutingSettingsViewModel by viewModels()
    private val qrScanner = registerForActivityResult(QRCodeScanContract()) { text ->
        if (text != null) viewModel.importRulesets(text)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    @Composable
    override fun ScreenContent() {
        if (DirectCoreTestSelection.isAvailable()) {
            DirectCoreRuleEditorScreen(onBackClick = { finish() })
            return
        }
        RoutingSettingScreen(
            viewModel = viewModel,
            onBackClick = { finish() },
            onAddRule = { startActivity(Intent(this, RoutingEditActivity::class.java)) },
            onEditRule = { position ->
                startActivity(Intent(this, RoutingEditActivity::class.java).putExtra("position", position))
            },
            onRuleSubscriptions = {
                startActivity(Intent(this, RuleSubscriptionActivity::class.java))
            },
            onCreateChain = { openChainEditor(null) },
            onEditChain = { entry -> openChainEditor(entry) },
            onDomainStrategySelected = { value -> viewModel.setDomainStrategy(value) },
            onImportPredefined = { type -> viewModel.importPredefined(type) },
            onImportClipboard = { viewModel.importFromClipboard() },
            onImportQRcode = { qrScanner.launch(Unit) },
            onExportClipboard = { viewModel.exportToClipboard() }
        )
    }

    private fun openChainEditor(entry: ProfileEntry?) {
        val intent = Intent(this, com.v2ray.ang.ui.mobile.server.ServerProxyChainActivity::class.java).apply {
            putExtra("createConfigType", com.v2ray.ang.enums.EConfigType.PROXYCHAIN.value)
            if (entry != null) {
                putExtra("guid", entry.guid)
                putExtra("isRunning", entry.guid == MmkvManager.getSelectServer())
                putExtra("subscriptionId", entry.profile.subscriptionId)
            } else {
                // Chains are created independently so node-subscription refreshes cannot remove them.
                putExtra("subscriptionId", "")
            }
        }
        startActivity(intent)
    }

    override fun onResume() {
        super.onResume()
        if (DirectCoreTestSelection.isAvailable()) return
        viewModel.reload()
        viewModel.reloadPolicyOverview()
    }
}

@Composable
fun RoutingSettingScreen(
    viewModel: RoutingSettingsViewModel,
    onBackClick: () -> Unit,
    onAddRule: () -> Unit,
    onEditRule: (Int) -> Unit,
    onRuleSubscriptions: () -> Unit,
    onCreateChain: () -> Unit,
    onEditChain: (ProfileEntry) -> Unit,
    onDomainStrategySelected: (String) -> Unit,
    onImportPredefined: (RoutingType) -> Unit,
    onImportClipboard: () -> Unit,
    onImportQRcode: () -> Unit,
    onExportClipboard: () -> Unit
) {
    val rulesets by viewModel.rulesetsFlow.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val domainStrategy by viewModel.domainStrategy.collectAsStateWithLifecycle()
    val overview by viewModel.policyOverview.collectAsStateWithLifecycle()
    var showMenu by remember { mutableStateOf(false) }
    var showPresetDialog by remember { mutableStateOf(false) }
    var showDomainPreview by remember { mutableStateOf(false) }
    var showStrategyDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val em = LocalEmeraldPalette.current

    if (showDomainPreview) {
        val defaultLabel = overview?.snapshot?.selected?.remarks?.ifBlank { "proxy" } ?: "proxy"
        DomainPreviewDialog(
            rulesets = rulesets,
            defaultOutboundLabel = defaultLabel,
            onDismiss = { showDomainPreview = false },
        )
    }

    val domainStrategies = stringArrayResource(R.array.routing_domain_strategy).toList()
    val lazyListState = rememberLazyListState()
    val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
        // Lazy list indices include the preceding non-rule content, so resolve the stable rule keys.
        val fromIndex = rulesets.indexOfFirst { it.id == from.key }
        val toIndex = rulesets.indexOfFirst { it.id == to.key }
        viewModel.move(fromIndex, toIndex)
    }

    Scaffold(
        containerColor = em.canvas,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.routing_settings_policy_title),
                onBackClick = onBackClick,
                isLoading = isLoading,
                actions = {
                    IconButton(onClick = onAddRule, enabled = !isLoading) {
                        Icon(
                            painterResource(R.drawable.ic_add_24dp),
                            contentDescription = stringResource(R.string.acc_add_rule)
                        )
                    }
                    Box {
                        IconButton(onClick = { showMenu = true }, enabled = !isLoading) {
                            Icon(
                                painterResource(R.drawable.ic_more_vert_24dp),
                                contentDescription = stringResource(R.string.acc_more)
                            )
                        }
                        DropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false },
                            containerColor = MaterialTheme.colorScheme.surface
                        ) {
                            AppDropdownMenuItems(RoutingMenuAction.entries, { it.labelRes }) { action ->
                                showMenu = false
                                when (action) {
                                    RoutingMenuAction.ImportPredefined -> showPresetDialog = true
                                    RoutingMenuAction.ImportClipboard -> onImportClipboard()
                                    RoutingMenuAction.ImportQRCode -> onImportQRcode()
                                    RoutingMenuAction.ExportClipboard -> onExportClipboard()
                                }
                            }
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        val navBottom = NavigationBarsBottomPadding().calculateBottomPadding()
        LazyColumn(
            state = lazyListState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScrollbar(lazyListState),
            contentPadding = PaddingValues(start = EmeraldSpacing.lg, end = EmeraldSpacing.lg, top = EmeraldSpacing.md, bottom = navBottom + EmeraldSpacing.xl)
        ) {
            overview?.let { current ->
                item(key = "policy_overview") {
                    PolicyOverviewCard(overview = current)
                    Spacer(modifier = Modifier.height(EmeraldSpacing.md))
                }
            }
            item(key = "quick_entries_card") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(EmeraldRadii.card),
                    color = em.surface,
                    border = BorderStroke(1.dp, em.border),
                ) {
                    Column {
                        RoutingActionRow(
                            iconRes = R.drawable.ic_search_24dp,
                            title = "域名分流预览",
                            subtitle = "预测首次命中规则与出口",
                            onClick = { showDomainPreview = true },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 60.dp), color = em.divider)
                        RoutingActionRow(
                            iconRes = R.drawable.ic_source_code_24dp,
                            title = "查看 / 编辑最终 Xray 配置",
                            subtitle = "核对 routing.rules 顺序、复制分享或另存为 JSON 节点",
                            onClick = {
                                context.startActivity(Intent(context, GeneratedXrayConfigActivity::class.java))
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 60.dp), color = em.divider)
                        RoutingActionRow(
                            iconRes = R.drawable.ic_rule_sub_24dp,
                            title = stringResource(R.string.rule_subscription_title),
                            subtitle = when {
                                overview == null -> "独立订阅域名规则并绑定本机出口"
                                overview!!.subscriptionCount > 0 -> stringResource(
                                    R.string.routing_settings_rule_subscriptions_count,
                                    overview!!.subscriptionCount
                                )
                                else -> "独立订阅域名规则并绑定本机出口"
                            },
                            onClick = onRuleSubscriptions,
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 60.dp), color = em.divider)
                        RoutingActionRow(
                            iconRes = R.drawable.ic_add_24dp,
                            title = stringResource(R.string.routing_settings_add_manual_rule),
                            subtitle = stringResource(R.string.routing_settings_add_manual_summary),
                            onClick = onAddRule,
                        )
                    }
                }
            }
            item(key = "chain_header") {
                Text(
                    text = stringResource(R.string.routing_settings_chain_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = em.textSecondary,
                    modifier = Modifier.padding(start = EmeraldSpacing.xs, top = EmeraldSpacing.lg, bottom = EmeraldSpacing.sm),
                )
            }
            item(key = "chain_card") {
                val chains = overview?.chains.orEmpty()
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(EmeraldRadii.card),
                    color = em.surface,
                    border = BorderStroke(1.dp, em.border),
                ) {
                    Column {
                        RoutingActionRow(
                            iconRes = R.drawable.ic_routing_24dp,
                            title = stringResource(R.string.routing_settings_create_chain),
                            subtitle = stringResource(R.string.routing_settings_chain_help),
                            onClick = onCreateChain,
                        )
                        chains.forEach { entry ->
                            HorizontalDivider(modifier = Modifier.padding(start = 60.dp), color = em.divider)
                            val display = OutboundCatalog.describe(
                                context = context,
                                tag = entry.profile.remarks,
                                snapshot = overview?.snapshot ?: OutboundSnapshot(),
                            )
                            RoutingActionRow(
                                iconRes = R.drawable.ic_routing_24dp,
                                title = stringResource(
                                    R.string.routing_settings_chain_item_title,
                                    entry.profile.remarks
                                ),
                                subtitle = display.path,
                                onClick = { onEditChain(entry) },
                            )
                        }
                        if (overview != null && chains.isEmpty()) {
                            HorizontalDivider(modifier = Modifier.padding(start = 16.dp), color = em.divider)
                            Text(
                                text = stringResource(R.string.routing_settings_chain_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = em.textSecondary,
                                modifier = Modifier.padding(horizontal = EmeraldSpacing.lg, vertical = EmeraldSpacing.md),
                            )
                        }
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp), color = em.divider)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showStrategyDialog = true }
                                .padding(horizontal = 14.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.routing_settings_domain_strategy),
                                style = MaterialTheme.typography.bodyLarge,
                                color = em.textPrimary,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = domainStrategy,
                                fontSize = 13.sp,
                                color = em.textSecondary,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                            Text("›", fontSize = 16.sp, color = em.textMuted)
                        }
                    }
                }
            }
            item(key = "rule_section_header") {
                Column(
                    modifier = Modifier.padding(start = EmeraldSpacing.xs, top = EmeraldSpacing.lg, bottom = EmeraldSpacing.sm),
                ) {
                    Text(
                        text = stringResource(R.string.routing_settings_rule_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = em.textSecondary,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.routing_settings_rule_section_hint),
                        fontSize = 12.sp,
                        color = em.textSecondary,
                    )
                }
            }

            itemsIndexed(
                items = rulesets,
                key = { _, ruleset -> ruleset.id }
            ) { index, ruleset ->
                ReorderableItem(reorderableState, key = ruleset.id, enabled = !isLoading) { isDragging ->
                    ReorderableListItem(
                        scope = this,
                        isDragging = isDragging,
                        dragEnabled = !isLoading
                    ) {
                        RoutingRulesetItem(
                            ruleset = ruleset,
                            snapshot = overview?.snapshot,
                            enabled = !isLoading,
                            onEdit = { onEditRule(index) },
                            onEnabledChange = { checked ->
                                val updated = ruleset.copy(enabled = checked)
                                viewModel.update(index, updated)
                            }
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }
            }
        }
    }

    if (showStrategyDialog) {
        SelectListDialog(
            title = stringResource(R.string.routing_settings_domain_strategy),
            options = domainStrategies,
            optionText = { it },
            onSelected = { value ->
                showStrategyDialog = false
                onDomainStrategySelected(value)
            },
            onDismiss = { showStrategyDialog = false }
        )
    }

    if (showPresetDialog) {
        SelectListDialog(
            title = stringResource(R.string.routing_settings_import_predefined_rulesets),
            options = RoutingPreset.entries,
            optionText = { stringResource(it.labelRes) },
            onSelected = { preset ->
                showPresetDialog = false
                onImportPredefined(preset.type)
            },
            onDismiss = { showPresetDialog = false }
        )
    }
}

@Composable
private fun RoutingActionRow(
    iconRes: Int,
    title: String,
    subtitle: String?,
    onClick: () -> Unit,
) {
    val em = LocalEmeraldPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(EmeraldRadii.tile))
                .background(em.inset),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = em.textSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(modifier = Modifier.width(EmeraldSpacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = em.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    fontSize = 12.sp,
                    color = em.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(modifier = Modifier.width(EmeraldSpacing.sm))
        Text("›", fontSize = 16.sp, color = em.textMuted)
    }
}

@Composable
private fun PolicyOverviewCard(overview: PolicyOverview) {
    val context = LocalContext.current
    val em = LocalEmeraldPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(EmeraldRadii.card),
        color = em.primarySoft,
    ) {
        Column(modifier = Modifier.padding(EmeraldSpacing.lg)) {
            Text(
                text = stringResource(R.string.routing_settings_policy_default_label),
                fontSize = 12.sp,
                color = em.textSecondary,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = PolicySummary.defaultText(context, overview.snapshot.selected),
                style = MaterialTheme.typography.titleMedium,
                color = em.textPrimary,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = PolicySummary.routingRulesText(context, overview),
                fontSize = 12.sp,
                color = em.primaryText,
            )
        }
    }
}

@Composable
private fun RoutingRulesetItem(
    ruleset: RulesetItem,
    snapshot: OutboundSnapshot?,
    enabled: Boolean,
    onEdit: () -> Unit,
    onEnabledChange: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val em = LocalEmeraldPalette.current
    val outboundText = if (snapshot != null) {
        val display = OutboundCatalog.describe(context, ruleset.outboundTag, snapshot)
        stringResource(R.string.routing_rule_outbound_line, display.title, display.path)
    } else {
        ruleset.outboundTag
    }
    RoutingRuleCardSurface(
        title = ruleset.remarks.orEmpty(),
        summary = (ruleset.domain ?: ruleset.ip ?: ruleset.process ?: ruleset.port)?.toString().orEmpty(),
        outboundText = outboundText,
        outboundKind = ruleset.outboundTag,
        locked = ruleset.locked == true,
        enabled = enabled,
        onClick = onEdit,
    ) {
        IconButton(onClick = onEdit, enabled = enabled, modifier = Modifier.size(36.dp)) {
            Icon(
                painter = painterResource(R.drawable.ic_edit_24dp),
                contentDescription = stringResource(R.string.acc_edit),
                tint = em.textSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
        Switch(
            checked = ruleset.enabled,
            onCheckedChange = onEnabledChange,
            enabled = enabled,
            colors = emeraldSwitchColors(),
        )
    }
}

/** Shared Emerald routing card. Both routing editors use the same typography,
 * padding, rounded surface, and semantic outbound pill. */
@Composable
internal fun RoutingRuleCardSurface(
    title: String,
    summary: String,
    outboundText: String,
    outboundKind: String,
    locked: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onOutboundClick: (() -> Unit)? = null,
    lockedDescription: String? = null,
    modifier: Modifier = Modifier,
    shadowElevation: androidx.compose.ui.unit.Dp = 0.dp,
    compact: Boolean = false,
    trailing: @Composable () -> Unit,
) {
    val em = LocalEmeraldPalette.current
    val (tagBg, tagFg) = when (outboundKind.lowercase()) {
        "block", "reject" -> em.dangerSoft to em.dangerText
        "direct" -> em.inset to em.textSecondary
        else -> em.primaryPill to em.primaryText
    }
    Surface(
        modifier = modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(EmeraldRadii.card),
        color = em.surface,
        shadowElevation = shadowElevation,
        border = BorderStroke(1.dp, em.border),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .padding(start = EmeraldSpacing.lg, end = EmeraldSpacing.sm, top = EmeraldSpacing.md, bottom = EmeraldSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = title, style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium, color = em.textPrimary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (locked) {
                        Spacer(Modifier.width(EmeraldSpacing.xs))
                        Icon(
                            painterResource(R.drawable.ic_lock_24dp),
                            contentDescription = lockedDescription ?: stringResource(R.string.acc_locked),
                            modifier = Modifier.size(15.dp), tint = em.textSecondary,
                        )
                    }
                }
                val outboundPill: @Composable (Modifier) -> Unit = { pillModifier ->
                    Text(
                        outboundText, fontSize = 11.sp, fontWeight = FontWeight.Medium,
                        color = tagFg, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = pillModifier.clip(RoundedCornerShape(EmeraldRadii.pill))
                            .background(tagBg)
                            .then(if (onOutboundClick != null) Modifier.clickable(enabled = enabled, onClick = onOutboundClick) else Modifier)
                            .padding(horizontal = EmeraldSpacing.sm, vertical = 2.dp),
                    )
                }
                if (compact && (summary.isNotEmpty() || outboundText.isNotEmpty())) {
                    Spacer(Modifier.height(EmeraldSpacing.xs))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (summary.isNotEmpty()) {
                            Text(summary, fontSize = 12.sp, color = em.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (outboundText.isNotEmpty()) {
                            if (summary.isNotEmpty()) Spacer(Modifier.width(EmeraldSpacing.sm))
                            outboundPill(Modifier.weight(1f, fill = false))
                        }
                    }
                } else {
                    if (summary.isNotEmpty()) {
                        Spacer(Modifier.height(3.dp))
                        Text(summary, fontSize = 12.sp, color = em.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (outboundText.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        outboundPill(Modifier)
                    }
                }
            }
            Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(start = EmeraldSpacing.sm)) {
                trailing()
            }
        }
    }
}
