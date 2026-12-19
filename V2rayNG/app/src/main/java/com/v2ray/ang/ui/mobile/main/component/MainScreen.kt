package com.v2ray.ang.ui.mobile.main.component

import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.mobile.PolicyOverview
import com.v2ray.ang.ui.mobile.PolicySummary
import com.v2ray.ang.ui.mobile.RuleSubscriptionActivity
import com.v2ray.ang.ui.mobile.compose.DomainPreviewDialog
import com.v2ray.ang.ui.mobile.compose.LocalEmeraldPalette
import com.v2ray.ang.ui.mobile.compose.OrbitalConnectButton
import com.v2ray.ang.ui.mobile.compose.OrbitalState
import com.v2ray.ang.ui.mobile.compose.QRCodeDialog
import com.v2ray.ang.ui.mobile.compose.RegionBadgeHelper
import com.v2ray.ang.ui.mobile.compose.SubscriptionUpdateDialog
import com.v2ray.ang.ui.mobile.compose.verticalScrollbar
import com.v2ray.ang.ui.mobile.main.MainAction
import com.v2ray.ang.vm.MainViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.Locale

private enum class HomeTab(val label: String, val iconRes: Int) {
    Connect("连接", R.drawable.ic_play_24dp),
    Nodes("节点", R.drawable.ic_routing_24dp),
    Subs("订阅", R.drawable.ic_subscriptions_24dp),
    Settings("设置", R.drawable.ic_settings_24dp),
}

