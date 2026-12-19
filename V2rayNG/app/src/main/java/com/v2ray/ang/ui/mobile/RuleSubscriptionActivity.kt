package com.v2ray.ang.ui.mobile

import android.content.Intent
import android.os.Bundle
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.RuleSubscriptionItem
import com.v2ray.ang.handler.RuleSubscriptionManager
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.ItemDivider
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
    Scaffold(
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
        LazyColumn(
            state = lazyListState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScrollbar(lazyListState),
            contentPadding = NavigationBarsBottomPadding()
        ) {
            if (state.items.isEmpty()) {
                item(key = "empty") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(
                            modifier = Modifier.size(56.dp),
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_subscriptions_24dp),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                        }
                        Text(
                            text = stringResource(R.string.rule_subscription_empty),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FilledTonalButton(onClick = onAddClick) {
                            Icon(
                                painter = painterResource(R.drawable.ic_add_24dp),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.rule_subscription_add),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
            items(items = state.items, key = { it.id }) { item ->
                RuleSubscriptionRow(
                    item = item,
                    snapshot = state.snapshot,
                    refreshing = state.refreshingId == item.id,
                    onEdit = { onEdit(item.id) },
                    onRefresh = { onRefresh(item.id) },
                )
                ItemDivider()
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
    val outbound = OutboundCatalog.describe(context, item.outboundTag, snapshot)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onEdit)
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.name,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = stringResource(
                    R.string.rule_subscription_source,
                    RuleSubscriptionManager.sanitizeUrlForDisplay(item.url)
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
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
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = stringResource(
                    R.string.routing_rule_outbound_line,
                    outbound.title,
                    outbound.path
                ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = onRefresh, enabled = !refreshing) {
            Icon(
                painterResource(R.drawable.ic_refresh_24dp),
                contentDescription = stringResource(R.string.rule_subscription_refresh)
            )
        }
        IconButton(onClick = onEdit) {
            Icon(
                painterResource(R.drawable.ic_edit_24dp),
                contentDescription = stringResource(R.string.rule_subscription_edit)
            )
        }
    }
}
