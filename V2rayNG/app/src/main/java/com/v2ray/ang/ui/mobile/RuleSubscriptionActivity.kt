package com.v2ray.ang.ui.mobile

import android.content.Intent
import android.os.Bundle
import androidx.activity.viewModels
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.RuleSubscriptionItem
import com.v2ray.ang.handler.RuleSubscriptionManager
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.EmeraldRadii
import com.v2ray.ang.ui.mobile.compose.EmeraldSpacing
import com.v2ray.ang.ui.mobile.compose.LocalEmeraldPalette
import com.v2ray.ang.ui.mobile.compose.NavigationBarsBottomPadding
import com.v2ray.ang.ui.mobile.compose.verticalScrollbar
import com.v2ray.ang.vm.RuleSubscriptionListUiState
import com.v2ray.ang.vm.RuleSubscriptionListViewModel

class RuleSubscriptionActivity : BaseComponentActivity() {
    private val viewModel: RuleSubscriptionListViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onResume() {
        super.onResume()
        viewModel.reload()
    }

    @Composable
    override fun ScreenContent() {
        val state by viewModel.state.collectAsStateWithLifecycle()
        RuleSubscriptionScreen(
            state = state,
            onBackClick = { finish() },
            onAddClick = { openEditor("") },
            onEdit = { id -> openEditor(id) },
            onRefresh = { id -> viewModel.refresh(id) },
        )
    }

    private fun openEditor(id: String) {
        startActivity(
            Intent(this, RuleSubscriptionEditActivity::class.java)
                .putExtra("subscriptionId", id)
        )
    }
}

@Composable
fun RuleSubscriptionScreen(
    state: RuleSubscriptionListUiState,
    onBackClick: () -> Unit,
    onAddClick: () -> Unit,
    onEdit: (String) -> Unit,
    onRefresh: (String) -> Unit,
) {
    val lazyListState = rememberLazyListState()
    val em = LocalEmeraldPalette.current
    Scaffold(
        containerColor = em.canvas,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.rule_subscription_title),
                onBackClick = onBackClick,
                isLoading = state.refreshingId != null,
                actions = {
                    IconButton(onClick = onAddClick) {
                        Icon(
                            painterResource(R.drawable.ic_add_24dp),
                            contentDescription = stringResource(R.string.rule_subscription_add)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        if (state.items.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(EmeraldRadii.card))
                        .background(em.inset),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_rule_sub_24dp),
                        contentDescription = null,
                        tint = em.textSecondary,
                        modifier = Modifier.size(30.dp),
                    )
                }
                Spacer(modifier = Modifier.height(EmeraldSpacing.lg))
                Text(
                    text = "还没有规则集订阅",
                    style = MaterialTheme.typography.titleMedium,
                    color = em.textPrimary,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.rule_subscription_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = em.textSecondary,
                )
                Spacer(modifier = Modifier.height(EmeraldSpacing.xl))
                Surface(
                    shape = RoundedCornerShape(EmeraldRadii.pill),
                    color = em.primarySolid,
                    modifier = Modifier.height(42.dp).clickable(onClick = onAddClick),
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = EmeraldSpacing.xl),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.rule_subscription_add),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                        )
                    }
                }
            }
        } else {
            val navBottom = NavigationBarsBottomPadding().calculateBottomPadding()
            LazyColumn(
                state = lazyListState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScrollbar(lazyListState),
                contentPadding = PaddingValues(start = EmeraldSpacing.lg, end = EmeraldSpacing.lg, top = EmeraldSpacing.md, bottom = navBottom + EmeraldSpacing.xl),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(items = state.items, key = { it.id }) { item ->
                    RuleSubscriptionRow(
                        item = item,
                        snapshot = state.snapshot,
                        refreshing = state.refreshingId == item.id,
                        onEdit = { onEdit(item.id) },
                        onRefresh = { onRefresh(item.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun RuleSubscriptionRow(
    item: RuleSubscriptionItem,
    snapshot: OutboundSnapshot,
    refreshing: Boolean,
    onEdit: () -> Unit,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    val em = LocalEmeraldPalette.current
    val outbound = OutboundCatalog.describe(context, item.outboundTag, snapshot)
    Surface(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onEdit),
        shape = RoundedCornerShape(EmeraldRadii.card),
        color = em.surface,
        border = BorderStroke(1.dp, em.border),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = EmeraldSpacing.lg, end = EmeraldSpacing.sm, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = em.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = stringResource(
                        R.string.rule_subscription_source,
                        RuleSubscriptionManager.sanitizeUrlForDisplay(item.url)
                    ),
                    fontSize = 12.sp,
                    color = em.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = if (item.ignoredLines > 0) {
                        stringResource(
                            R.string.rule_subscription_count_ignored,
                            item.ruleCount,
                            item.ignoredLines
                        )
                    } else {
                        stringResource(R.string.rule_subscription_count, item.ruleCount)
                    },
                    fontSize = 12.sp,
                    color = em.textSecondary
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(
                        R.string.routing_rule_outbound_line,
                        outbound.title,
                        outbound.path
                    ),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = em.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .clip(RoundedCornerShape(EmeraldRadii.pill))
                        .background(em.primaryPill)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
            IconButton(onClick = onRefresh, enabled = !refreshing) {
                Icon(
                    painterResource(R.drawable.ic_refresh_24dp),
                    contentDescription = stringResource(R.string.rule_subscription_refresh),
                    tint = em.textSecondary,
                )
            }
            IconButton(onClick = onEdit) {
                Icon(
                    painterResource(R.drawable.ic_edit_24dp),
                    contentDescription = stringResource(R.string.rule_subscription_edit),
                    tint = em.textSecondary,
                )
            }
        }
    }
}