@Composable
fun MainScreen(
    mainViewModel: MainViewModel,
    onAction: (MainAction) -> Unit,
    onNavigate: (MainDestination) -> Unit,
) {
    val em = LocalEmeraldPalette.current
    val context = LocalContext.current
    val uiState by mainViewModel.uiState.collectAsStateWithLifecycle()
    val policyOverview by mainViewModel.policyOverview.collectAsStateWithLifecycle()
    val groups = uiState.groups
    val isLoading by mainViewModel.isLoading.collectAsStateWithLifecycle()
    val isRunning = uiState.isRunning
    val displayText = mainViewModel.formatStatus(uiState.status)
    val selectedGuid = uiState.selectedGuid
    val doubleColumnDisplay = uiState.doubleColumnDisplay
    val confirmRemove = uiState.confirmRemove
    val shareQRCodeBitmap = uiState.shareQRCodeBitmap
    val searchQuery = uiState.searchQuery

    val scope = rememberCoroutineScope()
    var activeTab by rememberSaveable { mutableIntStateOf(0) }
    var showSearch by rememberSaveable { mutableStateOf(false) }
    var showDomainPreview by remember { mutableStateOf(false) }
    var showDelAllConfirm by remember { mutableStateOf(false) }
    var showDelDuplicateConfirm by remember { mutableStateOf(false) }
    var showDelInvalidConfirm by remember { mutableStateOf(false) }
    var showSubscriptionUpdateDialog by remember { mutableStateOf(false) }
    var showRemoveConfirm by rememberSaveable(stateSaver = ServerDeleteTarget.Saver) {
        mutableStateOf<ServerDeleteTarget?>(null)
    }
    var shareTarget by remember { mutableStateOf<Triple<String, ProfileItem, Boolean>?>(null) }

    // Session elapsed timer when connected
    var sessionStartElapsed by remember { mutableLongStateOf(0L) }
    var sessionSeconds by remember { mutableLongStateOf(0L) }
    LaunchedEffect(isRunning) {
        if (isRunning) {
            if (sessionStartElapsed == 0L) sessionStartElapsed = SystemClock.elapsedRealtime()
            while (true) {
                sessionSeconds = ((SystemClock.elapsedRealtime() - sessionStartElapsed) / 1000L).coerceAtLeast(0L)
                delay(1000L)
            }
        } else {
            sessionStartElapsed = 0L
            sessionSeconds = 0L
        }
    }

    val removeServer: (String, String) -> Unit = { guid, profileName ->
        if (confirmRemove) showRemoveConfirm = ServerDeleteTarget(guid, profileName)
        else onAction(MainAction.RemoveServer(guid))
    }

    val pagerState = rememberPagerState(
        initialPage = 0,
        pageCount = { groups.size.coerceAtLeast(1) },
    )
    LaunchedEffect(groups, uiState.selectedGroupId) {
        if (groups.isEmpty()) return@LaunchedEffect
        val selectedIndex = groups.indexOfFirst { it.id == uiState.selectedGroupId }
            .takeIf { it >= 0 } ?: 0
        if (!pagerState.isScrollInProgress && pagerState.settledPage != selectedIndex) {
            pagerState.scrollToPage(selectedIndex)
        }
    }
    val latestGroups by rememberUpdatedState(groups)
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .collect { page ->
                val currentGroups = latestGroups
                if (page in currentGroups.indices) {
                    onAction(MainAction.SelectGroup(currentGroups[page].id))
                }
            }
    }

    MainDialogs(
        showDelAllConfirm = showDelAllConfirm,
        onDismissDelAll = { showDelAllConfirm = false },
        onConfirmDelAll = { showDelAllConfirm = false; onAction(MainAction.RemoveAllServers) },
        showDelDuplicateConfirm = showDelDuplicateConfirm,
        onDismissDelDuplicate = { showDelDuplicateConfirm = false },
        onConfirmDelDuplicate = { showDelDuplicateConfirm = false; onAction(MainAction.RemoveDuplicateServers) },
        showDelInvalidConfirm = showDelInvalidConfirm,
        onDismissDelInvalid = { showDelInvalidConfirm = false },
        onConfirmDelInvalid = { showDelInvalidConfirm = false; onAction(MainAction.RemoveInvalidServers) },
        showRemoveConfirm = showRemoveConfirm,
        onDismissRemove = { showRemoveConfirm = null },
        onConfirmRemove = { guid -> showRemoveConfirm = null; onAction(MainAction.RemoveServer(guid)) },
    )
    if (shareTarget != null) {
        val (guid, profile, more) = shareTarget!!
        ShareMethodDialog(
            guid = guid,
            profile = profile,
            more = more,
            onDismiss = { shareTarget = null },
            onAction = onAction,
            onRemove = removeServer,
        )
    }
    if (shareQRCodeBitmap != null) {
        QRCodeDialog(bitmap = shareQRCodeBitmap, onDismiss = { onAction(MainAction.DismissQRCodeDialog) })
    }
    if (showSubscriptionUpdateDialog) {
        SubscriptionUpdateDialog(
            onLoadingStateChanged = { loading -> mainViewModel.setLoading(loading) },
            onUpdated = {
                onAction(MainAction.RefreshGroups)
                mainViewModel.refreshSelectedGuid()
            },
            onDismiss = { showSubscriptionUpdateDialog = false },
        )
    }
    if (showDomainPreview) {
        val rules = remember(policyOverview) { MmkvManager.decodeRoutingRulesets().orEmpty() }
        val defaultLabel = policyOverview?.snapshot?.selected?.remarks?.ifBlank { "proxy" } ?: "proxy"
        DomainPreviewDialog(
            rulesets = rules,
            defaultOutboundLabel = defaultLabel,
            onDismiss = { showDomainPreview = false },
        )
    }

    val selectedProfile = remember(selectedGuid) {
        selectedGuid?.let { MmkvManager.decodeServerConfig(it) }
    }
    val selectedDelay = remember(selectedGuid, uiState.status) {
        selectedGuid?.let { MmkvManager.decodeServerAffiliationInfo(it)?.testDelayMillis ?: 0L } ?: 0L
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(em.canvas)
            .windowInsetsPadding(WindowInsets.statusBars),
    ) {
        if (isLoading) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = em.primary,
                trackColor = em.primarySoft,
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (activeTab) {
                0 -> ConnectTabContent(
                    isRunning = isRunning,
                    isTesting = uiState.isTesting,
                    sessionSeconds = sessionSeconds,
                    statusText = displayText,
                    selectedProfile = selectedProfile,
                    selectedDelay = selectedDelay,
                    policyOverview = policyOverview,
                    onToggleService = { onAction(MainAction.ToggleService) },
                    onSwitchNodes = { activeTab = 1 },
                    onOpenRouting = { onNavigate(MainDestination.Routing) },
                    onOpenPerApp = { onNavigate(MainDestination.PerAppProxy) },
                    onOpenLogs = { onNavigate(MainDestination.Logcat) },
                    onOpenDomainPreview = { showDomainPreview = true },
                    onPingTest = {
                        if (isRunning) onAction(MainAction.TestCurrentServer)
                        else onAction(MainAction.TestAllServers)
                    },
                )

                1 -> NodesTabContent(
                    mainViewModel = mainViewModel,
                    groups = groups,
                    selectedGuid = selectedGuid,
                    isRunning = isRunning,
                    selectedProfile = selectedProfile,
                    selectedDelay = selectedDelay,
                    doubleColumnDisplay = doubleColumnDisplay,
                    showSearch = showSearch,
                    searchQuery = searchQuery,
                    locateTarget = uiState.locateTarget,
                    pagerState = pagerState,
                    onToggleSearch = {
                        val next = !showSearch
                        showSearch = next
                        if (!next) onAction(MainAction.Search(""))
                    },
                    onSearchChange = { onAction(MainAction.Search(it)) },
                    onAction = onAction,
                    onMoreMenuAction = { action ->
                        when (action) {
                            MainMoreMenuAction.RestartService -> onAction(MainAction.RestartService)
                            MainMoreMenuAction.DeleteAll -> showDelAllConfirm = true
                            MainMoreMenuAction.DeleteDuplicate -> showDelDuplicateConfirm = true
                            MainMoreMenuAction.DeleteInvalid -> showDelInvalidConfirm = true
                            MainMoreMenuAction.ExportAll -> onAction(MainAction.ExportAll)
                            MainMoreMenuAction.LocateSelected -> onAction(MainAction.LocateSelectedServer)
                            MainMoreMenuAction.SortByTestResults -> onAction(MainAction.SortByTestResults)
                            MainMoreMenuAction.TestAll -> onAction(MainAction.TestAllServers)
                            MainMoreMenuAction.TestAllRealPing -> onAction(MainAction.TestRealAllServers)
                            MainMoreMenuAction.UpdateSubscriptions -> onAction(MainAction.UpdateSubscriptions)
                            MainMoreMenuAction.UpdateSubscriptionsMore -> showSubscriptionUpdateDialog = true
                        }
                    },
                    onTabClick = { idx ->
                        scope.launch { pagerState.navigateToPageOptimized(idx, animateAdjacentPage = true) }
                    },
                    onShareServer = { guid, profile -> shareTarget = Triple(guid, profile, false) },
                    onMoreServer = { guid, profile -> shareTarget = Triple(guid, profile, true) },
                    onRemoveServer = removeServer,
                    onOpenConnect = { activeTab = 0 },
                )

                2 -> SubsTabContent(
                    nodeSubCount = MmkvManager.decodeSubscriptions().size,
                    nodeCount = MmkvManager.decodeAllServerList().size,
                    ruleSubCount = policyOverview?.subscriptionCount ?: 0,
                    onManageNodeSubs = { onNavigate(MainDestination.Subscriptions) },
                    onManageRuleSubs = {
                        context.startActivity(Intent(context, RuleSubscriptionActivity::class.java))
                    },
                    onUpdateAllNodes = { onAction(MainAction.UpdateSubscriptions) },
                )

                3 -> SettingsTabContent(
                    policyOverview = policyOverview,
                    doubleColumn = doubleColumnDisplay,
                    onToggleDoubleColumn = { enabled ->
                        MmkvManager.encodeSettings(AppConfig.PREF_DOUBLE_COLUMN_DISPLAY, enabled)
                        mainViewModel.refreshUiSettings()
                    },
                    onOpenDomainPreview = { showDomainPreview = true },
                    onOpenRuleSubs = {
                        context.startActivity(Intent(context, RuleSubscriptionActivity::class.java))
                    },
                    onNavigate = onNavigate,
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = em.border)

        // Unified 4-Tab Bottom Navigation (Consistent Rounded Pill Active Indicator)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(em.surface)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .height(66.dp)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HomeTab.entries.forEachIndexed { idx, tab ->
                val selected = idx == activeTab
                val tint = if (selected) em.primary else em.textSecondary
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (selected) em.primaryPill else Color.Transparent)
                        .clickable { activeTab = idx },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        painter = painterResource(tab.iconRes),
                        contentDescription = tab.label,
                        tint = tint,
                        modifier = Modifier.size(21.dp),
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = tab.label,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = tint,
                    )
                }
            }
        }
    }
}

