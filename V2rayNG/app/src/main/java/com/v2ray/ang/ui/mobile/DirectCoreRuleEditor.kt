package com.v2ray.ang.ui.mobile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import com.v2ray.ang.ui.mobile.compose.SettingsSwitchItem
import com.v2ray.ang.ui.mobile.compose.SettingsEditItem
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.AndroidDirectCoreGeoSiteProvider
import com.v2ray.ang.core.AndroidDirectCoreInspector
import com.v2ray.ang.core.AndroidDirectCoreNodeRepository
import com.v2ray.ang.core.DirectCoreGeoSiteUpdateResult
import com.v2ray.ang.core.DirectCoreExplainReport
import com.v2ray.ang.core.DirectCoreLanRules
import com.v2ray.ang.core.DirectCoreLegacyRuleImport
import com.v2ray.ang.core.DirectCorePolicyBinding
import com.v2ray.ang.core.DirectCorePreflightReport
import com.v2ray.ang.core.DirectCorePreviewResult
import com.v2ray.ang.core.DirectCoreProfileMapper
import com.v2ray.ang.core.DirectCorePresetRules
import com.v2ray.ang.core.DirectCoreRuleContent
import com.v2ray.ang.core.DirectCoreRuleEngine
import com.v2ray.ang.core.DirectCoreRuleQueueResult
import com.v2ray.ang.core.DirectCoreRuleSet
import com.v2ray.ang.core.DirectCoreRuleSnapshot
import com.v2ray.ang.core.DirectCoreRulesRepository
import com.v2ray.ang.core.DirectCoreTestSelection
import com.v2ray.ang.core.DirectCoreValidationResult
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.EmeraldSettingsCard
import com.v2ray.ang.ui.mobile.compose.EmeraldCardDivider
import com.v2ray.ang.ui.mobile.compose.SettingsMenuItem
import com.v2ray.ang.ui.mobile.compose.PreferenceGroupHeader
import com.v2ray.ang.ui.mobile.compose.EmeraldRadii
import com.v2ray.ang.ui.mobile.compose.EmeraldSpacing
import com.v2ray.ang.ui.mobile.compose.LocalEmeraldPalette
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class DirectCoreRulePage(val title: String) {
    OVERVIEW("分流策略与规则"),
    CORE("核心选项"),
    ORDER(""),
    GEO("Geo 资源"),
    PREVIEW("分流预览");

    val showsOverview: Boolean get() = this == OVERVIEW
    fun back(): DirectCoreRulePage? = if (showsOverview) null else OVERVIEW
}

internal data class DirectCoreNodeChoice(
    val guid: String,
    val label: String,
)

/**
 * Minimal independent text-rule editor used only by the standalone directtest package.
 * Legacy RulesetItem is read only by the explicit import action; Xray is never invoked.
 */
