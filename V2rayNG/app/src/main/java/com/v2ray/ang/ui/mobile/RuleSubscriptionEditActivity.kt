package com.v2ray.ang.ui.mobile

import android.os.Bundle
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.RuleSubscriptionItem
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.LocalEmeraldPalette
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.DeleteConfirmDialog
import com.v2ray.ang.ui.mobile.compose.FormTextField
import com.v2ray.ang.ui.mobile.compose.NavigationBarsSpacer
import com.v2ray.ang.ui.mobile.compose.OutboundPickerField
import com.v2ray.ang.ui.mobile.compose.verticalScrollbar
import com.v2ray.ang.vm.BaseViewModelEvent
import com.v2ray.ang.vm.RuleSubscriptionEditUiState
import com.v2ray.ang.vm.RuleSubscriptionEditViewModel
import kotlinx.coroutines.launch

class RuleSubscriptionEditActivity : BaseComponentActivity() {
    private val viewModel: RuleSubscriptionEditViewModel by viewModels()
    private val subscriptionId by lazy { intent.getStringExtra("subscriptionId").orEmpty() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.load(subscriptionId)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.viewModelEvent.collect { event ->
                    if (event is BaseViewModelEvent.FinishActivity) finish()
                }
            }
        }
    }

    @Composable
    override fun ScreenContent() {
        val state by viewModel.state.collectAsStateWithLifecycle()
        RuleSubscriptionEditScreen(
            subscriptionId = subscriptionId,
            state = state,
            onBackClick = { finish() },
            onSave = { name, url, outboundTag ->
                viewModel.save(subscriptionId, name, url, outboundTag)
            },
            onDelete = { viewModel.delete(subscriptionId) },
        )
    }
}

@Composable
fun RuleSubscriptionEditScreen(
    subscriptionId: String,
    state: RuleSubscriptionEditUiState,
    onBackClick: () -> Unit,
    onSave: (String, String, String) -> Unit,
    onDelete: () -> Unit,
) {
    if (state.loading) {
        Scaffold(
        containerColor = LocalEmeraldPalette.current.canvas,
            contentWindowInsets = WindowInsets(0),
            topBar = {
                AppTopBar(
                    title = stringResource(
                        if (subscriptionId.isNotBlank()) R.string.rule_subscription_edit
                        else R.string.rule_subscription_add
                    ),
                    onBackClick = onBackClick,
                )
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        }
    } else {
        RuleSubscriptionEditScaffold(
            subscriptionId = subscriptionId,
            initial = state.existing,
            snapshot = state.snapshot,
            saving = state.saving,
            onBackClick = onBackClick,
            onSave = onSave,
            onDelete = onDelete,
        )
    }
}

@Composable
private fun RuleSubscriptionEditScaffold(
    subscriptionId: String,
    initial: RuleSubscriptionItem?,
    snapshot: OutboundSnapshot,
    saving: Boolean,
    onBackClick: () -> Unit,
    onSave: (String, String, String) -> Unit,
    onDelete: () -> Unit,
) {
    val editing = subscriptionId.isNotBlank()
    var name by rememberSaveable { mutableStateOf(initial?.name.orEmpty()) }
    var url by rememberSaveable { mutableStateOf(initial?.url.orEmpty()) }
    var outboundTag by rememberSaveable {
        mutableStateOf(initial?.outboundTag?.takeIf { it.isNotBlank() } ?: AppConfig.TAG_PROXY)
    }
    var showDeleteConfirm by rememberSaveable { mutableStateOf(false) }
    val scrollState = rememberScrollState()

    Scaffold(
        containerColor = LocalEmeraldPalette.current.canvas,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(
                    if (editing) R.string.rule_subscription_edit else R.string.rule_subscription_add
                ),
                onBackClick = onBackClick,
                isLoading = saving,
                actions = {
                    if (editing) {
                        IconButton(
                            onClick = { showDeleteConfirm = true },
                            enabled = !saving
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_delete_24dp),
                                contentDescription = stringResource(R.string.rule_subscription_delete)
                            )
                        }
                    }
                    IconButton(
                        onClick = { onSave(name, url, outboundTag) },
                        enabled = !saving
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_fab_check),
                            contentDescription = stringResource(R.string.routing_settings_save)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .verticalScroll(scrollState)
                .verticalScrollbar(scrollState)
                .padding(top = 8.dp, bottom = 36.dp)
        ) {
            FormTextField(
                label = stringResource(R.string.rule_subscription_name),
                value = name,
                onValueChange = { name = it },
                enabled = !saving
            )
            FormTextField(
                label = stringResource(R.string.rule_subscription_url),
                value = url,
                onValueChange = { url = it },
                enabled = !saving
            )
            OutboundPickerField(
                label = stringResource(R.string.rule_subscription_outbound),
                selectedTag = outboundTag,
                snapshot = snapshot,
                onSelected = { outboundTag = it },
                supportingText = stringResource(R.string.rule_subscription_outbound_help)
            )
            NavigationBarsSpacer()
        }
    }

    if (showDeleteConfirm) {
        DeleteConfirmDialog(
            message = stringResource(R.string.rule_subscription_delete_confirm),
            itemName = initial?.name,
            onConfirm = {
                showDeleteConfirm = false
                onDelete()
            },
            onDismiss = { showDeleteConfirm = false }
        )
    }
}
