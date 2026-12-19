package com.v2ray.ang.vm

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.RuleSubscriptionItem
import com.v2ray.ang.handler.RuleSubscriptionManager
import com.v2ray.ang.ui.mobile.OutboundCatalog
import com.v2ray.ang.ui.mobile.OutboundSnapshot
import com.v2ray.ang.ui.mobile.messageRes
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class RuleSubscriptionListUiState(
    val items: List<RuleSubscriptionItem> = emptyList(),
    val snapshot: OutboundSnapshot = OutboundSnapshot(),
    val refreshingId: String? = null,
)

class RuleSubscriptionListViewModel(application: Application) : BaseViewModel(application) {
    private val _state = MutableStateFlow(RuleSubscriptionListUiState())
    val state: StateFlow<RuleSubscriptionListUiState> = _state.asStateFlow()

    private var reloadJob: Job? = null

    fun reload() {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    RuleSubscriptionManager.list() to OutboundCatalog.snapshot()
                }
                _state.value = _state.value.copy(items = data.first, snapshot = data.second)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Rule subscription list load failed", e)
                toastError(R.string.toast_failure)
            }
        }
    }

    fun refresh(id: String) {
        if (_state.value.refreshingId != null) return
        _state.value = _state.value.copy(refreshingId = id)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { RuleSubscriptionManager.refresh(id) }
                val saved = result.item
                if (result.success && saved != null) {
                    val message = if (result.ignoredLines > 0) {
                        getString(
                            R.string.rule_subscription_refresh_ignored,
                            saved.ruleCount,
                            result.ignoredLines
                        )
                    } else {
                        getString(R.string.rule_subscription_refresh_success, saved.ruleCount)
                    }
                    toastSuccess(message)
                } else {
                    LogUtil.w(
                        AppConfig.TAG,
                        "Rule subscription refresh failed (id=$id, error=${result.error})"
                    )
                    toastError(getString(result.error?.messageRes() ?: R.string.toast_failure))
                }
                val data = withContext(Dispatchers.IO) {
                    RuleSubscriptionManager.list() to OutboundCatalog.snapshot()
                }
                _state.value = _state.value.copy(
                    items = data.first,
                    snapshot = data.second,
                    refreshingId = null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Rule subscription refresh failed (id=$id)", e)
                toastError(R.string.toast_failure)
                _state.value = _state.value.copy(refreshingId = null)
            }
        }
    }
}
