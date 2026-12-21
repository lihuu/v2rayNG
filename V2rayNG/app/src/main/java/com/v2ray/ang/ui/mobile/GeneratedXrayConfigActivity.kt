package com.v2ray.ang.ui.mobile

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.JsonParser
import com.v2ray.ang.R
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.extension.toast
import com.v2ray.ang.extension.toastSuccess
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.EmeraldRadii
import com.v2ray.ang.ui.mobile.compose.EmeraldSpacing
import com.v2ray.ang.ui.mobile.compose.LocalEmeraldPalette
import com.v2ray.ang.ui.mobile.compose.NavigationBarsBottomPadding
import com.v2ray.ang.ui.mobile.compose.verticalScrollbar
import com.v2ray.ang.util.JsonDisplayRow
import com.v2ray.ang.util.JsonTokenKind
import com.v2ray.ang.util.JsonTreeNode
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.JsonViewerHelper
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Displays the exact final Xray JSON config generated for the currently selected node
 * with syntax highlighting, collapsible JSON sections, in-place editing, share, and
 * direct export to a `.json` file via the system file picker.
 */
class GeneratedXrayConfigActivity : BaseComponentActivity() {
    @Composable
    override fun ScreenContent() {
        GeneratedXrayConfigScreen(onBackClick = { finish() })
    }
}

private data class JsonSyntaxPalette(
    val key: Color,
    val string: Color,
    val number: Color,
    val keyword: Color,
    val punctuation: Color,
    val plain: Color,
)

@Composable
private fun rememberJsonSyntaxPalette(): JsonSyntaxPalette {
    val em = LocalEmeraldPalette.current
    val isDark = em.canvas.luminance() < 0.5f
    return remember(em, isDark) {
        if (isDark) {
            JsonSyntaxPalette(
                key = Color(0xFF34D399),
                string = Color(0xFFFBBF24),
                number = Color(0xFF60A5FA),
                keyword = Color(0xFFC084FC),
                punctuation = Color(0xFF889A92),
                plain = em.textPrimary,
            )
        } else {
            JsonSyntaxPalette(
                key = em.primaryText,
                string = Color(0xFFB45309),
                number = Color(0xFF1D4ED8),
                keyword = Color(0xFF7C3AED),
                punctuation = Color(0xFF64748B),
                plain = em.textPrimary,
            )
        }
    }
}

private fun highlightJson(text: String, palette: JsonSyntaxPalette): AnnotatedString {
    val tokens = JsonViewerHelper.tokenize(text)
    return buildAnnotatedString {
        append(text)
        for (token in tokens) {
            val style = when (token.kind) {
                JsonTokenKind.KEY -> SpanStyle(color = palette.key, fontWeight = FontWeight.SemiBold)
                JsonTokenKind.STRING -> SpanStyle(color = palette.string)
                JsonTokenKind.NUMBER -> SpanStyle(color = palette.number)
                JsonTokenKind.BOOLEAN, JsonTokenKind.NULL -> SpanStyle(color = palette.keyword, fontWeight = FontWeight.Medium)
                JsonTokenKind.PUNCTUATION -> SpanStyle(color = palette.punctuation)
                JsonTokenKind.TEXT -> SpanStyle(color = palette.plain)
            }
            addStyle(style, token.start, token.end)
        }
    }
}

private class JsonVisualTransformation(
    private val palette: JsonSyntaxPalette,
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        return TransformedText(highlightJson(text.text, palette), OffsetMapping.Identity)
    }
}