@Composable
private fun ConnectTabContent(
    isRunning: Boolean,
    isTesting: Boolean,
    sessionSeconds: Long,
    statusText: String,
    selectedProfile: ProfileItem?,
    selectedDelay: Long,
    policyOverview: PolicyOverview?,
    onToggleService: () -> Unit,
    onSwitchNodes: () -> Unit,
    onOpenRouting: () -> Unit,
    onOpenPerApp: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenDomainPreview: () -> Unit,
    onPingTest: () -> Unit,
) {
    val em = LocalEmeraldPalette.current
    val context = LocalContext.current
    val scroll = rememberScrollState()
    val isVpn = remember { SettingsManager.isVpnMode() }
    val useHev = remember { MmkvManager.decodeSettingsBool(AppConfig.PREF_USE_HEV_TUNNEL, true) }

    val timerText = remember(sessionSeconds) {
        val h = sessionSeconds / 3600L
        val m = (sessionSeconds % 3600L) / 60L
        val s = sessionSeconds % 60L
        String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    val orbitalState = when {
        isTesting && !isRunning -> OrbitalState.CONNECTING
        isRunning -> OrbitalState.CONNECTED
        else -> OrbitalState.IDLE
    }

    val modeLabel = when {
        isRunning && isVpn && useHev -> "VPN · HevTunnel"
        isRunning && isVpn -> "VPN · 已启用"
        isRunning -> "仅代理模式"
        isVpn -> "VPN · 就绪"
        else -> "仅代理模式"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        // Minimal Top Bar
        Row(
            modifier = Modifier.fillMaxWidth().height(46.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_routing_24dp),
                contentDescription = null,
                tint = em.primary,
                modifier = Modifier.size(21.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.app_name),
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = em.textPrimary,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (isRunning) em.primary else em.textMuted),
            )
            Spacer(modifier = Modifier.weight(1f))
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = em.inset,
                border = BorderStroke(1.dp, em.border),
                modifier = Modifier.clickable(onClick = onOpenRouting),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (policyOverview != null) "分流 · ${policyOverview.enabledRules}" else "分流规则",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = em.textPrimary,
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            IconButton(
                onClick = onOpenLogs,
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(em.inset),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_logcat_24dp),
                    contentDescription = stringResource(R.string.title_logcat),
                    tint = em.textSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // Centerpiece Hero
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            OrbitalConnectButton(
                state = orbitalState,
                contentDescriptionText = if (isRunning) stringResource(R.string.acc_stop) else stringResource(R.string.acc_start),
                onClick = onToggleService,
                size = 196.dp,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = if (isRunning) "已连接" else "未连接",
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                color = em.textPrimary,
            )
            Spacer(modifier = Modifier.height(4.dp))
            val delayMeta = if (selectedDelay > 0L) " · $selectedDelay ms" else ""
            Text(
                text = if (isRunning) "$timerText$delayMeta" else "轻触按钮即可开启安全连接",
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = em.textSecondary,
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (isRunning) em.primaryPill else em.inset)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (isRunning) em.primary else em.textMuted),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = modeLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (isRunning) em.primary else em.textSecondary,
                )
            }
        }

        // Current Node Card
        Surface(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onSwitchNodes),
            shape = RoundedCornerShape(20.dp),
            color = em.surface,
            border = BorderStroke(1.dp, em.border),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(em.inset),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = selectedProfile?.let { RegionBadgeHelper.extractBadge(it.remarks) } ?: "ND",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = em.textPrimary,
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = selectedProfile?.remarks ?: "尚未选择节点",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = em.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = selectedProfile?.configType?.name ?: "点击前往节点列表选择",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = em.textSecondary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(em.inset)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                if (selectedDelay > 0L) {
                    Text(
                        text = "$selectedDelay ms",
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.Bold,
                        color = if (selectedDelay < 150L) em.primary else em.warnText,
                        modifier = Modifier.padding(end = 6.dp),
                    )
                }
                Text(text = "切换 ›", fontSize = 13.sp, color = em.textSecondary)
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Policy & Domain Hit Preview Card
        Surface(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenDomainPreview),
            shape = RoundedCornerShape(20.dp),
            color = em.surface,
            border = BorderStroke(1.dp, em.border),
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("默认出口", fontSize = 12.sp, color = em.textSecondary)
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = policyOverview?.let { PolicySummary.defaultText(context, it.snapshot.selected) } ?: "未选择",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = em.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = "域名预览 ›",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = em.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(em.primaryPill)
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = em.divider)
                Text(
                    text = if (policyOverview != null) PolicySummary.homeRulesText(context, policyOverview) else statusText,
                    fontSize = 12.sp,
                    color = em.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // 3 Quick Action Pills
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            QuickActionPill("分应用代理", active = true, modifier = Modifier.weight(1f), onClick = onOpenPerApp)
            QuickActionPill("路由规则", active = false, modifier = Modifier.weight(1f), onClick = onOpenRouting)
            QuickActionPill("延迟测试", active = false, modifier = Modifier.weight(1f), onClick = onPingTest)
        }
        Spacer(modifier = Modifier.height(10.dp))
    }
}

