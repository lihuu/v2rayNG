package com.v2ray.ang.ui.mobile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.core.AndroidDirectCoreGeoSiteProvider
import com.v2ray.ang.core.AndroidDirectCoreInspector
import com.v2ray.ang.core.AndroidDirectCoreNodeRepository
import com.v2ray.ang.core.DirectCoreGeoSiteUpdateResult
import com.v2ray.ang.core.DirectCoreExplainReport
import com.v2ray.ang.core.DirectCoreLanRules
import com.v2ray.ang.core.DirectCorePolicyBinding
import com.v2ray.ang.core.DirectCorePreflightReport
import com.v2ray.ang.core.DirectCorePreviewResult
import com.v2ray.ang.core.DirectCoreProfileMapper
import com.v2ray.ang.core.DirectCorePresetRules
import com.v2ray.ang.core.DirectCoreRuleContent
import com.v2ray.ang.core.DirectCoreRuleDraftResult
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
import com.v2ray.ang.ui.mobile.compose.SelectListDialog
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class DirectCoreRulePage(val title: String) {
    OVERVIEW("分流策略与规则"),
    CORE("核心选项"),
    RULES("自定义规则与出口"),
    GEO("Geo 资源"),
    PREVIEW("分流预览");

    val showsOverview: Boolean get() = this == OVERVIEW
    fun back(): DirectCoreRulePage? = if (showsOverview) null else OVERVIEW
}

private data class DirectCoreNodeChoice(
    val guid: String,
    val label: String,
)

