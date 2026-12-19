package com.v2ray.ang.ui.mobile

import android.content.Intent
import android.os.Bundle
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.v2ray.ang.R
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.toast
import com.v2ray.ang.extension.toastSuccess
import com.v2ray.ang.fmt.CustomFmt
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.EmeraldRadii
import com.v2ray.ang.ui.mobile.compose.EmeraldSpacing
import com.v2ray.ang.ui.mobile.compose.LocalEmeraldPalette
import com.v2ray.ang.ui.mobile.compose.NavigationBarsBottomPadding
import com.v2ray.ang.ui.mobile.compose.verticalScrollbar
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Displays the exact final Xray JSON config generated for the currently selected node,
 * with copy, share, in-place native editing, and "save as CUSTOM JSON node" (in protected local group).
 */
class GeneratedXrayConfigActivity : BaseComponentActivity() {
    @Composable
    override fun ScreenContent() {
        GeneratedXrayConfigScreen(onBackClick = { finish() })
    }
}

@Composable
private fun GeneratedXrayConfigScreen(onBackClick: () -> Unit) {
    val context = LocalContext.current
    val em = LocalEmeraldPalette.current
    val scrollState = rememberScrollState()

    var reloadKey by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var nodeRemarks by remember { mutableStateOf("") }
    var jsonText by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(false) }

    LaunchedEffect(reloadKey) {
        loading = true
        errorMessage = null
        val loaded = withContext(Dispatchers.IO) {
            val guid = MmkvManager.getSelectServer()
            if (guid.isNullOrBlank()) {
                return@withContext Triple("", "", "请先在「节点」页选择一个节点，再生成最终 Xray 配置。")
            }
            val remarks = MmkvManager.decodeServerConfig(guid)?.remarks.orEmpty().ifBlank { "未命名节点" }
            val result = CoreConfigManager.getV2rayConfig(context, guid)
            if (!result.status) {
                Triple(remarks, "", result.errorMessage.ifBlank { "生成配置失败" })
            } else {
                val pretty = runCatching {
                    val parsed = JsonUtil.fromJson(result.content, Any::class.java)
                    if (parsed != null) JsonUtil.toJsonPretty(parsed) ?: result.content else result.content
                }.getOrDefault(result.content)
                Triple(remarks, pretty, null)
            }
        }
        nodeRemarks = loaded.first
        jsonText = loaded.second
        errorMessage = loaded.third
        loading = false
    }

    val saveAsCustomNode: () -> Unit = save@{
        if (jsonText.isBlank()) return@save
        try {
            val parsed = CustomFmt.parse(jsonText)
            val newProfile = ProfileItem.create(EConfigType.CUSTOM).apply {
                remarks = "${nodeRemarks.ifBlank { "Xray" }} (JSON)"
                // Always save into protected local group so subscription updates never wipe it.
                subscriptionId = ""
                server = parsed.server
                serverPort = parsed.serverPort
                description = AngConfigManager.generateDescription(this)
            }
            val savedGuid = MmkvManager.encodeServerConfig("", newProfile)
            MmkvManager.encodeServerRaw(savedGuid, jsonText)
            context.toastSuccess("已另存为「本地」自定义 JSON 节点")
        } catch (e: Exception) {
            val detail = e.cause?.message?.takeIf { it.isNotBlank() } ?: e.message.orEmpty()
            context.toast(
                if (detail.isBlank()) context.getString(R.string.toast_malformed_json)
                else context.getString(R.string.toast_malformed_json_detail, detail)
            )
        }
    }

    val navBottom = NavigationBarsBottomPadding().calculateBottomPadding()
    Scaffold(
        containerColor = em.canvas,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = "最终 Xray 配置",
                onBackClick = onBackClick,
                isLoading = loading,
                actions = {
                    IconButton(onClick = { reloadKey++ }) {
                        Icon(painterResource(R.drawable.ic_refresh_24dp), contentDescription = "重新生成")
                    }
                    IconButton(
                        enabled = jsonText.isNotBlank(),
                        onClick = {
                            Utils.setClipboard(context, jsonText)
                            context.toastSuccess("已复制完整 Xray JSON")
                        },
                    ) {
                        Icon(painterResource(R.drawable.ic_copy), contentDescription = "复制")
                    }
                    IconButton(
                        enabled = jsonText.isNotBlank(),
                        onClick = {
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "xray-${nodeRemarks.ifBlank { "config" }}.json")
                                putExtra(Intent.EXTRA_TEXT, jsonText)
                            }
                            context.startActivity(Intent.createChooser(sendIntent, "分享 Xray 配置 JSON"))
                        },
                    ) {
                        Icon(painterResource(R.drawable.ic_share_24dp), contentDescription = "分享")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .padding(horizontal = EmeraldSpacing.lg, vertical = EmeraldSpacing.md)
                .padding(bottom = navBottom),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Privacy warning + summary bar
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(EmeraldRadii.cardSm),
                color = em.warnSoft,
            ) {
                Text(
                    text = "提示：下方是当前节点与「分流策略」合成后的完整 Xray 配置，可能包含服务器地址与 UUID / 密钥，分享前请自行脱敏。",
                    fontSize = 12.sp,
                    color = em.warnText,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }

            if (loading) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = em.primarySolid)
                }
            } else if (errorMessage != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(EmeraldRadii.card),
                    color = em.dangerSoft,
                ) {
                    Column(modifier = Modifier.padding(EmeraldSpacing.lg)) {
                        Text("无法生成 Xray 配置", style = MaterialTheme.typography.titleMedium, color = em.dangerText)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(errorMessage.orEmpty(), fontSize = 13.sp, color = em.textPrimary)
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
            } else {
                // Header meta + Edit/Read-only toggle
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "$nodeRemarks · ${jsonText.lines().size} 行 · ${jsonText.toByteArray().size} B",
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = em.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(EmeraldSpacing.sm))
                    Surface(
                        shape = RoundedCornerShape(EmeraldRadii.pill),
                        color = if (editing) em.primaryPill else em.inset,
                        modifier = Modifier.clickable { editing = !editing },
                    ) {
                        Text(
                            text = if (editing) "编辑中" else "直接编辑",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (editing) em.primaryText else em.textPrimary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }

                // JSON viewer / native editor card
                Surface(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    shape = RoundedCornerShape(EmeraldRadii.card),
                    color = em.surface,
                    border = BorderStroke(1.dp, if (editing) em.primarySolid else em.border),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScrollbar(scrollState)
                            .verticalScroll(scrollState)
                            .padding(14.dp),
                    ) {
                        if (editing) {
                            BasicTextField(
                                value = jsonText,
                                onValueChange = { jsonText = it },
                                textStyle = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                    color = em.textPrimary,
                                ),
                                cursorBrush = SolidColor(em.primarySolid),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            Text(
                                text = jsonText,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = em.textPrimary,
                            )
                        }
                    }
                }

                // Save as native CUSTOM JSON node button
                Surface(
                    modifier = Modifier.fillMaxWidth().height(46.dp).clickable(onClick = saveAsCustomNode),
                    shape = RoundedCornerShape(EmeraldRadii.pill),
                    color = em.primarySolid,
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_save_24dp),
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "另存为「本地」自定义 JSON 节点",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                        )
                    }
                }
            }
        }
    }
}