@Composable
private fun GeneratedXrayConfigScreen(onBackClick: () -> Unit) {
    val context = LocalContext.current
    val em = LocalEmeraldPalette.current
    val syntaxPalette = rememberJsonSyntaxPalette()
    val visualTransformation = remember(syntaxPalette) { JsonVisualTransformation(syntaxPalette) }
    val scope = rememberCoroutineScope()

    val treeListState = rememberLazyListState()
    val editScrollState = rememberScrollState()

    var reloadKey by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var nodeRemarks by remember { mutableStateOf("") }
    var jsonText by remember { mutableStateOf("") }
    var editFieldValue by remember { mutableStateOf(TextFieldValue("")) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(false) }
    var collapsedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }

    val saveFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val contentToSave = jsonText
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val out = context.contentResolver.openOutputStream(uri, "wt")
                        ?: error("无法写入目标文件")
                    out.use { it.write(contentToSave.toByteArray(Charsets.UTF_8)) }
                }
            }
            saved.onSuccess {
                context.toastSuccess("已保存 JSON 文件")
            }.onFailure { err ->
                context.toast("保存失败：${err.message.orEmpty().ifBlank { "未知错误" }}")
            }
        }
    }

    LaunchedEffect(reloadKey) {
        loading = true
        errorMessage = null
        editing = false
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
        editFieldValue = TextFieldValue(loaded.second)
        errorMessage = loaded.third
        val tree = withContext(Dispatchers.Default) { JsonViewerHelper.parseTree(loaded.second) }
        collapsedPaths = if (tree != null) JsonViewerHelper.collectTopLevelCollapsiblePaths(tree) else emptySet()
        loading = false
    }

    val jsonTree: JsonTreeNode? = remember(jsonText, editing) {
        if (editing) null else JsonViewerHelper.parseTree(jsonText)
    }
    val topLevelCollapsible = remember(jsonTree) {
        jsonTree?.let(JsonViewerHelper::collectTopLevelCollapsiblePaths).orEmpty()
    }
    val displayRows = remember(jsonTree, collapsedPaths) {
        jsonTree?.let { JsonViewerHelper.flattenTree(it, collapsedPaths) }.orEmpty()
    }
    val highlightedRawFallback = remember(jsonText, jsonTree, editing, syntaxPalette) {
        if (!editing && jsonTree == null && jsonText.isNotBlank()) {
            highlightJson(jsonText, syntaxPalette)
        } else null
    }
    val metaText = remember(nodeRemarks, jsonText) {
        val lines = if (jsonText.isEmpty()) 0 else jsonText.count { it == '\n' } + 1
        val sizeText = JsonViewerHelper.formatByteSize(jsonText.toByteArray(Charsets.UTF_8).size)
        "$nodeRemarks · $lines 行 · $sizeText"
    }

    val toggleEditMode: () -> Unit = {
        if (editing) {
            // Leaving edit mode: pretty-print if valid so the tree viewer stays clean.
            val formatted = runCatching {
                val parsed = JsonUtil.fromJson(jsonText, Any::class.java)
                if (parsed != null) JsonUtil.toJsonPretty(parsed) else null
            }.getOrNull()
            if (formatted != null) {
                jsonText = formatted
                editFieldValue = TextFieldValue(formatted)
                val tree = JsonViewerHelper.parseTree(formatted)
                if (tree != null && collapsedPaths.isEmpty()) {
                    collapsedPaths = JsonViewerHelper.collectTopLevelCollapsiblePaths(tree)
                }
            }
            editing = false
        } else {
            editFieldValue = TextFieldValue(jsonText)
            editing = true
        }
    }

    val saveJsonFile: () -> Unit = save@{
        if (jsonText.isBlank()) return@save
        val parseError = runCatching { JsonParser.parseString(jsonText) }.exceptionOrNull()
        if (parseError != null) {
            val detail = parseError.cause?.message?.takeIf { it.isNotBlank() } ?: parseError.message.orEmpty()
            context.toast(
                if (detail.isBlank()) context.getString(R.string.toast_malformed_json)
                else context.getString(R.string.toast_malformed_json_detail, detail)
            )
            return@save
        }
        saveFileLauncher.launch(JsonViewerHelper.buildExportFileName(nodeRemarks))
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
                                putExtra(Intent.EXTRA_SUBJECT, JsonViewerHelper.buildExportFileName(nodeRemarks))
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
            // Privacy notice
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(EmeraldRadii.cardSm),
                color = em.warnSoft,
            ) {
                Text(
                    text = "提示：下方是当前节点与「分流策略」合成后的完整 Xray 配置，可能包含服务器地址与 UUID / 密钥，分享或导出前请自行脱敏。",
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
                // Meta + fold toggle + edit toggle
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = metaText,
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = em.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (!editing && topLevelCollapsible.isNotEmpty()) {
                        val allTopCollapsed = topLevelCollapsible.all { it in collapsedPaths }
                        Spacer(modifier = Modifier.width(6.dp))
                        Surface(
                            shape = RoundedCornerShape(EmeraldRadii.pill),
                            color = em.inset,
                            modifier = Modifier.clickable {
                                collapsedPaths = if (allTopCollapsed) emptySet() else topLevelCollapsible
                            },
                        ) {
                            Text(
                                text = if (allTopCollapsed) "全部展开" else "折叠",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = em.textSecondary,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Surface(
                        shape = RoundedCornerShape(EmeraldRadii.pill),
                        color = if (editing) em.primaryPill else em.inset,
                        modifier = Modifier.clickable(onClick = toggleEditMode),
                    ) {
                        Text(
                            text = if (editing) "完成编辑" else "直接编辑",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (editing) em.primaryText else em.textPrimary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }

                // Malformed JSON warning when falling back to raw view
                if (!editing && jsonTree == null && jsonText.isNotBlank()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(EmeraldRadii.input),
                        color = em.dangerSoft,
                    ) {
                        Text(
                            text = "JSON 格式有误，已切换为高亮纯文本视图，请点击「直接编辑」修正。",
                            fontSize = 12.sp,
                            color = em.dangerText,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }

                // Syntax-highlighted foldable JSON viewer / highlighted editor
                Surface(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    shape = RoundedCornerShape(EmeraldRadii.card),
                    color = em.surface,
                    border = BorderStroke(1.dp, if (editing) em.primarySolid else em.border),
                ) {
                    if (editing) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScrollbar(editScrollState)
                                .verticalScroll(editScrollState)
                                .padding(14.dp),
                        ) {
                            BasicTextField(
                                value = editFieldValue,
                                onValueChange = { updated ->
                                    editFieldValue = updated
                                    jsonText = updated.text
                                },
                                visualTransformation = visualTransformation,
                                textStyle = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                    color = syntaxPalette.plain,
                                ),
                                cursorBrush = SolidColor(em.primarySolid),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    } else if (jsonTree != null) {
                        LazyColumn(
                            state = treeListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                        ) {
                            items(
                                items = displayRows,
                                key = { it.id },
                            ) { row ->
                                JsonTreeRow(
                                    row = row,
                                    palette = syntaxPalette,
                                    onToggle = { path ->
                                        collapsedPaths = if (path in collapsedPaths) {
                                            collapsedPaths - path
                                        } else {
                                            collapsedPaths + path
                                        }
                                    },
                                )
                            }
                        }
                    } else if (highlightedRawFallback != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScrollbar(editScrollState)
                                .verticalScroll(editScrollState)
                                .padding(14.dp),
                        ) {
                            Text(
                                text = highlightedRawFallback,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                            )
                        }
                    }
                }

                // Direct save to .json file
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .clickable(onClick = saveJsonFile),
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
                            text = "保存 JSON 文件",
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

@Composable
private fun JsonTreeRow(
    row: JsonDisplayRow,
    palette: JsonSyntaxPalette,
    onToggle: (String) -> Unit,
) {
    val em = LocalEmeraldPalette.current
    val indentDp = (row.depth * 14).dp
    val clickModifier = if (row.isCollapsible) {
        Modifier
            .fillMaxWidth()
            .clickable { onToggle(row.nodePath) }
    } else {
        Modifier.fillMaxWidth()
    }

    Row(
        modifier = clickModifier
            .padding(start = indentDp, end = 6.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.Top,
    ) {
        // Chevron gutter
        Box(
            modifier = Modifier
                .width(18.dp)
                .height(18.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (row.isCollapsible) {
                Icon(
                    painter = painterResource(R.drawable.ic_expand_more_24dp),
                    contentDescription = if (row.isCollapsed) "展开" else "折叠",
                    tint = em.textMuted,
                    modifier = Modifier
                        .size(16.dp)
                        .graphicsLayer {
                            rotationZ = if (row.isCollapsed) -90f else 0f
                        },
                )
            }
        }

        // Syntax-highlighted line content
        val lineText = remember(row, palette) {
            buildAnnotatedString {
                if (row.key != null) {
                    val keyStart = length
                    append(JsonUtil.toJson(row.key))
                    addStyle(
                        SpanStyle(color = palette.key, fontWeight = FontWeight.SemiBold),
                        keyStart,
                        length,
                    )
                    val colonStart = length
                    append(": ")
                    addStyle(SpanStyle(color = palette.punctuation), colonStart, length)
                }

                val valStart = length
                append(row.openingText)
                val valStyle = when {
                    row.isContainer -> SpanStyle(color = palette.punctuation)
                    row.primitiveKind == JsonTokenKind.STRING -> SpanStyle(color = palette.string)
                    row.primitiveKind == JsonTokenKind.NUMBER -> SpanStyle(color = palette.number)
                    row.primitiveKind == JsonTokenKind.BOOLEAN || row.primitiveKind == JsonTokenKind.NULL ->
                        SpanStyle(color = palette.keyword, fontWeight = FontWeight.Medium)
                    else -> SpanStyle(color = palette.punctuation)
                }
                addStyle(valStyle, valStart, length)

                if (!row.isCollapsed && row.closingText.isNotEmpty()) {
                    val closeStart = length
                    append(row.closingText)
                    addStyle(SpanStyle(color = palette.punctuation), closeStart, length)
                }
            }
        }

        if (row.isCollapsed && row.summary != null) {
            Text(
                text = lineText,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                softWrap = false,
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = row.summary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = em.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .background(em.inset, RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = row.closingText,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = palette.punctuation,
            )
        } else {
            Text(
                text = lineText,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
