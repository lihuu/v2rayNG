package com.v2ray.ang.ui.mobile.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.v2ray.ang.core.DomainRulePreviewer
import com.v2ray.ang.dto.entities.RulesetItem

/**
 * Interactive preview dialog answering: "If I visit this domain, which rule matches first and what outbound will it take?"
 */
@Composable
fun DomainPreviewDialog(
    rulesets: List<RulesetItem>,
    defaultOutboundLabel: String = "proxy",
    onDismiss: () -> Unit,
) {
    val em = LocalEmeraldPalette.current
    var input by remember { mutableStateOf("") }
    val preview = remember(input, rulesets, defaultOutboundLabel) {
        if (input.isBlank()) null
        else DomainRulePreviewer.preview(input, rulesets, defaultOutboundTag = defaultOutboundLabel)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = em.surface,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(
                text = "域名分流预览",
                color = em.textPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
            )
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "输入域名或网址，按当前已启用规则顺序预测首次命中与出口。",
                    color = em.textSecondary,
                    fontSize = 12.sp,
                )
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text("例如 api.openai.com", color = em.textMuted) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = em.inset,
                        unfocusedContainerColor = em.inset,
                        focusedBorderColor = em.primaryGlow,
                        unfocusedBorderColor = em.border,
                        focusedTextColor = em.textPrimary,
                        unfocusedTextColor = em.textPrimary,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (preview != null) {
                    Spacer(modifier = Modifier.height(12.dp))
                    val (badgeBg, badgeFg) = when (preview.predictedOutbound.lowercase()) {
                        "block" -> em.dangerSoft to em.dangerText
                        "direct" -> em.inset to em.textSecondary
                        else -> em.primaryPill to em.primaryText
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(em.inset)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = preview.normalizedDomain.ifEmpty { "无效域名" },
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                color = em.textPrimary,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = preview.predictedOutbound,
                                color = badgeFg,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(badgeBg)
                                    .padding(horizontal = 9.dp, vertical = 3.dp),
                            )
                        }
                        if (preview.matched) {
                            Text(
                                text = "命中第 #${preview.ruleIndex1Based} 条：${preview.ruleRemarks.orEmpty().ifBlank { "未命名规则" }}",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = em.textPrimary,
                            )
                            Text(
                                text = "匹配：${preview.matchedToken} (${preview.matchKind.name}) · 来源：${if (preview.ruleSource == "local") "手写规则" else "规则订阅"}",
                                fontSize = 12.sp,
                                color = em.textSecondary,
                            )
                        } else {
                            Text(
                                text = "未命中显式域名规则 → 回退默认代理出口",
                                fontSize = 13.sp,
                                color = em.textPrimary,
                            )
                        }
                        if (!preview.note.isNullOrBlank()) {
                            Text(
                                text = preview.note,
                                style = MaterialTheme.typography.bodySmall,
                                color = em.warnText,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = em.primaryText, fontWeight = FontWeight.Bold)
            }
        },
    )
}