/**
 * Minimal independent text-rule editor used only by the standalone directtest package.
 * Legacy RulesetItem / Xray configuration is never read or written here.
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
    var pickerBindingIndex by remember { mutableStateOf(-1) }
    var previewHost by remember { mutableStateOf("") }
    var previewPort by remember { mutableStateOf("443") }
    var previewNetwork by remember { mutableStateOf("tcp") }
    var previewReport by remember { mutableStateOf<DirectCoreExplainReport?>(null) }
    var previewError by remember { mutableStateOf("") }
    var preflightReport by remember { mutableStateOf<DirectCorePreflightReport?>(null) }
    var statusMessage by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var panel by remember { mutableStateOf(DirectCoreRulePage.OVERVIEW) }
    var showPresetPicker by remember { mutableStateOf(false) }
    var whitePresetText by remember { mutableStateOf<String?>(null) }
    var globalPresetText by remember { mutableStateOf<String?>(null) }
    var geoSiteStatus by remember { mutableStateOf(AndroidDirectCoreGeoSiteProvider.status()) }

    fun currentContent(): DirectCoreRuleContent = DirectCoreRuleContent(
        ruleText = ruleText,
        ruleSets = ruleSets,
        bindings = bindings,
        dnsUpstream = dnsUpstream.trim(),
        mtu = mtuText.trim().toIntOrNull() ?: -1,
        fakeIP = fakeIP,
        sniffing = sniffing,
        fragment = fragment,
        remoteDns = remoteDns.trim(),
        mux = mux,
    )

    fun snapshotForPreview(): DirectCoreRuleSnapshot = DirectCoreRuleSnapshot(
        version = 0L,
        ruleText = ruleText,
        ruleSets = ruleSets,
        bindings = bindings,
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
        val content = currentContent()
        val (result, validationReport) = withContext(Dispatchers.IO) {
            var capturedReport: DirectCorePreflightReport? = null
            val queued = repository.queuePending(content) { candidate ->
                val validation = DirectCoreRuleEngine.validateCandidate(
                    candidate,
                    AndroidDirectCoreNodeRepository,
                    AndroidDirectCoreInspector,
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
        when (result) {
            is DirectCoreRuleQueueResult.Accepted -> {
                state = result.state
                geositeRefs = result.snapshot.geositeRefs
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

    suspend fun applyPreset(name: String, queue: Boolean) {
        busy = true
        try {
            val preset = withContext(Dispatchers.IO) { DirectCorePresetRules.load(context, name) }
            val selectedGuid = bindings.firstOrNull { it.alias == "TEST_PROXY" }?.guid
                ?: bindings.firstOrNull { it.alias == DirectCorePresetRules.DEFAULT_ALIAS }?.guid
                ?: withContext(Dispatchers.IO) { MmkvManager.getSelectServer() }
            ruleText = preset.text
            ruleSets = preset.ruleSets
            bindings = if (selectedGuid.isNullOrBlank()) emptyList() else
                listOf(DirectCorePolicyBinding(DirectCorePresetRules.DEFAULT_ALIAS, selectedGuid))
            geositeRefs = emptyList()
            statusMessage = "已预置原 v2rayNG 规则"
            if (queue && bindings.isNotEmpty()) {
                val content = currentContent()
                val result = withContext(Dispatchers.IO) {
                    repository.queuePending(content) { candidate ->
                        DirectCoreRuleEngine.validateCandidate(
                            candidate, AndroidDirectCoreNodeRepository, AndroidDirectCoreInspector
                        )
                    }
                }
                state = when (result) {
                    is DirectCoreRuleQueueResult.Accepted -> {
                        geositeRefs = result.snapshot.geositeRefs
                        statusMessage = "预置规则已通过预检，待启动 v${result.snapshot.version}"
                        result.state
                    }
                    is DirectCoreRuleQueueResult.Rejected -> {
                        statusMessage = "预置规则已加载；预检失败：${result.validation.message}"
                        result.state
                    }
                    is DirectCoreRuleQueueResult.Failure -> {
                        statusMessage = result.message
                        result.state
                    }
                }
            }
        } catch (e: Exception) {
            statusMessage = "预置规则加载失败：${e.message ?: "数据无效"}"
        } finally {
            busy = false
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            runCatching { DirectCorePresetRules.load(context, DirectCorePresetRules.WHITE).text }.getOrNull() to
                runCatching { DirectCorePresetRules.load(context, DirectCorePresetRules.GLOBAL).text }.getOrNull()
        }.let { (white, global) ->
            whitePresetText = white
            globalPresetText = global
        }
        if (DirectCorePresetRules.isOldTestDraft(initialSnapshot)) {
            applyPreset(DirectCorePresetRules.WHITE, queue = true)
        }
    }

    fun describeNode(guid: String): String {
        val clean = guid.trim()
        if (clean.isEmpty()) return "未选择节点"
        return nodeChoices.firstOrNull { it.guid == clean }?.label ?: "节点缺失/已替换：$clean"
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
                title = panel.title,
                onBackClick = ::navigateBack,
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(pageScrollState)
                .padding(horizontal = EmeraldSpacing.lg, vertical = EmeraldSpacing.md),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (panel.showsOverview) {
            val modeLabel = when {
                whitePresetText?.trim() == ruleText.trim() -> "中国白名单"
                globalPresetText?.trim() == ruleText.trim() -> "全局代理"
                else -> "自定义分流"
            }
            val defaultLabel = bindings.firstOrNull { it.alias == DirectCorePresetRules.DEFAULT_ALIAS }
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
                    Text(modeLabel, style = MaterialTheme.typography.titleLarge, color = em.textPrimary)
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
                    title = "预置策略",
                    subtitle = modeLabel,
                    onClick = { if (!busy) showPresetPicker = true },
                )
                EmeraldCardDivider()
                SettingsMenuItem(
                    icon = painterResource(R.drawable.ic_source_code_24dp),
                    title = "核心选项",
                    subtitle = "Fake IP、嗅探、分片、多路复用",
                    onClick = { panel = DirectCoreRulePage.CORE },
                )
                EmeraldCardDivider()
                SettingsMenuItem(
                    icon = painterResource(R.drawable.ic_source_code_24dp),
                    title = "自定义规则与出口",
                    subtitle = "文本规则、出口、DNS 与 MTU",
                    onClick = { panel = DirectCoreRulePage.RULES },
                )
                EmeraldCardDivider()
                SettingsMenuItem(
                    icon = painterResource(R.drawable.ic_file_24dp),
                    title = "Geo 资源",
                    subtitle = geoSiteStatus.currentVersion ?: "内置数据可用",
                    onClick = { panel = DirectCoreRulePage.GEO },
                )
                EmeraldCardDivider()
                SettingsMenuItem(
                    icon = painterResource(R.drawable.ic_search_24dp),
                    title = "分流预览",
                    subtitle = "验证域名或 IP 的实际规则命中",
                    onClick = { panel = DirectCoreRulePage.PREVIEW },
                )
            }
            if (showPresetPicker) {
                SelectListDialog(
                    title = "选择预置策略",
                    options = listOf(DirectCorePresetRules.WHITE, DirectCorePresetRules.GLOBAL),
                    selectedOption = if (modeLabel == "中国白名单") DirectCorePresetRules.WHITE else if (modeLabel == "全局代理") DirectCorePresetRules.GLOBAL else null,
                    optionText = { if (it == DirectCorePresetRules.WHITE) "中国白名单" else "全局代理" },
                    onSelected = { name ->
                        showPresetPicker = false
                        scope.launch { applyPreset(name, queue = true) }
                    },
                    onDismiss = { showPresetPicker = false },
                    showRadio = true,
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
                    title = "Fake IP", summary = "代理域名开启时返回合成 IP，明确直连始终返回真实 IP",
                    checked = fakeIP, onCheckedChange = { fakeIP = it }, enabled = !busy,
                )
                EmeraldCardDivider()
                SettingsSwitchItem(
                    title = "域名嗅探", summary = "识别 TCP HTTP Host / TLS SNI，仅用于分流",
                    checked = sniffing, onCheckedChange = { sniffing = it }, enabled = !busy,
                )
                EmeraldCardDivider()
                SettingsSwitchItem(
                    title = "TLS 握手分片", summary = "首次 ClientHello 分段写入，不改变协议",
                    checked = fragment, onCheckedChange = { fragment = it }, enabled = !busy,
                )
                EmeraldCardDivider()
                SettingsSwitchItem(
                    title = "TCP 多路复用（MUX）", summary = "仅普通 VLESS 节点；Vision 不支持，不会改变其协议",
                    checked = mux, onCheckedChange = { mux = it }, enabled = !busy,
                )
            }
            if (!fakeIP) {
                OutlinedTextField(
                    value = remoteDns, onValueChange = { remoteDns = it },
                    label = { Text("代理 DNS（IP:端口）") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !busy,
                )
            }
            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
                onClick = { scope.launch { queueCurrentContent() } },
            ) { Text(if (busy) "正在验证…" else "保存并应用（下次连接）") }
            }
            if (panel == DirectCoreRulePage.RULES) {
            Text("规则文本（可直接粘贴 [Rule] / [filter_local] 或纯规则正文）", style = MaterialTheme.typography.titleSmall, color = em.textSecondary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        val pasted = try {
                            Utils.getClipboard(context)
                        } catch (_: RuntimeException) {
                            ""
                        }
                        if (pasted.isNotBlank()) ruleText = pasted
                    },
                ) { Text("粘贴剪贴板") }
                OutlinedButton(
                    enabled = !busy,
                    onClick = { ruleText = "" },
                ) { Text("清空") }
                OutlinedButton(
                    enabled = !busy,
                    onClick = { ruleText = DirectCoreLanRules.insert(ruleText) },
                ) { Text("插入局域网直连") }
            }
            Text(
                "局域网直连块包含 10/8、172.16/12、192.168/16、169.254/16、fc00::/7、fe80::/10（不含 CGNAT、广播、组播、公网）；仅匹配字面 IP/CIDR（no-resolve），不会解析或直连 .lan/.local/mDNS 域名，也不改变系统 DNS。精确 IP / REJECT 例外请放在该块之前（首条命中优先）。",
                style = MaterialTheme.typography.bodySmall,
                color = em.textSecondary,
            )
            Text(
                "GeoSite 写法：GEOSITE,google,DIRECT；属性选择保留 @，如 GEOSITE,google@cn,DIRECT 或 GEOSITE,google@!cn,DIRECT。未命中分类或未知属性会在预检/更新时明确拒绝。",
                style = MaterialTheme.typography.bodySmall,
                color = em.textSecondary,
            )
            DirectRuleField(
                value = ruleText,
                onValueChange = { ruleText = it },
                modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp),
                label = { Text("ruleText") },
                singleLine = false,
            )

            Text("DNS 上游（字面 IP[:端口]）与 MTU", style = MaterialTheme.typography.titleSmall, color = em.textSecondary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DirectRuleField(
                    value = dnsUpstream,
                    onValueChange = { dnsUpstream = it },
                    modifier = Modifier.weight(1f),
                    label = { Text("DNS 上游") },
                    singleLine = true,
                )
                DirectRuleField(
                    value = mtuText,
                    onValueChange = { mtuText = it },
                    modifier = Modifier.weight(0.5f),
                    label = { Text("MTU") },
                    singleLine = true,
                )
            }

            Text("本地集合（ID → 正文；不引用旧 Xray dat / RulesetItem）", style = MaterialTheme.typography.titleSmall, color = em.textSecondary)
            ruleSets.forEachIndexed { index, set ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(EmeraldRadii.card),
                    color = em.surface,
                    border = BorderStroke(1.dp, em.border),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            DirectRuleField(
                                value = set.id,
                                onValueChange = { newId ->
                                    ruleSets = ruleSets.toMutableList().also { it[index] = set.copy(id = newId) }
                                },
                                modifier = Modifier.weight(1f),
                                label = { Text("集合 ID（RULE-SET 引用名，如 geosite:google）") },
                                singleLine = true,
                            )
                            OutlinedButton(
                                onClick = {
                                    ruleSets = ruleSets.toMutableList().also {
                                        it[index] = set.copy(enabled = !set.enabled)
                                    }
                                },
                            ) { Text(if (set.enabled) "启用中" else "已停用") }
                            TextButton(onClick = {
                                ruleSets = ruleSets.toMutableList().also { it.removeAt(index) }
                            }) { Text("删除") }
                        }
                        if (set.id.startsWith("geoip:") && set.body.length > 4096) {
                            Text("预置 IP 分类数据：${set.body.lineSequence().count { it.isNotBlank() }} 条",
                                style = MaterialTheme.typography.bodySmall, color = em.textSecondary)
                        } else {
                        DirectRuleField(
                            value = set.body,
                            onValueChange = { newBody ->
                                ruleSets = ruleSets.toMutableList().also { it[index] = set.copy(body = newBody) }
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp),
                            label = { Text("集合正文（本地文本快照）") },
                            singleLine = false,
                        )
                        }
                    }
                }
            }
            OutlinedButton(
                enabled = !busy,
                onClick = {
                    ruleSets = ruleSets + DirectCoreRuleSet(
                        id = "set-${ruleSets.size + 1}",
                        body = "",
                        enabled = true,
                    )
                },
            ) { Text("添加本地集合") }

            Text("手动策略别名 → 节点稳定 GUID", style = MaterialTheme.typography.titleSmall, color = em.textSecondary)
            bindings.forEachIndexed { index, binding ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(EmeraldRadii.card),
                    color = em.surface,
                    border = BorderStroke(1.dp, em.border),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            DirectRuleField(
                                value = binding.alias,
                                onValueChange = { newAlias ->
                                    bindings = bindings.toMutableList().also { it[index] = binding.copy(alias = newAlias) }
                                },
                                modifier = Modifier.weight(1f),
                                label = { Text("策略别名（如 AI服务 / 流媒体 / 默认代理）") },
                                singleLine = true,
                            )
                            TextButton(onClick = {
                                bindings = bindings.toMutableList().also { it.removeAt(index) }
                            }) { Text("删除") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("节点：${describeNode(binding.guid)}", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = em.textPrimary)
                            OutlinedButton(
                                enabled = !busy,
                                onClick = {
                                    nodeChoices = loadNodeChoices()
                                    pickerBindingIndex = index
                                },
                            ) { Text("选择节点") }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        bindings = bindings + DirectCorePolicyBinding(alias = "", guid = "")
                    },
                ) { Text("添加策略绑定") }
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        nodeChoices = loadNodeChoices()
                    },
                ) { Text("刷新节点列表") }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            statusMessage = ""
                            val result = withContext(Dispatchers.IO) {
                                repository.saveDraft(currentContent())
                            }
                            busy = false
                            when (result) {
                                is DirectCoreRuleDraftResult.Success -> {
                                    state = result.state
                                    statusMessage = "草稿 v${result.snapshot.version} 已保存（不影响当前 VPN）。"
                                }
                                is DirectCoreRuleDraftResult.Failure -> {
                                    state = result.state
                                    statusMessage = result.message
                                }
                            }
                        }
                    },
                ) { Text("保存草稿") }
                Button(
                    enabled = !busy,
                    onClick = { scope.launch { queueCurrentContent() } },
                ) { Text("预检并设为待启用") }
            }

            preflightReport?.let { report ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(EmeraldRadii.card),
                    color = if (report.valid) em.primarySoft else em.dangerSoft,
                    border = BorderStroke(1.dp, em.border),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("预检状态：${report.status}", style = MaterialTheme.typography.bodyMedium, color = em.textPrimary)
                        if (report.error.isNotBlank()) {
                            Text("错误：${report.error}", style = MaterialTheme.typography.bodySmall, color = em.dangerText)
                        }
                        if (report.sourceId.isNotBlank() || report.topLine > 0 || report.setLine > 0) {
                            Text(
                                "位置：来源=${report.sourceId.ifBlank { "-" }} 顶行=${report.topLine} 集合行=${report.setLine}",
                                style = MaterialTheme.typography.bodySmall,
                                color = em.textPrimary,
                            )
                        }
                        if (report.pending) {
                            Text(
                                "节点域名待解析：预检未拨号/未解析；真实启动时将通过当前网络的 endpoint resolver 解析并做最终校验。",
                                style = MaterialTheme.typography.bodySmall,
                                color = em.warnText,
                            )
                        } else if (report.ready) {
                            Text("配置就绪（无待解析节点）。", style = MaterialTheme.typography.bodySmall, color = em.primaryText)
                        }
                        report.ruleText?.let { st ->
                            Text(
                                "顶层规则：有效 ${st.valid} 重复 ${st.duplicate} 忽略 ${st.ignored} 错误 ${st.errors}；FINAL 行=${report.finalLine}",
                                style = MaterialTheme.typography.bodySmall,
                                color = em.textSecondary,
                            )
                        }
                        report.ruleSets.forEach { (id, st) ->
                            Text(
                                "集合 $id：有效 ${st.valid} 重复 ${st.duplicate} 忽略 ${st.ignored} 错误 ${st.errors}",
                                style = MaterialTheme.typography.bodySmall,
                                color = em.textSecondary,
                            )
                        }
                    }
                }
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

            if (pickerBindingIndex >= 0) {
                SelectListDialog(
                    title = "选择节点（按稳定 GUID 绑定）",
                    options = nodeChoices,
                    selectedOption = bindings.getOrNull(pickerBindingIndex)?.let { binding ->
                        nodeChoices.firstOrNull { it.guid == binding.guid.trim() }
                    },
                    optionText = { it.label },
                    onSelected = { choice ->
                        val index = pickerBindingIndex
                        if (index in bindings.indices) {
                            bindings = bindings.toMutableList().also {
                                it[index] = it[index].copy(guid = choice.guid)
                            }
                        }
                        pickerBindingIndex = -1
                    },
                    onDismiss = { pickerBindingIndex = -1 },
                    showRadio = true,
                )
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