@Composable
private fun QuickActionPill(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val em = LocalEmeraldPalette.current
    Surface(
        modifier = modifier.height(40.dp).clickable(onClick = onClick),
        shape = RoundedCornerShape(999.dp),
        color = if (active) em.primaryPill else em.surface,
        border = if (active) null else BorderStroke(1.dp, em.border),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = if (active) em.primary else em.textPrimary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun NodesTabContent(
    mainViewModel: MainViewModel,
    groups: List<com.v2ray.ang.dto.GroupMapItem>,
    selectedGuid: String?,
    isRunning: Boolean,
    selectedProfile: ProfileItem?,
    selectedDelay: Long,
    doubleColumnDisplay: Boolean,
    showSearch: Boolean,
    searchQuery: String,
    locateTarget: com.v2ray.ang.dto.LocateTarget?,
    pagerState: androidx.compose.foundation.pager.PagerState,
    onToggleSearch: () -> Unit,
    onSearchChange: (String) -> Unit,
    onAction: (MainAction) -> Unit,
    onMoreMenuAction: (MainMoreMenuAction) -> Unit,
    onTabClick: (Int) -> Unit,
    onShareServer: (String, ProfileItem) -> Unit,
    onMoreServer: (String, ProfileItem) -> Unit,
    onRemoveServer: (String, String) -> Unit,
    onOpenConnect: () -> Unit,
) {
    val em = LocalEmeraldPalette.current
    var showImportMenu by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }
    val importMenuScrollState = rememberScrollState()
    val moreMenuScrollState = rememberScrollState()
    val maxMenuHeight = LocalConfiguration.current.screenHeightDp.dp - 120.dp
    val totalCount = remember(groups, searchQuery, selectedGuid) { MmkvManager.decodeAllServerList().size }

    Column(modifier = Modifier.fillMaxSize()) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("节点", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = em.textPrimary)
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = totalCount.toString(),
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Bold,
                color = em.textSecondary,
            )
            Spacer(modifier = Modifier.weight(1f))
            IconButton(onClick = onToggleSearch, modifier = Modifier.size(36.dp)) {
                Icon(
                    painterResource(R.drawable.ic_search_24dp),
                    contentDescription = stringResource(R.string.acc_search),
                    tint = em.textPrimary,
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = em.primaryPill,
                modifier = Modifier.height(34.dp).clickable { onAction(MainAction.TestRealAllServers) },
            ) {
                Box(modifier = Modifier.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                    Text("测速", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = em.primary)
                }
            }
            Spacer(modifier = Modifier.width(6.dp))
            Box {
                Surface(
                    shape = CircleShape,
                    color = em.surface,
                    border = BorderStroke(1.dp, em.border),
                    modifier = Modifier.size(34.dp).clickable { showImportMenu = true },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painterResource(R.drawable.ic_add_24dp),
                            contentDescription = stringResource(R.string.acc_add),
                            tint = em.textPrimary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                DropdownMenu(
                    expanded = showImportMenu,
                    onDismissRequest = { showImportMenu = false },
                    scrollState = importMenuScrollState,
                    containerColor = em.surface,
                    modifier = Modifier.heightIn(max = maxMenuHeight).verticalScrollbar(importMenuScrollState),
                ) {
                    ImportMenuContent { act ->
                        showImportMenu = false
                        onAction(act)
                    }
                }
            }
            Box {
                IconButton(onClick = { showMoreMenu = true }, modifier = Modifier.size(34.dp)) {
                    Icon(
                        painterResource(R.drawable.ic_more_vert_24dp),
                        contentDescription = stringResource(R.string.acc_more),
                        tint = em.textSecondary,
                    )
                }
                DropdownMenu(
                    expanded = showMoreMenu,
                    onDismissRequest = { showMoreMenu = false },
                    scrollState = moreMenuScrollState,
                    containerColor = em.surface,
                    modifier = Modifier.heightIn(max = maxMenuHeight).verticalScrollbar(moreMenuScrollState),
                ) {
                    MoreMenuContent { act ->
                        showMoreMenu = false
                        onMoreMenuAction(act)
                    }
                }
            }
        }

        if (showSearch) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchChange,
                placeholder = { Text(stringResource(R.string.menu_item_search), color = em.textMuted) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = em.surface,
                    unfocusedContainerColor = em.surface,
                    focusedBorderColor = em.primaryGlow,
                    unfocusedBorderColor = em.border,
                    focusedTextColor = em.textPrimary,
                    unfocusedTextColor = em.textPrimary,
                ),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        if (groups.size > 1) {
            GroupTabBar(
                groups = groups,
                selectedTabIndex = pagerState.currentPage.coerceIn(0, groups.lastIndex),
                mainViewModel = mainViewModel,
                onTabClick = onTabClick,
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (groups.isNotEmpty()) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    userScrollEnabled = true,
                    beyondViewportPageCount = 1,
                    key = { page -> groups.getOrNull(page)?.id ?: "group-page-$page" },
                ) { page ->
                    val group = groups.getOrNull(page) ?: return@HorizontalPager
                    GroupPagerPage(
                        groupId = group.id,
                        mainViewModel = mainViewModel,
                        selectedGuid = selectedGuid,
                        locateTarget = locateTarget,
                        doubleColumnDisplay = doubleColumnDisplay,
                        searchQuery = searchQuery,
                        onSelectServer = { guid -> onAction(MainAction.SelectServer(guid)) },
                        onEditServer = { guid, profile -> onAction(MainAction.EditServer(guid, profile)) },
                        onShareServer = onShareServer,
                        onMoreServer = onMoreServer,
                        onRemoveServer = onRemoveServer,
                        contentPadding = PaddingValues(top = 4.dp, bottom = 84.dp),
                    )
                }
            }

            // Floating Mini Connected Bar
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .height(54.dp)
                    .shadow(elevation = 6.dp, shape = RoundedCornerShape(20.dp))
                    .clickable(onClick = onOpenConnect),
                shape = RoundedCornerShape(20.dp),
                color = em.surface,
                border = BorderStroke(1.dp, em.border),
            ) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(start = 16.dp, end = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(if (isRunning) em.primary else em.textMuted),
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    val prefix = if (isRunning) "已连接" else "未连接"
                    val name = selectedProfile?.remarks ?: "尚未选择节点"
                    val ms = if (selectedDelay > 0L) " · $selectedDelay ms" else ""
                    Text(
                        text = "$prefix · $name$ms",
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.Bold,
                        color = em.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { onAction(MainAction.ToggleService) },
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(if (isRunning) em.primaryPill else em.inset),
                    ) {
                        Icon(
                            painter = painterResource(if (isRunning) R.drawable.ic_stop_24dp else R.drawable.ic_play_24dp),
                            contentDescription = null,
                            tint = if (isRunning) em.primary else em.textSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SubsTabContent(
    nodeSubCount: Int,
    nodeCount: Int,
    ruleSubCount: Int,
    onManageNodeSubs: () -> Unit,
    onManageRuleSubs: () -> Unit,
    onUpdateAllNodes: () -> Unit,
) {
    val em = LocalEmeraldPalette.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("订阅", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = em.textPrimary)
                Text(
                    text = "节点订阅 $nodeSubCount · 规则订阅 $ruleSubCount · 共 $nodeCount 节点",
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = em.textSecondary,
                )
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = em.primaryPill,
                modifier = Modifier.height(36.dp).clickable(onClick = onUpdateAllNodes),
            ) {
                Box(modifier = Modifier.padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                    Text("全部更新", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = em.primary)
                }
            }
        }

        // Node Subscriptions Card
        Surface(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onManageNodeSubs),
            shape = RoundedCornerShape(20.dp),
            color = em.surface,
            border = BorderStroke(1.dp, em.border),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(em.primaryPill),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(R.drawable.ic_subscriptions_24dp), null, tint = em.primary, modifier = Modifier.size(20.dp))
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("节点订阅", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = em.textPrimary)
                        Text("管理机场订阅链接与分组排序", fontSize = 12.sp, color = em.textSecondary)
                    }
                    Text(
                        text = "$nodeSubCount 组 ›",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = em.primary,
                    )
                }
            }
        }

        // Rule Subscriptions Card (P0 independent rule-set subscriptions!)
        Surface(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onManageRuleSubs),
            shape = RoundedCornerShape(20.dp),
            color = em.surface,
            border = BorderStroke(1.dp, em.border),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(em.inset),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(R.drawable.ic_routing_24dp), null, tint = em.textPrimary, modifier = Modifier.size(20.dp))
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("规则集订阅", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = em.textPrimary)
                        Text("独立于节点订阅 · 本机绑定出口优先（Shadowrocket DOMAIN / SUFFIX）", fontSize = 12.sp, color = em.textSecondary)
                    }
                    Text(
                        text = "$ruleSubCount 个 ›",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = em.textSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsTabContent(
    policyOverview: PolicyOverview?,
    doubleColumn: Boolean,
    onToggleDoubleColumn: (Boolean) -> Unit,
    onOpenDomainPreview: () -> Unit,
    onOpenRuleSubs: () -> Unit,
    onNavigate: (MainDestination) -> Unit,
) {
    val em = LocalEmeraldPalette.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("设置", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = em.textPrimary, modifier = Modifier.weight(1f))
            Text(
                text = "v${BuildConfig.VERSION_NAME}",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = em.textSecondary,
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(em.inset)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }

        // Core status mint banner
        Surface(
            modifier = Modifier.fillMaxWidth().clickable { onNavigate(MainDestination.Logcat) },
            shape = RoundedCornerShape(18.dp),
            color = em.primarySoft,
            border = BorderStroke(1.dp, em.primaryBorder),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(em.primaryPill),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(R.drawable.ic_logcat_24dp), null, tint = em.primary, modifier = Modifier.size(18.dp))
                }
                Spacer(modifier = Modifier.width(12.dp))
                Text("核心就绪 · 查看运行日志与诊断", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = em.textPrimary, modifier = Modifier.weight(1f))
                Text("日志 ›", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = em.primary)
            }
        }

        SettingsSectionLabel("路由与代理")
        SettingsCardGroup {
            SettingsCardRow(R.drawable.ic_routing_24dp, "分流策略与规则", policyOverview?.let { "${it.enabledRules} 条启用" }, onClick = { onNavigate(MainDestination.Routing) })
            SettingsCardDivider()
            SettingsCardRow(R.drawable.ic_subscriptions_24dp, "规则集订阅", policyOverview?.let { "${it.subscriptionCount} 个订阅" }, onClick = onOpenRuleSubs)
            SettingsCardDivider()
            SettingsCardRow(R.drawable.ic_search_24dp, "域名分流预览", "即时验证", onClick = onOpenDomainPreview)
            SettingsCardDivider()
            SettingsCardRow(R.drawable.ic_per_apps_24dp, "分应用代理", null, onClick = { onNavigate(MainDestination.PerAppProxy) })
        }

        SettingsSectionLabel("连接与外观")
        SettingsCardGroup {
            SettingsCardRow(R.drawable.ic_settings_24dp, "核心、DNS 与主题设置", null, onClick = { onNavigate(MainDestination.Settings) })
            SettingsCardDivider()
            Row(
                modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.size(34.dp).clip(RoundedCornerShape(11.dp)).background(em.inset),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(R.drawable.ic_routing_24dp), null, tint = em.textPrimary, modifier = Modifier.size(18.dp))
                }
                Spacer(modifier = Modifier.width(12.dp))
                Text("双列节点卡片", fontSize = 15.sp, color = em.textPrimary, modifier = Modifier.weight(1f))
                Switch(
                    checked = doubleColumn,
                    onCheckedChange = onToggleDoubleColumn,
                    colors = SwitchDefaults.colors(checkedTrackColor = em.primarySolid, checkedThumbColor = Color.White),
                )
            }
        }

        SettingsSectionLabel("工具与系统")
        SettingsCardGroup {
            SettingsCardRow(R.drawable.ic_file_24dp, "Geo 资源文件", null, onClick = { onNavigate(MainDestination.UserAssets) })
            SettingsCardDivider()
            SettingsCardRow(R.drawable.ic_restore_24dp, "备份与恢复", null, onClick = { onNavigate(MainDestination.BackupRestore) })
            SettingsCardDivider()
            SettingsCardRow(R.drawable.ic_check_update_24dp, "检查更新", null, onClick = { onNavigate(MainDestination.CheckUpdate) })
            SettingsCardDivider()
            SettingsCardRow(R.drawable.ic_about_24dp, "关于 v2rayNG", null, onClick = { onNavigate(MainDestination.About) })
        }
        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun SettingsSectionLabel(text: String) {
    val em = LocalEmeraldPalette.current
    Text(
        text = text,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        color = em.textSecondary,
        modifier = Modifier.padding(start = 4.dp, top = 16.dp, bottom = 8.dp),
    )
}

@Composable
private fun SettingsCardGroup(content: @Composable () -> Unit) {
    val em = LocalEmeraldPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = em.surface,
        border = BorderStroke(1.dp, em.border),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) { content() }
    }
}

@Composable
private fun SettingsCardDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 60.dp),
        thickness = 1.dp,
        color = LocalEmeraldPalette.current.divider,
    )
}

@Composable
private fun SettingsCardRow(
    iconRes: Int,
    title: String,
    trailing: String?,
    onClick: () -> Unit,
) {
    val em = LocalEmeraldPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(34.dp).clip(RoundedCornerShape(11.dp)).background(em.inset),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(iconRes), null, tint = em.textPrimary, modifier = Modifier.size(18.dp))
        }
        Spacer(modifier = Modifier.width(12.dp))
        Text(title, fontSize = 15.sp, color = em.textPrimary, modifier = Modifier.weight(1f))
        if (!trailing.isNullOrBlank()) {
            Text(trailing, fontSize = 13.sp, color = em.textSecondary, modifier = Modifier.padding(end = 6.dp))
        }
        Text("›", fontSize = 18.sp, color = em.textMuted)
    }
}