@Composable
fun DirectCoreRuleEditorScreen(onBackClick: () -> Unit) {
    val context = LocalContext.current
    val em = LocalEmeraldPalette.current
    val repository = remember { DirectCoreRulesRepository() }
    val scope = rememberCoroutineScope()
    val initial = remember { repository.load() }
    val initialSnapshot = initial.draft ?: initial.pending ?: initial.lastSuccessful
    val defaultDns = remember {
        try {
            SettingsManager.getDomesticDnsServers()
                .firstNotNullOfOrNull { DirectCoreProfileMapper.normalizeUpstreamOrNull(it) }
        } catch (_: RuntimeException) {
            null
        } ?: "1.1.1.1:53"
    }
    val defaultMtu = remember {
        try {
            SettingsManager.getVpnMtu().toString()
        } catch (_: RuntimeException) {
            "1500"
        }
    }

    var state by remember { mutableStateOf(initial) }
    var ruleText by remember {
        mutableStateOf(initialSnapshot?.ruleText ?: DirectCoreLanRules.defaultRuleText())
    }
    var ruleSets by remember { mutableStateOf(initialSnapshot?.ruleSets ?: emptyList()) }
    var bindings by remember { mutableStateOf(initialSnapshot?.bindings ?: emptyList()) }
    var geositeRefs by remember { mutableStateOf(initialSnapshot?.geositeRefs ?: emptyList()) }
    var dnsUpstream by remember { mutableStateOf(initialSnapshot?.dnsUpstream ?: defaultDns) }
    var fakeIP by remember { mutableStateOf(initialSnapshot?.fakeIP ?: true) }
    var sniffing by remember { mutableStateOf(initialSnapshot?.sniffing ?: false) }
    var fragment by remember { mutableStateOf(initialSnapshot?.fragment ?: false) }
    var mux by remember { mutableStateOf(initialSnapshot?.mux ?: false) }
    var remoteDns by remember { mutableStateOf(initialSnapshot?.remoteDns ?: "1.1.1.1:53") }
    var mtuText by remember { mutableStateOf((initialSnapshot?.mtu ?: defaultMtu.toIntOrNull() ?: 1500).toString()) }
    var nodeChoices by remember {
        mutableStateOf(
            loadNodeChoices()
        )
    }
    var previewHost by remember { mutableStateOf("") }
    var previewPort by remember { mutableStateOf("443") }
    var previewNetwork by remember { mutableStateOf("tcp") }
    var previewReport by remember { mutableStateOf<DirectCoreExplainReport?>(null) }
    var previewError by remember { mutableStateOf("") }
    var preflightReport by remember { mutableStateOf<DirectCorePreflightReport?>(null) }
    var statusMessage by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(initialSnapshot == null) }
    var panel by remember { mutableStateOf(DirectCoreRulePage.OVERVIEW) }
    var addRuleRequest by remember { mutableStateOf(0L) }
    var showRuleMenu by remember { mutableStateOf(false) }
    var geoSiteStatus by remember { mutableStateOf(AndroidDirectCoreGeoSiteProvider.status()) }

    fun usedBindings(): List<DirectCorePolicyBinding> {
        val rows = DirectCoreOrderedRules.parse(ruleText).rows
        if (rows.any { it.policy == null }) return bindings
        val used = rows.mapNotNull { it.policy }
        return bindings.filter { binding -> used.any { it.equals(binding.alias, true) } }
    }

    fun currentContent(): DirectCoreRuleContent = DirectCoreRuleContent(
        ruleText = ruleText,
        ruleSets = ruleSets,
        bindings = usedBindings(),
        dnsUpstream = dnsUpstream.trim(),
        mtu = mtuText.trim().toIntOrNull() ?: -1,
        fakeIP = fakeIP,
        sniffing = sniffing,
        fragment = fragment,
        remoteDns = remoteDns.trim(),
        mux = mux,
        geositeRefs = geositeRefs,
    )

    fun snapshotForPreview(): DirectCoreRuleSnapshot = DirectCoreRuleSnapshot(
        version = 0L,
        ruleText = ruleText,
        ruleSets = ruleSets,
        bindings = usedBindings(),
        dnsUpstream = dnsUpstream.trim(),
        mtu = mtuText.trim().toIntOrNull() ?: -1,
        fakeIP = fakeIP,
        sniffing = sniffing,
        fragment = fragment,
        remoteDns = remoteDns.trim(),
        mux = mux,
        geositeRefs = geositeRefs,
    )

    suspend fun queueCurrentContent() {
        busy = true
        statusMessage = ""
        val started = System.nanoTime()
        val content = currentContent()
        val unchanged = withContext(Dispatchers.IO) { repository.unchangedCandidate(content) }
        if (unchanged != null) {
            state = unchanged
            busy = false
            statusMessage = if (unchanged.pending != null) "没有修改，规则已保存 v${unchanged.pending.version}，下次连接生效。"
                else "没有修改，无需重复保存。"
            android.util.Log.i("DirectCorePerf", "save unchanged total_ms=${(System.nanoTime() - started) / 1_000_000}")
            return
        }
        val (result, validationReport) = withContext(Dispatchers.IO) {
            var capturedReport: DirectCorePreflightReport? = null
            val queued = repository.queuePending(content) { candidate ->
                val validation = DirectCoreRuleEngine.validateCandidate(
                    candidate,
                    AndroidDirectCoreNodeRepository,
                    AndroidDirectCoreInspector,
                    onTiming = { stage, ms -> android.util.Log.i("DirectCorePerf", "save stage=$stage ms=$ms") },
                )
                capturedReport = when (validation) {
                    is DirectCoreValidationResult.Valid -> validation.report
                    is DirectCoreValidationResult.Invalid -> validation.report
                }
                validation
            }
            queued to capturedReport
        }
        busy = false
        android.util.Log.i("DirectCorePerf", "save changed total_ms=${(System.nanoTime() - started) / 1_000_000}")
        when (result) {
            is DirectCoreRuleQueueResult.Accepted -> {
                state = result.state
                geositeRefs = result.snapshot.geositeRefs
                bindings = result.snapshot.bindings
                preflightReport = validationReport
                statusMessage = if (state.activeVersion != null) {
                    "预检通过，待启用 v${result.snapshot.version}；仅下次启动生效，不会停止当前 VPN。"
                } else {
                    "预检通过，待启用 v${result.snapshot.version}。返回主界面开启 VPN 后生效。"
                }
            }
            is DirectCoreRuleQueueResult.Rejected -> {
                state = result.state
                preflightReport = result.validation.report
                statusMessage = "预检失败，未改变待启用/最后成功：${result.validation.message}"
            }
            is DirectCoreRuleQueueResult.Failure -> {
                state = result.state
                statusMessage = result.message
            }
        }
    }

    suspend fun importLegacyRules() {
        busy = true
        try {
            val content = currentContent()
            val result = withContext(Dispatchers.IO) {
                DirectCoreLegacyRuleImport.merge(
                    content,
                    MmkvManager.decodeRoutingRulesets().orEmpty(),
                    AndroidDirectCoreNodeRepository,
                )
            }
            ruleText = result.content.ruleText
            ruleSets = result.content.ruleSets
            bindings = result.content.bindings
            statusMessage = context.getString(R.string.direct_core_import_legacy_result, result.imported, result.skipped)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "direct-core: explicit legacy routing import failed", e)
            statusMessage = context.getString(R.string.direct_core_import_legacy_error)
        } finally {
            busy = false
        }
    }

    LaunchedEffect(Unit) {
        // MainActivity seeds first, but this also covers deep links and startup races.
        // Never replace an existing draft, pending or successful configuration.
        if (initialSnapshot == null) {
            busy = true
            val seeded = withContext(Dispatchers.IO) { DirectCorePresetRules.ensureInitialized(context) }
            val snapshot = seeded.draft ?: seeded.pending ?: seeded.lastSuccessful
            if (snapshot != null) {
                state = seeded
                ruleText = snapshot.ruleText
                ruleSets = snapshot.ruleSets
                bindings = snapshot.bindings
                geositeRefs = snapshot.geositeRefs
                dnsUpstream = snapshot.dnsUpstream
                mtuText = snapshot.mtu.toString()
                fakeIP = snapshot.fakeIP
                sniffing = snapshot.sniffing
                fragment = snapshot.fragment
                remoteDns = snapshot.remoteDns
                mux = snapshot.mux
            }
            busy = false
        }
    }

    fun navigateBack() {
        val parent = panel.back()
        if (parent == null) onBackClick() else panel = parent
    }
    BackHandler(enabled = !panel.showsOverview) { navigateBack() }
    val pageScrollState = key(panel) { rememberScrollState() }

    Scaffold(
        containerColor = em.canvas,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = if (panel == DirectCoreRulePage.ORDER) stringResource(R.string.routing_settings_rule_title) else panel.title,
                onBackClick = ::navigateBack,
                isLoading = busy,
                actions = {
                    if (panel == DirectCoreRulePage.ORDER) {
                        IconButton(onClick = { addRuleRequest++ }, enabled = !busy) {
                            Icon(painterResource(R.drawable.ic_add_24dp), stringResource(R.string.acc_add_rule))
                        }
                        IconButton(onClick = { scope.launch { queueCurrentContent() } }, enabled = !busy) {
                            Icon(painterResource(R.drawable.ic_fab_check), stringResource(R.string.routing_settings_save))
                        }
                        Box {
                            IconButton(onClick = { showRuleMenu = true }, enabled = !busy) {
                                Icon(painterResource(R.drawable.ic_more_vert_24dp), stringResource(R.string.acc_more))
                            }
                            DropdownMenu(expanded = showRuleMenu, onDismissRequest = { showRuleMenu = false },
                                containerColor = MaterialTheme.colorScheme.surface) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.direct_core_import_legacy_rules)) },
                                    onClick = { showRuleMenu = false; scope.launch { importLegacyRules() } })
                            }
                        }
                    } else if (panel == DirectCoreRulePage.CORE) {
                        IconButton(onClick = { scope.launch { queueCurrentContent() } }, enabled = !busy) {
                            Icon(painterResource(R.drawable.ic_fab_check), stringResource(R.string.routing_settings_save))
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        if (panel == DirectCoreRulePage.ORDER) {
            DirectCoreOrderedRuleList(
                initialText = ruleText,
                ruleSets = ruleSets,
                bindings = bindings,
                nodes = nodeChoices,
                onBindingsChange = { bindings = it },
                onTextChange = { ruleText = it },
                busy = busy,
                addRequest = addRuleRequest,
                statusMessage = statusMessage,
                modifier = Modifier.padding(innerPadding),
            )
        } else Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(pageScrollState)
                .padding(horizontal = EmeraldSpacing.lg, vertical = EmeraldSpacing.md),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (panel.showsOverview) {
            val defaultPolicy = DirectCoreOrderedRules.parse(ruleText).rows.lastOrNull { it.isFinal }?.policy
            val defaultLabel = bindings.firstOrNull { it.alias == defaultPolicy }
                ?.let { binding -> nodeChoices.firstOrNull { it.guid == binding.guid }?.label?.substringBefore(" · ") }
                ?: "未绑定节点"
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(EmeraldRadii.card),
                color = if (state.activeVersion != null) em.primarySoft else em.surface,
                border = BorderStroke(1.dp, em.border),
            ) {
                Column(modifier = Modifier.padding(EmeraldSpacing.lg), verticalArrangement = Arrangement.spacedBy(EmeraldSpacing.sm)) {
                    Text("当前策略", style = MaterialTheme.typography.titleSmall, color = em.textSecondary)
                    Text(stringResource(R.string.routing_settings_rule_title), style = MaterialTheme.typography.titleLarge, color = em.textPrimary)
                    Text("默认出口 · $defaultLabel", style = MaterialTheme.typography.bodyMedium, color = em.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (state.pending != null) "规则已保存 · 下次连接生效"
                        else if (state.activeVersion != null) "已生效版本 ${state.activeVersion}"
                        else if (state.lastSuccessful != null) "规则已就绪"
                        else "尚未完成配置",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.activeVersion != null) em.primaryText else em.textSecondary,
                    )
                }
            }
            if (DirectCoreTestSelection.isBlankRulesEnabled()) {
                Text(
                    "显式 Blank 对照模式当前已启用，将优先于本规则启动；如需测试本地规则，请先到“内核测试入口”关闭 Blank。",
                    style = MaterialTheme.typography.bodySmall,
                    color = em.warnText,
                )
            }
            PreferenceGroupHeader("分流设置")
            EmeraldSettingsCard {
                SettingsMenuItem(
                    icon = painterResource(R.drawable.ic_routing_24dp),
                    title = stringResource(R.string.routing_settings_rule_title),
                    subtitle = stringResource(R.string.routing_settings_rule_section_hint),
                    onClick = { if (!busy) panel = DirectCoreRulePage.ORDER },
                )
                EmeraldCardDivider()
                SettingsMenuItem(
                    icon = painterResource(R.drawable.ic_source_code_24dp),
                    title = "核心选项",
                    subtitle = "Fake IP、嗅探、分片、多路复用",
                    onClick = { if (!busy) panel = DirectCoreRulePage.CORE },
                )
                EmeraldCardDivider()
                SettingsMenuItem(
                    icon = painterResource(R.drawable.ic_file_24dp),
                    title = "Geo 资源",
                    subtitle = geoSiteStatus.currentVersion ?: "内置数据可用",
                    onClick = { if (!busy) panel = DirectCoreRulePage.GEO },
                )
                EmeraldCardDivider()
                SettingsMenuItem(
                    icon = painterResource(R.drawable.ic_search_24dp),
                    title = "分流预览",
                    subtitle = "验证域名或 IP 的实际规则命中",
                    onClick = { if (!busy) panel = DirectCoreRulePage.PREVIEW },
                )
            }
            }
            if (statusMessage.isNotBlank()) {
                Text(statusMessage, style = MaterialTheme.typography.bodySmall, color = em.textPrimary)
            }
            if (panel == DirectCoreRulePage.GEO) {
            Text(
                "GeoSite 官方二进制数据（Loyalsoldier/v2ray-rules-dat）",
                style = MaterialTheme.typography.titleSmall,
                color = em.textSecondary,
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(EmeraldRadii.card),
                color = em.surface,
                border = BorderStroke(1.dp, em.border),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "来源：https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geosite.dat",
                        style = MaterialTheme.typography.bodySmall,
                        color = em.textSecondary,
                    )
                    Text(
                        "更新时同时读取同发布 .sha256sum 校验；只接受官方 HTTPS 与官方重定向主机。",
                        style = MaterialTheme.typography.bodySmall,
                        color = em.textSecondary,
                    )
                    geoSiteStatus.error?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = em.dangerText)
                    }
                    Text(
                        "当前版本：${geoSiteStatus.currentVersion ?: "内置基线（未下载更新）"} " +
                            (geoSiteStatus.currentSha256?.take(12)?.let { "SHA $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = em.textPrimary,
                    )
                    geoSiteStatus.currentSavedAtMillis?.let { millis ->
                        val stamp = try {
                            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                                .format(java.util.Date(millis))
                        } catch (_: RuntimeException) {
                            millis.toString()
                        }
                        Text("缓存时间：$stamp", style = MaterialTheme.typography.bodySmall, color = em.textSecondary)
                    }
                    Text(
                        "上一版本：${geoSiteStatus.previousVersion ?: "无"} " +
                            (geoSiteStatus.previousSha256?.take(12)?.let { "SHA $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = em.textSecondary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    statusMessage = ""
                                    val result = withContext(Dispatchers.IO) {
                                        AndroidDirectCoreGeoSiteProvider.update(ruleText)
                                    }
                                    busy = false
                                    when (result) {
                                        is DirectCoreGeoSiteUpdateResult.Success -> {
                                            geoSiteStatus = result.status
                                            geositeRefs = emptyList()
                                            statusMessage = "GeoSite 数据已更新：${result.status.currentVersion ?: ""}；已有快照仍固定旧版本，重新预检后生成新快照。"
                                        }
                                        is DirectCoreGeoSiteUpdateResult.Failure -> {
                                            geoSiteStatus = result.status
                                            statusMessage = result.message
                                        }
                                    }
                                }
                            },
                        ) { Text("手动更新 GeoSite 数据") }
                        OutlinedButton(
                            enabled = !busy && geoSiteStatus.previousVersion != null,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    statusMessage = ""
                                    val result = withContext(Dispatchers.IO) {
                                        AndroidDirectCoreGeoSiteProvider.rollback()
                                    }
                                    busy = false
                                    when (result) {
                                        is DirectCoreGeoSiteUpdateResult.Success -> {
                                            geoSiteStatus = result.status
                                            geositeRefs = emptyList()
                                            statusMessage = "GeoSite 已回滚：当前 ${result.status.currentVersion ?: ""}。"
                                        }
                                        is DirectCoreGeoSiteUpdateResult.Failure -> {
                                            geoSiteStatus = result.status
                                            statusMessage = result.message
                                        }
                                    }
                                }
                            },
                        ) { Text("回滚上一版") }
                    }
                }
            }

            }
            if (panel == DirectCoreRulePage.CORE) {
                PreferenceGroupHeader("核心选项")
                EmeraldSettingsCard {
                    SettingsSwitchItem(
                        icon = painterResource(R.drawable.ic_shield_24dp),
                        title = "Fake IP", summary = "代理返回合成 IP，直连返回真实 IP",
                        checked = fakeIP, onCheckedChange = { fakeIP = it }, enabled = !busy,
                    )
                    EmeraldCardDivider()
                    SettingsSwitchItem(
                        icon = painterResource(R.drawable.ic_search_24dp),
                        title = stringResource(R.string.title_pref_sniffing_enabled), summary = "识别域名，仅用于分流",
                        checked = sniffing, onCheckedChange = { sniffing = it }, enabled = !busy,
                    )
                    EmeraldCardDivider()
                    SettingsSwitchItem(
                        icon = painterResource(R.drawable.ic_outline_filter_alt_24),
                        title = stringResource(R.string.title_pref_fragment_enabled), summary = "TLS ClientHello 分段发送",
                        checked = fragment, onCheckedChange = { fragment = it }, enabled = !busy,
                    )
                    EmeraldCardDivider()
                    SettingsSwitchItem(
                        icon = painterResource(R.drawable.ic_nodes_24dp),
                        title = stringResource(R.string.title_pref_mux_enabled), summary = "仅普通 VLESS，Vision 不支持",
                        checked = mux, onCheckedChange = { mux = it }, enabled = !busy,
                    )
                }
                PreferenceGroupHeader("DNS / MTU")
                EmeraldSettingsCard {
                    SettingsEditItem(
                        icon = painterResource(R.drawable.ic_routing_24dp),
                        title = "直连 DNS", value = dnsUpstream,
                        onValueChanged = { dnsUpstream = it }, enabled = !busy,
                    )
                    if (!fakeIP) {
                        EmeraldCardDivider()
                        SettingsEditItem(
                            icon = painterResource(R.drawable.ic_routing_24dp),
                            title = "代理 DNS", value = remoteDns,
                            onValueChanged = { remoteDns = it }, enabled = !busy,
                        )
                    }
                    EmeraldCardDivider()
                    SettingsEditItem(
                        icon = painterResource(R.drawable.ic_settings_24dp),
                        title = "MTU", value = mtuText,
                        onValueChanged = { mtuText = it }, enabled = !busy, keyboardNumber = true,
                    )
                }
            }
            if (panel == DirectCoreRulePage.PREVIEW) {
            Text("域名/IP + 端口 + 网络预览（与 Go 真实选路同一语义）", style = MaterialTheme.typography.titleSmall, color = em.textSecondary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DirectRuleField(
                    value = previewHost,
                    onValueChange = { previewHost = it },
                    modifier = Modifier.weight(1.2f),
                    label = { Text("域名或 IP") },
                    singleLine = true,
                )
                DirectRuleField(
                    value = previewPort,
                    onValueChange = { previewPort = it },
                    modifier = Modifier.weight(0.5f),
                    label = { Text("端口") },
                    singleLine = true,
                )
                DirectRuleField(
                    value = previewNetwork,
                    onValueChange = { previewNetwork = it },
                    modifier = Modifier.weight(0.5f),
                    label = { Text("tcp/udp") },
                    singleLine = true,
                )
            }
            Button(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        previewReport = null
                        previewError = ""
                        val port = previewPort.trim().toIntOrNull() ?: -1
                        val result = withContext(Dispatchers.IO) {
                            DirectCoreRuleEngine.preview(
                                snapshot = snapshotForPreview(),
                                repository = AndroidDirectCoreNodeRepository,
                                inspector = AndroidDirectCoreInspector,
                                host = previewHost,
                                port = port,
                                network = previewNetwork,
                            )
                        }
                        busy = false
                        when (result) {
                            is DirectCorePreviewResult.Success -> previewReport = result.report
                            is DirectCorePreviewResult.Failure -> {
                                previewReport = result.report
                                previewError = result.message
                            }
                        }
                    }
                },
            ) { Text("预览命中") }
            previewError.takeIf { it.isNotBlank() }?.let {
                Text("预览失败：$it", style = MaterialTheme.typography.bodySmall, color = em.dangerText)
            }
            previewReport?.let { report ->
                if (report.ok) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(EmeraldRadii.card),
                        color = em.surface,
                        border = BorderStroke(1.dp, em.border),
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("预期动作：${report.expectedAction}；策略：${report.policyAlias.ifBlank { "-" }}", color = em.textPrimary)
                            Text(
                                "命中：${if (report.matched) "规则" else "FINAL/默认"}；来源=${report.sourceId} 顶行=${report.topLine} 集合行=${report.setLine}",
                                style = MaterialTheme.typography.bodySmall,
                                color = em.textPrimary,
                            )
                            if (report.outboundId.isNotBlank()) {
                                Text(
                                    "脱敏出口 ID：${report.outboundId}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = em.textSecondary,
                                )
                            }
                            if (report.pendingResolution) {
                                Text(
                                    "注：节点域名尚未解析，这是规则预测，不代表实际已拨号出口。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = em.warnText,
                                )
                            }
                        }
                    }
                }
            }

            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun loadNodeChoices(): List<DirectCoreNodeChoice> {
    return try {
        OutboundCatalog.entries().map { entry ->
            val remarks = entry.profile.remarks.trim().ifEmpty { "(无名称)" }
            DirectCoreNodeChoice(
                guid = entry.guid,
                label = "$remarks · ${entry.guid}",
            )
        }
    } catch (_: RuntimeException) {
        emptyList()
    }
}


@Composable
private fun DirectRuleField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: @Composable () -> Unit,
    singleLine: Boolean = false,
) {
    val em = LocalEmeraldPalette.current
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        label = label,
        singleLine = singleLine,
        maxLines = if (singleLine) 1 else 14,
        shape = RoundedCornerShape(EmeraldRadii.input),
        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = em.surface,
            unfocusedContainerColor = em.inset,
            focusedBorderColor = em.primarySolid,
            unfocusedBorderColor = em.border,
            focusedTextColor = em.textPrimary,
            unfocusedTextColor = em.textPrimary,
            focusedLabelColor = em.primaryText,
            unfocusedLabelColor = em.textSecondary,
        ),
    )
}
