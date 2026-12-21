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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class RuleSubscriptionEditUiState(
    val loading: Boolean = true,
    val existing: RuleSubscriptionItem? = null,
    val snapshot: OutboundSnapshot = OutboundSnapshot(),
    val saving: Boolean = false,
)

class RuleSubscriptionEditViewModel(application: Application) : BaseViewModel(application) {
    private val _state = MutableStateFlow(RuleSubscriptionEditUiState())
    val state: StateFlow<RuleSubscriptionEditUiState> = _state.asStateFlow()

    fun load(id: String) {
        viewModelScope.launch {
            try {
                val (existing, snapshot) = withContext(Dispatchers.IO) {
                    val item = if (id.isBlank()) null else {
                        RuleSubscriptionManager.list().firstOrNull { it.id == id }
                    }
                    item to OutboundCatalog.snapshot()
                }
                _state.value = RuleSubscriptionEditUiState(
                    loading = false,
                    existing = existing,
                    snapshot = snapshot,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Rule subscription editor load failed (id=$id)", e)
                toastError(R.string.toast_failure)
                _state.value = RuleSubscriptionEditUiState(loading = false)
            }
        }
    }

    fun save(id: String, name: String, url: String, outboundTag: String) {
        if (_state.value.saving) return
        _state.value = _state.value.copy(saving = true)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (id.isBlank()) {
                        RuleSubscriptionManager.add(name, url, outboundTag)
                    } else {
                        RuleSubscriptionManager.update(id, name, url, outboundTag)
                    }
                }
                if (result.success) {
                    toastSuccess(R.string.toast_success)
                    _viewModelEvent.send(BaseViewModelEvent.FinishActivity)
                } else {
                    LogUtil.w(
                        AppConfig.TAG,
                        "Rule subscription save failed (id=$id, error=${result.error})"
                    )
                    toastError(getString(result.error?.messageRes() ?: R.string.toast_failure))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Rule subscription save failed (id=$id)", e)
                toastError(R.string.toast_failure)
            } finally {
                _state.value = _state.value.copy(saving = false)
            }
        }
    }

    fun delete(id: String) {
        if (id.isBlank() || _state.value.saving) return
        _state.value = _state.value.copy(saving = true)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { RuleSubscriptionManager.remove(id) }
                if (result.success) {
                    toastSuccess(R.string.toast_success)
                    _viewModelEvent.send(BaseViewModelEvent.FinishActivity)
                } else {
                    LogUtil.w(
                        AppConfig.TAG,
                        "Rule subscription delete failed (id=$id, error=${result.error})"
                    )
                    toastError(getString(result.error?.messageRes() ?: R.string.toast_failure))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Rule subscription delete failed (id=$id)", e)
                toastError(R.string.toast_failure)
            } finally {
                _state.value = _state.value.copy(saving = false)
            }
        }
    }
}
