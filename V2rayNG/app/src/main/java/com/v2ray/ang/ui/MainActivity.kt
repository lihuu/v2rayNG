package com.v2ray.ang.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.tabs.TabLayoutMediator
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.contracts.BaseAdapterListener
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.databinding.ActivityMainBinding
import com.v2ray.ang.databinding.ItemQrcodeBinding
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.PermissionType
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.extension.toast
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SubscriptionUpdater
import com.v2ray.ang.helper.SimpleItemTouchHelperCallback
import com.v2ray.ang.ui.widget.OrbitalConnectButtonView
import com.v2ray.ang.ui.widget.RegionBadgeHelper
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.QRCodeDecoder
import com.v2ray.ang.util.Utils
import com.v2ray.ang.viewmodel.MainViewModel
import com.v2ray.ang.viewmodel.SubscriptionsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : HelperBaseActivity() {
    private val binding by lazy {
        ActivityMainBinding.inflate(layoutInflater)
    }

    val mainViewModel: MainViewModel by viewModels()
    private val subsViewModel: SubscriptionsViewModel by viewModels()
    private lateinit var groupPagerAdapter: GroupPagerAdapter
    private lateinit var subsAdapter: SubSettingRecyclerAdapter
    private var tabMediator: TabLayoutMediator? = null
    private var subsTouchHelper: ItemTouchHelper? = null

    private var currentTabIndex = 0
    private var connectedStartElapsed = 0L
    private var timerJob: Job? = null
    private var lastRealLatencyText: String = ""

    private val shareSubMethods: Array<out String> by lazy {
        resources.getStringArray(R.array.share_sub_method)
    }

    private val requestVpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) {
            startV2Ray()
        } else {
            applyRunningState(isLoading = false, isRunning = mainViewModel.isRunning.value == true)
        }
    }

    private val requestActivityLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (SettingsChangeManager.consumeRestartService() && mainViewModel.isRunning.value == true) {
            restartV2Ray()
        }
        if (SettingsChangeManager.consumeSetupGroupTab()) {
            setupGroupTab()
        }
        refreshHomeSummary()
        refreshSubsTab()
        refreshSettingsTab()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)

        groupPagerAdapter = GroupPagerAdapter(this, emptyList())
        binding.viewPager.adapter = groupPagerAdapter
        binding.viewPager.isUserInputEnabled = true

        setupBottomNav()
        setupConnectTab()
        setupNodesTab()
        setupSubsTab()
        setupSettingsTab()

        setupGroupTab()
        setupViewModel()
        SubscriptionUpdater.sync()
        mainViewModel.reloadServerList()

        switchToTab(0)
        checkAndRequestPermission(PermissionType.POST_NOTIFICATIONS) {}
    }

    private fun setupBottomNav() {
        binding.navItemConnect.setOnClickListener { switchToTab(0) }
        binding.navItemNodes.setOnClickListener { switchToTab(1) }
        binding.navItemSubs.setOnClickListener { switchToTab(2) }
        binding.navItemSettings.setOnClickListener { switchToTab(3) }
    }

    private fun switchToTab(index: Int) {
        currentTabIndex = index
        binding.panelConnect.isVisible = index == 0
        binding.panelNodes.isVisible = index == 1
        binding.panelSubs.root.isVisible = index == 2
        binding.panelSettings.root.isVisible = index == 3

        val items = listOf(
            Triple(binding.navItemConnect, binding.navIconConnect, binding.navLabelConnect),
            Triple(binding.navItemNodes, binding.navIconNodes, binding.navLabelNodes),
            Triple(binding.navItemSubs, binding.navIconSubs, binding.navLabelSubs),
            Triple(binding.navItemSettings, binding.navIconSettings, binding.navLabelSettings)
        )
        val activeColor = ContextCompat.getColor(this, R.color.em_primary)
        val inactiveColor = ContextCompat.getColor(this, R.color.em_text_secondary)

        items.forEachIndexed { idx, (container, icon, label) ->
            val selected = idx == index
            if (selected) {
                container.setBackgroundResource(R.drawable.bg_nav_pill)
                icon.imageTintList = ColorStateList.valueOf(activeColor)
                label.setTextColor(activeColor)
                label.paint.isFakeBoldText = true
            } else {
                container.background = null
                icon.imageTintList = ColorStateList.valueOf(inactiveColor)
                label.setTextColor(inactiveColor)
                label.paint.isFakeBoldText = false
            }
            label.invalidate()
        }

        when (index) {
            0 -> refreshHomeSummary()
            1 -> refreshNodesHeader()
            2 -> refreshSubsTab()
            3 -> refreshSettingsTab()
        }
    }

    private fun setupConnectTab() {
        binding.btnOrbitalConnect.setOnClickListener { handleFabAction() }
        binding.layoutTest.setOnClickListener { handleLayoutTestClick() }
        binding.cardCurrentNode.setOnClickListener { switchToTab(1) }
        binding.btnHomeRoutingPill.setOnClickListener {
            requestActivityLauncher.launch(Intent(this, RoutingSettingActivity::class.java))
        }
        binding.btnHomeLogs.setOnClickListener {
            startActivity(Intent(this, LogcatActivity::class.java))
        }
        binding.btnQuickPerApp.setOnClickListener {
            requestActivityLauncher.launch(Intent(this, PerAppProxyActivity::class.java))
        }
        binding.btnQuickRouting.setOnClickListener {
            requestActivityLauncher.launch(Intent(this, RoutingSettingActivity::class.java))
        }
        binding.btnQuickPing.setOnClickListener {
            if (mainViewModel.isRunning.value == true) {
                handleLayoutTestClick()
            } else {
                toast(getString(R.string.connection_test_testing_count, mainViewModel.serversCache.count()))
                mainViewModel.testAllTcping()
            }
        }
    }

    private fun setupNodesTab() {
        binding.btnNodesSearch.setOnClickListener {
            val show = !binding.searchViewNodes.isVisible
            binding.searchViewNodes.isVisible = show
            if (!show) {
                binding.searchViewNodes.setQuery("", false)
                mainViewModel.filterConfig("")
            } else {
                binding.searchViewNodes.requestFocus()
            }
        }

        binding.searchViewNodes.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean = false
            override fun onQueryTextChange(newText: String?): Boolean {
                mainViewModel.filterConfig(newText.orEmpty())
                return false
            }
        })

        binding.btnNodesPing.setOnClickListener {
            toast(getString(R.string.connection_test_testing_count, mainViewModel.serversCache.count()))
            mainViewModel.testAllRealPing()
        }

        binding.btnNodesAdd.setOnClickListener { showAddConfigDialog() }
        binding.btnNodesMore.setOnClickListener { showNodesOverflowMenu(it) }
        binding.miniConnectBar.setOnClickListener { switchToTab(0) }
        binding.btnMiniToggle.setOnClickListener { handleFabAction() }
    }

    private fun setupSubsTab() {
        subsAdapter = SubSettingRecyclerAdapter(subsViewModel, object : BaseAdapterListener {
            override fun onEdit(guid: String, position: Int) {
                requestActivityLauncher.launch(Intent(this@MainActivity, SubEditActivity::class.java).putExtra("subId", guid))
            }

            override fun onRemove(guid: String, position: Int) {
                if (MmkvManager.decodeSettingsBool(AppConfig.PREF_CONFIRM_REMOVE)) {
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage(R.string.del_config_comfirm)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            subsViewModel.remove(guid)
                            refreshSubsTab()
                            setupGroupTab()
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                } else {
                    subsViewModel.remove(guid)
                    refreshSubsTab()
                    setupGroupTab()
                }
            }

            override fun onShare(url: String) {
                AlertDialog.Builder(this@MainActivity)
                    .setItems(shareSubMethods.asList().toTypedArray()) { _, i ->
                        try {
                            when (i) {
                                0 -> {
                                    val ivBinding = ItemQrcodeBinding.inflate(LayoutInflater.from(this@MainActivity))
                                    ivBinding.ivQcode.setImageBitmap(QRCodeDecoder.createQRCode(url))
                                    AlertDialog.Builder(this@MainActivity).setView(ivBinding.root).show()
                                }
                                1 -> Utils.setClipboard(this@MainActivity, url)
                            }
                        } catch (e: Exception) {
                            LogUtil.e(AppConfig.TAG, "Share subscription failed", e)
                        }
                    }.show()
            }

            override fun onRefreshData() {
                refreshSubsTab()
                setupGroupTab()
            }
        })

        binding.panelSubs.rvSubsTab.layoutManager = LinearLayoutManager(this)
        binding.panelSubs.rvSubsTab.adapter = subsAdapter
        subsTouchHelper = ItemTouchHelper(SimpleItemTouchHelperCallback(subsAdapter))
        subsTouchHelper?.attachToRecyclerView(binding.panelSubs.rvSubsTab)

        binding.panelSubs.btnSubsAdd.setOnClickListener {
            requestActivityLauncher.launch(Intent(this, SubEditActivity::class.java))
        }
        binding.panelSubs.btnSubsUpdateAll.setOnClickListener {
            importConfigViaSub()
        }
    }

    private fun setupSettingsTab() {
        val ps = binding.panelSettings
        ps.tvSettingsVersionPill.text = "v${BuildConfig.VERSION_NAME}"
        ps.bannerCoreStatus.setOnClickListener { startActivity(Intent(this, LogcatActivity::class.java)) }
        ps.rowSettingRouting.setOnClickListener { requestActivityLauncher.launch(Intent(this, RoutingSettingActivity::class.java)) }
        ps.rowSettingPerApp.setOnClickListener { requestActivityLauncher.launch(Intent(this, PerAppProxyActivity::class.java)) }
        ps.rowSettingDns.setOnClickListener { requestActivityLauncher.launch(Intent(this, SettingsActivity::class.java)) }
        ps.rowSettingCoreMode.setOnClickListener { requestActivityLauncher.launch(Intent(this, SettingsActivity::class.java)) }
        ps.rowSettingAdvanced.setOnClickListener { requestActivityLauncher.launch(Intent(this, SettingsActivity::class.java)) }
        ps.rowSettingTheme.setOnClickListener { requestActivityLauncher.launch(Intent(this, SettingsActivity::class.java)) }
        ps.rowSettingAssets.setOnClickListener { requestActivityLauncher.launch(Intent(this, UserAssetActivity::class.java)) }
        ps.rowSettingBackup.setOnClickListener { requestActivityLauncher.launch(Intent(this, BackupActivity::class.java)) }
        ps.rowSettingUpdate.setOnClickListener { startActivity(Intent(this, CheckUpdateActivity::class.java)) }
        ps.rowSettingAbout.setOnClickListener { startActivity(Intent(this, AboutActivity::class.java)) }

        ps.swSettingLanShare.setOnCheckedChangeListener { button, isChecked ->
            if (!button.isPressed) return@setOnCheckedChangeListener
            MmkvManager.encodeSettings(AppConfig.PREF_PROXY_SHARING, isChecked)
            if (mainViewModel.isRunning.value == true) restartV2Ray()
        }
        ps.swSettingShowSpeed.setOnCheckedChangeListener { button, isChecked ->
            if (!button.isPressed) return@setOnCheckedChangeListener
            MmkvManager.encodeSettings(AppConfig.PREF_SPEED_ENABLED, isChecked)
            if (mainViewModel.isRunning.value == true) restartV2Ray()
        }
        ps.swSettingDoubleCol.setOnCheckedChangeListener { button, isChecked ->
            if (!button.isPressed) return@setOnCheckedChangeListener
            MmkvManager.encodeSettings(AppConfig.PREF_DOUBLE_COLUMN_DISPLAY, isChecked)
            setupGroupTab()
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun refreshSubsTab() {
        subsViewModel.reload()
        val subs = subsViewModel.getAll()
        val totalNodes = MmkvManager.decodeAllServerList().size
        binding.panelSubs.tvSubsSummary.text = getString(R.string.em_subs_summary, subs.size, totalNodes)
        subsAdapter.notifyDataSetChanged()
    }

    private fun refreshSettingsTab() {
        val ps = binding.panelSettings
        val mode = MmkvManager.decodeSettingsString(AppConfig.PREF_MODE, AppConfig.VPN) ?: AppConfig.VPN
        ps.tvSettingModeValue.text = if (mode == AppConfig.VPN) {
            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_USE_HEV_TUNNEL, true)) "VPN · Hev" else "VPN"
        } else {
            mode
        }
        ps.swSettingLanShare.isChecked = MmkvManager.decodeSettingsBool(AppConfig.PREF_PROXY_SHARING, false)
        ps.swSettingShowSpeed.isChecked = MmkvManager.decodeSettingsBool(AppConfig.PREF_SPEED_ENABLED, false)
        ps.swSettingDoubleCol.isChecked = MmkvManager.decodeSettingsBool(AppConfig.PREF_DOUBLE_COLUMN_DISPLAY, false)
    }

    private fun refreshNodesHeader() {
        binding.tvNodesCount.text = getString(R.string.em_nodes_count_format, mainViewModel.serversCache.size)
        refreshMiniBar()
    }

    private fun refreshHomeSummary() {
        val selectedGuid = MmkvManager.getSelectServer()
        val profile = selectedGuid?.let { MmkvManager.decodeServerConfig(it) }
        val aff = selectedGuid?.let { MmkvManager.decodeServerAffiliationInfo(it) }
        val totalNodes = MmkvManager.decodeAllServerList().size

        binding.tvHomeMetricRight.text = totalNodes.toString()

        if (profile != null) {
            binding.tvCurrentNodeName.text = profile.remarks
            binding.tvCurrentNodeBadge.text = RegionBadgeHelper.extractBadge(profile.remarks)
            binding.tvCurrentNodeProtocol.text = profile.configType.name
            val desc = profile.description.nullIfBlank() ?: AngConfigManager.generateDescription(profile)
            binding.tvCurrentNodeSub.text = desc

            val delayMs = aff?.testDelayMillis ?: 0L
            when {
                delayMs > 0L -> {
                    binding.tvCurrentNodeLatency.text = "${delayMs} ms"
                    val colorRes = if (delayMs < 150L) R.color.em_primary else R.color.colorPingWarn
                    binding.tvCurrentNodeLatency.setTextColor(ContextCompat.getColor(this, colorRes))
                }
                delayMs < 0L -> {
                    binding.tvCurrentNodeLatency.text = getString(R.string.em_latency_timeout)
                    binding.tvCurrentNodeLatency.setTextColor(ContextCompat.getColor(this, R.color.colorPingRed))
                }
                else -> {
                    binding.tvCurrentNodeLatency.text = getString(R.string.em_latency_untested)
                    binding.tvCurrentNodeLatency.setTextColor(ContextCompat.getColor(this, R.color.em_text_muted))
                }
            }
        } else {
            binding.tvCurrentNodeName.text = getString(R.string.em_no_node_selected)
            binding.tvCurrentNodeBadge.text = "ND"
            binding.tvCurrentNodeProtocol.text = "—"
            binding.tvCurrentNodeSub.text = getString(R.string.em_tap_to_select_node)
            binding.tvCurrentNodeLatency.text = ""
        }

        val strategy = MmkvManager.decodeSettingsString(AppConfig.PREF_ROUTING_DOMAIN_STRATEGY)
        binding.tvHomeRoutingMode.text = strategy?.takeIf { it.isNotBlank() } ?: getString(R.string.em_routing_default)

        val isRunning = mainViewModel.isRunning.value == true
        val isVpn = SettingsManager.isVpnMode()
        val useHev = MmkvManager.decodeSettingsBool(AppConfig.PREF_USE_HEV_TUNNEL, true)
        binding.tvModeBadge.text = when {
            isRunning && isVpn && useHev -> getString(R.string.em_mode_active_vpn_hev)
            isRunning && isVpn -> getString(R.string.em_mode_active_vpn)
            isRunning -> getString(R.string.em_mode_proxy_only)
            isVpn -> getString(R.string.em_mode_ready_vpn)
            else -> getString(R.string.em_mode_proxy_only)
        }
        refreshMiniBar()
    }

    private fun refreshMiniBar() {
        val isRunning = mainViewModel.isRunning.value == true
        val selectedGuid = MmkvManager.getSelectServer()
        val profile = selectedGuid?.let { MmkvManager.decodeServerConfig(it) }
        val aff = selectedGuid?.let { MmkvManager.decodeServerAffiliationInfo(it) }

        val dotColor = ContextCompat.getColor(this, if (isRunning) R.color.em_primary else R.color.em_text_muted)
        binding.viewMiniDot.backgroundTintList = ColorStateList.valueOf(dotColor)

        val statusPrefix = getString(if (isRunning) R.string.em_mini_connected else R.string.em_mini_disconnected)
        val nodeName = profile?.remarks ?: getString(R.string.em_no_node_selected)
        val delayPart = if ((aff?.testDelayMillis ?: 0L) > 0L) " · ${aff?.testDelayMillis} ms" else ""
        binding.tvMiniStatus.text = "$statusPrefix · $nodeName$delayPart"

        if (isRunning) {
            binding.btnMiniToggle.setBackgroundResource(R.drawable.bg_circle_emerald)
            binding.btnMiniToggle.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.em_primary))
        } else {
            binding.btnMiniToggle.setBackgroundResource(R.drawable.bg_circle_neutral)
            binding.btnMiniToggle.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.em_text_secondary))
        }
    }

    private fun setupViewModel() {
        mainViewModel.updateTestResultAction.observe(this) { setTestState(it) }
        mainViewModel.isRunning.observe(this) { isRunning ->
            applyRunningState(false, isRunning)
        }
        mainViewModel.updateListAction.observe(this) {
            refreshNodesHeader()
            refreshHomeSummary()
        }
        mainViewModel.startListenBroadcast()
        mainViewModel.initAssets(assets)
    }

    private fun setupGroupTab() {
        val groups = mainViewModel.getSubscriptions(this)
        groupPagerAdapter.update(groups)

        tabMediator?.detach()
        tabMediator = TabLayoutMediator(binding.tabGroup, binding.viewPager) { tab, position ->
            groupPagerAdapter.groups.getOrNull(position)?.let {
                tab.text = it.remarks
                tab.tag = it.id
            }
        }.also { it.attach() }

        val targetIndex = groups.indexOfFirst { it.id == mainViewModel.subscriptionId }.takeIf { it >= 0 } ?: (groups.size - 1)
        if (targetIndex in groups.indices) {
            binding.viewPager.setCurrentItem(targetIndex, false)
        }
        binding.tabGroup.isVisible = groups.size > 1
    }

    private fun handleFabAction() {
        applyRunningState(isLoading = true, isRunning = false)

        if (mainViewModel.isRunning.value == true) {
            CoreServiceManager.stopVService(this)
        } else if (SettingsManager.isVpnMode()) {
            val intent = VpnService.prepare(this)
            if (intent == null) {
                startV2Ray()
            } else {
                requestVpnPermission.launch(intent)
            }
        } else {
            startV2Ray()
        }
    }

    private fun handleLayoutTestClick() {
        if (mainViewModel.isRunning.value == true) {
            setTestState(getString(R.string.connection_test_testing))
            mainViewModel.testCurrentServerRealPing()
        }
    }

    private fun startV2Ray() {
        if (MmkvManager.getSelectServer().isNullOrEmpty()) {
            toast(R.string.title_file_chooser)
            applyRunningState(isLoading = false, isRunning = false)
            switchToTab(1)
            return
        }
        CoreServiceManager.startVService(this)
    }

    fun restartV2Ray() {
        if (mainViewModel.isRunning.value == true) {
            CoreServiceManager.stopVService(this)
        }
        lifecycleScope.launch {
            delay(500)
            startV2Ray()
        }
    }

    private fun setTestState(content: String?) {
        val text = content.orEmpty()
        binding.tvTestState.text = text
        if (text.contains("ms", ignoreCase = true)) {
            val msMatch = Regex("\\d+\\s*ms").find(text)?.value
            if (msMatch != null) {
                lastRealLatencyText = msMatch
                binding.tvHomeMetricLeft.text = msMatch
            }
        }
    }

    private fun applyRunningState(isLoading: Boolean, isRunning: Boolean) {
        if (isLoading) {
            binding.btnOrbitalConnect.setState(OrbitalConnectButtonView.State.CONNECTING)
            binding.tvConnectState.text = getString(R.string.em_state_connecting)
            return
        }

        val activeColor = ContextCompat.getColor(this, R.color.em_primary)
        val mutedColor = ContextCompat.getColor(this, R.color.em_text_muted)

        if (isRunning) {
            binding.btnOrbitalConnect.setState(OrbitalConnectButtonView.State.CONNECTED)
            binding.tvConnectState.text = getString(R.string.em_state_connected)
            binding.viewTopStatusDot.backgroundTintList = ColorStateList.valueOf(activeColor)
            binding.viewModeDot.backgroundTintList = ColorStateList.valueOf(activeColor)
            binding.layoutModePill.setBackgroundResource(R.drawable.bg_pill_emerald)
            binding.tvModeBadge.setTextColor(activeColor)
            setTestState(getString(R.string.connection_connected))
            binding.layoutTest.isFocusable = true
            startSessionTimer()
        } else {
            stopSessionTimer()
            binding.btnOrbitalConnect.setState(OrbitalConnectButtonView.State.IDLE)
            binding.tvConnectState.text = getString(R.string.em_state_disconnected)
            binding.tvConnectMeta.text = getString(R.string.em_standby_hint)
            binding.viewTopStatusDot.backgroundTintList = ColorStateList.valueOf(mutedColor)
            binding.viewModeDot.backgroundTintList = ColorStateList.valueOf(mutedColor)
            binding.layoutModePill.setBackgroundResource(R.drawable.bg_pill_neutral)
            binding.tvModeBadge.setTextColor(ContextCompat.getColor(this, R.color.em_text_secondary))
            setTestState(getString(R.string.connection_not_connected))
            binding.tvHomeMetricLeft.text = lastRealLatencyText.ifEmpty { getString(R.string.em_tap_to_test) }
            binding.layoutTest.isFocusable = false
        }
        refreshHomeSummary()
    }

    private fun startSessionTimer() {
        if (connectedStartElapsed == 0L) {
            connectedStartElapsed = SystemClock.elapsedRealtime()
        }
        timerJob?.cancel()
        timerJob = lifecycleScope.launch {
            while (isActive) {
                val secs = ((SystemClock.elapsedRealtime() - connectedStartElapsed) / 1000L).coerceAtLeast(0L)
                val h = secs / 3600L
                val m = (secs % 3600L) / 60L
                val s = secs % 60L
                val timerText = String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
                val latencyPart = if (lastRealLatencyText.isNotEmpty()) " · $lastRealLatencyText" else ""
                binding.tvConnectMeta.text = "$timerText$latencyPart"
                delay(1000L)
            }
        }
    }

    private fun stopSessionTimer() {
        timerJob?.cancel()
        timerJob = null
        connectedStartElapsed = 0L
    }

    override fun onResume() {
        super.onResume()
        refreshHomeSummary()
        if (currentTabIndex == 2) refreshSubsTab()
        if (currentTabIndex == 3) refreshSettingsTab()
    }

    private fun showAddConfigDialog() {
        val options = arrayOf(
            getString(R.string.menu_item_import_config_qrcode),
            getString(R.string.menu_item_import_config_clipboard),
            getString(R.string.menu_item_import_config_local),
            getString(R.string.menu_item_import_config_manually_vless),
            getString(R.string.menu_item_import_config_manually_vmess),
            getString(R.string.menu_item_import_config_manually_trojan),
            getString(R.string.menu_item_import_config_manually_ss),
            getString(R.string.menu_item_import_config_manually_hysteria2),
            getString(R.string.menu_item_import_config_manually_wireguard),
            getString(R.string.menu_item_import_config_manually_socks),
            getString(R.string.menu_item_import_config_manually_http),
            getString(R.string.menu_item_import_config_policy_group),
            getString(R.string.menu_item_import_config_proxy_chain)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_item_add_config)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> importQRcode()
                    1 -> importClipboard()
                    2 -> importConfigLocal()
                    3 -> importManually(EConfigType.VLESS.value)
                    4 -> importManually(EConfigType.VMESS.value)
                    5 -> importManually(EConfigType.TROJAN.value)
                    6 -> importManually(EConfigType.SHADOWSOCKS.value)
                    7 -> importManually(EConfigType.HYSTERIA2.value)
                    8 -> importManually(EConfigType.WIREGUARD.value)
                    9 -> importManually(EConfigType.SOCKS.value)
                    10 -> importManually(EConfigType.HTTP.value)
                    11 -> importManually(EConfigType.POLICYGROUP.value)
                    12 -> importManually(EConfigType.PROXYCHAIN.value)
                }
            }.show()
    }

    private fun showNodesOverflowMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, R.string.title_ping_all_server)
            menu.add(0, 2, 1, R.string.title_real_ping_all_server)
            menu.add(0, 3, 2, R.string.title_sort_by_test_results)
            menu.add(0, 4, 3, R.string.title_locate_selected_config)
            menu.add(0, 5, 4, R.string.title_sub_update)
            menu.add(0, 6, 5, R.string.title_service_restart)
            menu.add(0, 7, 6, R.string.title_export_all)
            menu.add(0, 8, 7, R.string.title_del_duplicate_config)
            menu.add(0, 9, 8, R.string.title_del_invalid_config)
            menu.add(0, 10, 9, R.string.title_del_all_config)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> {
                        toast(getString(R.string.connection_test_testing_count, mainViewModel.serversCache.count()))
                        mainViewModel.testAllTcping()
                    }
                    2 -> {
                        toast(getString(R.string.connection_test_testing_count, mainViewModel.serversCache.count()))
                        mainViewModel.testAllRealPing()
                    }
                    3 -> sortByTestResults()
                    4 -> locateSelectedServer()
                    5 -> importConfigViaSub()
                    6 -> restartV2Ray()
                    7 -> exportAll()
                    8 -> delDuplicateConfig()
                    9 -> delInvalidConfig()
                    10 -> delAllConfig()
                }
                true
            }
            show()
        }
    }

    private fun importManually(createConfigType: Int) {
        val intent = when (createConfigType) {
            EConfigType.POLICYGROUP.value -> Intent(this, ServerGroupActivity::class.java)
                .putExtra("subscriptionId", mainViewModel.subscriptionId)
            EConfigType.PROXYCHAIN.value -> Intent(this, ServerProxyChainActivity::class.java)
                .putExtra("subscriptionId", mainViewModel.subscriptionId)
            else -> Intent(this, ServerActivity::class.java)
                .putExtra("createConfigType", createConfigType)
                .putExtra("subscriptionId", mainViewModel.subscriptionId)
        }
        requestActivityLauncher.launch(intent)
    }

    private fun importQRcode(): Boolean {
        launchQRCodeScanner { scanResult ->
            if (scanResult != null) {
                importBatchConfig(scanResult)
            }
        }
        return true
    }

    private fun importClipboard(): Boolean {
        return try {
            val clipboard = Utils.getClipboard(this)
            importBatchConfig(clipboard)
            true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to import config from clipboard", e)
            false
        }
    }

    private fun importBatchConfig(server: String?) {
        showLoading()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val (count, countSub) = AngConfigManager.importBatchConfig(server, mainViewModel.subscriptionId, true)
                delay(500L)
                withContext(Dispatchers.Main) {
                    when {
                        count > 0 -> {
                            toast(getString(R.string.title_import_config_count, count))
                            mainViewModel.reloadServerList()
                        }
                        countSub > 0 -> {
                            setupGroupTab()
                            refreshSubsTab()
                        }
                        else -> toastError(R.string.toast_failure)
                    }
                    hideLoading()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    toastError(R.string.toast_failure)
                    hideLoading()
                }
                LogUtil.e(AppConfig.TAG, "Failed to import batch config", e)
            }
        }
    }

    private fun importConfigLocal(): Boolean {
        return try {
            showFileChooser()
            true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to import config from local file", e)
            false
        }
    }

    fun importConfigViaSub(): Boolean {
        showLoading()
        lifecycleScope.launch(Dispatchers.IO) {
            val result = mainViewModel.updateConfigViaSubAll()
            delay(500L)
            launch(Dispatchers.Main) {
                if (result.successCount + result.failureCount + result.skipCount == 0) {
                    toast(R.string.title_update_subscription_no_subscription)
                } else if (result.successCount > 0 && result.failureCount + result.skipCount == 0) {
                    toast(getString(R.string.title_update_config_count, result.configCount))
                } else {
                    toast(
                        getString(
                            R.string.title_update_subscription_result,
                            result.configCount, result.successCount, result.failureCount, result.skipCount
                        )
                    )
                }
                if (result.configCount > 0) {
                    mainViewModel.reloadServerList()
                }
                refreshSubsTab()
                hideLoading()
            }
        }
        return true
    }

    private fun exportAll() {
        showLoading()
        lifecycleScope.launch(Dispatchers.IO) {
            val ret = mainViewModel.exportAllServer()
            launch(Dispatchers.Main) {
                if (ret > 0) toast(getString(R.string.title_export_config_count, ret))
                else toastError(R.string.toast_failure)
                hideLoading()
            }
        }
    }

    private fun delAllConfig() {
        AlertDialog.Builder(this).setMessage(R.string.del_config_comfirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                showLoading()
                lifecycleScope.launch(Dispatchers.IO) {
                    val ret = mainViewModel.removeAllServer()
                    launch(Dispatchers.Main) {
                        mainViewModel.reloadServerList()
                        toast(getString(R.string.title_del_config_count, ret))
                        hideLoading()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun delDuplicateConfig() {
        AlertDialog.Builder(this).setMessage(R.string.del_config_comfirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                showLoading()
                lifecycleScope.launch(Dispatchers.IO) {
                    val ret = mainViewModel.removeDuplicateServer()
                    launch(Dispatchers.Main) {
                        mainViewModel.reloadServerList()
                        toast(getString(R.string.title_del_duplicate_config_count, ret))
                        hideLoading()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun delInvalidConfig() {
        AlertDialog.Builder(this).setMessage(R.string.del_invalid_config_comfirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                showLoading()
                lifecycleScope.launch(Dispatchers.IO) {
                    val ret = mainViewModel.removeInvalidServer()
                    launch(Dispatchers.Main) {
                        mainViewModel.reloadServerList()
                        toast(getString(R.string.title_del_config_count, ret))
                        hideLoading()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun sortByTestResults() {
        showLoading()
        lifecycleScope.launch(Dispatchers.IO) {
            mainViewModel.sortByTestResults()
            launch(Dispatchers.Main) {
                mainViewModel.reloadServerList()
                hideLoading()
            }
        }
    }

    private fun showFileChooser() {
        launchFileChooser { uri ->
            if (uri != null) readContentFromUri(uri)
        }
    }

    private fun readContentFromUri(uri: Uri) {
        try {
            contentResolver.openInputStream(uri).use { input ->
                importBatchConfig(input?.bufferedReader()?.readText())
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to read content from URI", e)
        }
    }

    private fun locateSelectedServer() {
        val targetSubscriptionId = mainViewModel.findSubscriptionIdBySelect()
        if (targetSubscriptionId.isNullOrEmpty()) {
            toast(R.string.title_file_chooser)
            return
        }
        val targetGroupIndex = groupPagerAdapter.groups.indexOfFirst { it.id == targetSubscriptionId }
        if (targetGroupIndex < 0) {
            toast(R.string.toast_server_not_found_in_group)
            return
        }
        if (binding.viewPager.currentItem != targetGroupIndex) {
            binding.viewPager.setCurrentItem(targetGroupIndex, true)
            binding.viewPager.postDelayed({ scrollToSelectedServer(targetGroupIndex) }, 600)
        } else {
            scrollToSelectedServer(targetGroupIndex)
        }
    }

    private fun scrollToSelectedServer(groupIndex: Int) {
        val itemId = groupPagerAdapter.getItemId(groupIndex)
        val fragment = supportFragmentManager.findFragmentByTag("f$itemId") as? GroupServerFragment
        if (fragment?.isAdded == true && fragment.view != null) {
            fragment.scrollToSelectedServer()
        } else {
            toast(R.string.toast_fragment_not_available)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            if (currentTabIndex != 0) {
                switchToTab(0)
                return true
            }
            moveTaskToBack(false)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    fun onNodeSelectionChanged() {
        refreshHomeSummary()
        refreshMiniBar()
    }

    override fun onDestroy() {
        stopSessionTimer()
        tabMediator?.detach()
        super.onDestroy()
    }
}
