package com.v2ray.ang.ui.mobile

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.WifiGuardPolicy
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.service.WifiGuardService
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.EmeraldRadii
import com.v2ray.ang.ui.mobile.compose.EmeraldSpacing
import com.v2ray.ang.ui.mobile.compose.LocalEmeraldPalette
import com.v2ray.ang.ui.mobile.compose.NavigationBarsBottomPadding
import com.v2ray.ang.ui.mobile.compose.emeraldSwitchColors

class WifiGuardActivity : BaseComponentActivity() {
    @Composable
    override fun ScreenContent() {
        WifiGuardScreen(onBackClick = { finish() })
    }
}

@Composable
private fun WifiGuardScreen(onBackClick: () -> Unit) {
    val context = LocalContext.current
    val em = LocalEmeraldPalette.current
    val guardState by WifiGuardService.uiState.collectAsStateWithLifecycle()

    var enabled by remember { mutableStateOf(WifiGuardService.isEnabled()) }
    var ssids by remember { mutableStateOf(WifiGuardService.getConfiguredSsids().toList()) }
    var inputSsid by remember { mutableStateOf("") }
    var permRefreshKey by remember { mutableStateOf(0) }

    val hasFine = remember(permRefreshKey) { WifiGuardService.hasFineLocationPermission(context) }
    val hasBg = remember(permRefreshKey) { WifiGuardService.hasBackgroundLocationPermission(context) }
    val wifiInfo = remember(permRefreshKey, guardState.currentSsid) {
        WifiGuardService.readCurrentWifiSsid(context)
    }

    val saveSsids: (List<String>) -> Unit = { next ->
        val normalized = next.mapNotNull { WifiGuardPolicy.normalizeSsid(it) }.distinct()
        ssids = normalized
        MmkvManager.encodeSettings(AppConfig.PREF_WIFI_PAUSE_SSIDS, WifiGuardPolicy.formatSsidList(normalized))
        WifiGuardService.reevaluateIfArmed(context)
    }

    val bgPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { permRefreshKey++ }

    val finePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permRefreshKey++
        if (WifiGuardService.hasFineLocationPermission(context) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            !WifiGuardService.hasBackgroundLocationPermission(context)
        ) {
            bgPermissionLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
        WifiGuardService.reevaluateIfArmed(context)
    }

    Scaffold(
        containerColor = em.canvas,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(title = "Wi-Fi 自动暂停", onBackClick = onBackClick)
        },
    ) { innerPadding ->
        val navBottom = NavigationBarsBottomPadding().calculateBottomPadding()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(start = EmeraldSpacing.lg, end = EmeraldSpacing.lg, top = EmeraldSpacing.md, bottom = navBottom + EmeraldSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(EmeraldSpacing.md),
        ) {
            // 1. Main toggle card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(EmeraldRadii.card),
                color = em.surface,
                border = BorderStroke(1.dp, em.border),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = EmeraldSpacing.lg, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier.size(36.dp).clip(RoundedCornerShape(EmeraldRadii.tile)).background(em.inset),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(R.drawable.ic_wifi_guard_24dp), null, tint = em.textSecondary, modifier = Modifier.size(20.dp))
                    }
                    Spacer(modifier = Modifier.width(EmeraldSpacing.md))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("启用 Wi-Fi 自动暂停", style = MaterialTheme.typography.titleMedium, color = em.textPrimary)
                        Spacer(modifier = Modifier.height(2.dp))
                        Text("连上指定 Wi-Fi 时暂停 VPN 内核省电，离开自动恢复", fontSize = 12.sp, color = em.textSecondary)
                    }
                    Spacer(modifier = Modifier.width(EmeraldSpacing.sm))
                    Switch(
                        checked = enabled,
                        onCheckedChange = { checked ->
                            enabled = checked
                            MmkvManager.encodeSettings(AppConfig.PREF_WIFI_PAUSE_ENABLED, checked)
                            WifiGuardService.reevaluateIfArmed(context)
                        },
                        colors = emeraldSwitchColors(),
                    )
                }
            }

            // 2. Permission status card
            val permOk = hasFine && hasBg
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(EmeraldRadii.card),
                color = if (permOk) em.primarySoft else em.warnSoft,
            ) {
                Column(modifier = Modifier.padding(EmeraldSpacing.lg)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = when {
                                permOk -> "位置权限已就绪"
                                hasFine && !hasBg -> "需要「始终允许」位置权限"
                                else -> "需要精确位置权限"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = if (permOk) em.primaryText else em.warnText,
                            modifier = Modifier.weight(1f),
                        )
                        if (!permOk) {
                            Surface(
                                shape = RoundedCornerShape(EmeraldRadii.pill),
                                color = em.surface,
                                modifier = Modifier.clickable {
                                    if (!hasFine) {
                                        finePermissionLauncher.launch(
                                            arrayOf(
                                                Manifest.permission.ACCESS_FINE_LOCATION,
                                                Manifest.permission.ACCESS_COARSE_LOCATION,
                                            )
                                        )
                                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                            data = Uri.fromParts("package", context.packageName, null)
                                        }
                                        context.startActivity(intent)
                                    }
                                },
                            ) {
                                Text(
                                    text = if (!hasFine) "去授权" else "打开设置",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = em.warnText,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Android 系统把 Wi-Fi 名称归为位置隐私。本应用不开 GPS、不上传任何位置，仅在系统切网回调里核对 SSID；无权限时保持当前代理状态不误关。",
                        fontSize = 12.sp,
                        color = em.textSecondary,
                    )
                }
            }

            // 3. Current Wi-Fi quick add
            val (isWifi, currentSsid) = wifiInfo
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(EmeraldRadii.card),
                color = em.surface,
                border = BorderStroke(1.dp, em.border),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(EmeraldSpacing.lg),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("当前 Wi-Fi", fontSize = 12.sp, color = em.textSecondary)
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = when {
                                !isWifi -> "未连接 Wi-Fi"
                                !currentSsid.isNullOrBlank() -> currentSsid
                                else -> "已连接（需位置权限读取名称）"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = em.textPrimary,
                        )
                    }
                    if (!currentSsid.isNullOrBlank() && currentSsid !in ssids) {
                        Spacer(modifier = Modifier.width(EmeraldSpacing.sm))
                        Surface(
                            shape = RoundedCornerShape(EmeraldRadii.pill),
                            color = em.primaryPill,
                            modifier = Modifier.clickable { saveSsids(ssids + currentSsid) },
                        ) {
                            Text(
                                text = "+ 加入列表",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = em.primaryText,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
            }

            // 4. Trusted SSID list & manual add
            Text(
                text = "触发暂停的 Wi-Fi 列表（${ssids.size}）",
                style = MaterialTheme.typography.titleSmall,
                color = em.textSecondary,
                modifier = Modifier.padding(start = EmeraldSpacing.xs, top = EmeraldSpacing.xs),
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(EmeraldRadii.card),
                color = em.surface,
                border = BorderStroke(1.dp, em.border),
            ) {
                Column(modifier = Modifier.padding(EmeraldSpacing.lg)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = inputSsid,
                            onValueChange = { inputSsid = it },
                            placeholder = { Text("输入 Wi-Fi 名称（区分大小写）", color = em.textMuted, fontSize = 13.sp) },
                            singleLine = true,
                            shape = RoundedCornerShape(EmeraldRadii.input),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = em.inset,
                                unfocusedContainerColor = em.inset,
                                focusedBorderColor = em.primarySolid,
                                unfocusedBorderColor = em.border,
                                focusedTextColor = em.textPrimary,
                                unfocusedTextColor = em.textPrimary,
                            ),
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(EmeraldSpacing.sm))
                        Surface(
                            shape = RoundedCornerShape(EmeraldRadii.pill),
                            color = em.primarySolid,
                            modifier = Modifier.height(48.dp).clickable {
                                val normalized = WifiGuardPolicy.normalizeSsid(inputSsid)
                                if (normalized != null) {
                                    saveSsids(ssids + normalized)
                                    inputSsid = ""
                                }
                            },
                        ) {
                            Box(modifier = Modifier.padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                                Text("添加", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.White)
                            }
                        }
                    }

                    if (ssids.isEmpty()) {
                        Spacer(modifier = Modifier.height(EmeraldSpacing.md))
                        Text(
                            text = "尚未添加任何 Wi-Fi。添加后，在首页启动代理即可自动守护。",
                            fontSize = 12.sp,
                            color = em.textSecondary,
                        )
                    } else {
                        Spacer(modifier = Modifier.height(EmeraldSpacing.sm))
                        ssids.forEachIndexed { idx, name ->
                            if (idx > 0) HorizontalDivider(color = em.divider)
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_wifi_guard_24dp),
                                    contentDescription = null,
                                    tint = em.textSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(name, style = MaterialTheme.typography.bodyLarge, color = em.textPrimary, modifier = Modifier.weight(1f))
                                IconButton(
                                    onClick = { saveSsids(ssids.filterNot { it == name }) },
                                    modifier = Modifier.size(34.dp),
                                ) {
                                    Icon(
                                        painterResource(R.drawable.ic_delete_24dp),
                                        contentDescription = "删除",
                                        tint = em.textMuted,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 5. Explanation card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(EmeraldRadii.card),
                color = em.inset,
            ) {
                Text(
                    text = "工作方式（方案 A）：连上列表中的 Wi-Fi 时，彻底暂停 VPN / Xray 内核以省电并避免与家庭网关冲突，通知栏与首页保持「已待命」状态；离开该 Wi-Fi（切 5G 或其他 Wi-Fi）后 1.5 秒自动恢复。在首页或通知栏手动点击「停止」会彻底退出守护。",
                    fontSize = 12.sp,
                    color = em.textSecondary,
                    modifier = Modifier.padding(EmeraldSpacing.lg),
                )
            }
        }
    }
}
