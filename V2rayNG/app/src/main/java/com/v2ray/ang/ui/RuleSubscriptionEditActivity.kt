package com.v2ray.ang.ui

import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.databinding.ActivityRuleSubscriptionEditBinding
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.extension.toastSuccess
import com.v2ray.ang.handler.RuleSubscriptionManager
import com.v2ray.ang.handler.RuleSubscriptionResult
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RuleSubscriptionEditActivity : BaseActivity() {
    private val binding by lazy { ActivityRuleSubscriptionEditBinding.inflate(layoutInflater) }
    private val subscriptionId by lazy { intent.getStringExtra("subscriptionId").orEmpty() }
    private var saving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val title = if (subscriptionId.isBlank()) {
            getString(R.string.rule_subscription_add)
        } else {
            getString(R.string.rule_subscription_edit)
        }
        setContentViewWithToolbar(binding.root, showHomeAsUp = true, title = title)

        OutboundTagPicker.bind(this, binding.etOutboundTag, binding.btnOutboundTagDropdown)

        val existing = RuleSubscriptionManager.list().firstOrNull { it.id == subscriptionId }
        if (existing != null) {
            binding.etName.text = Utils.getEditable(existing.name)
            binding.etUrl.text = Utils.getEditable(existing.url)
            binding.etOutboundTag.setText(existing.outboundTag, false)
        } else {
            binding.etOutboundTag.setText(AppConfig.TAG_PROXY, false)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.action_server, menu)
        menu.findItem(R.id.del_config)?.isVisible = subscriptionId.isNotBlank()
        return super.onCreateOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.save_config -> {
            saveSubscription()
            true
        }

        R.id.del_config -> {
            deleteSubscription()
            true
        }

        else -> super.onOptionsItemSelected(item)
    }

    private fun saveSubscription() {
        if (saving) return
        saving = true
        val name = binding.etName.text.toString()
        val url = binding.etUrl.text.toString()
        val outboundTag = binding.etOutboundTag.text.toString()
        showLoading()
        lifecycleScope.launch(Dispatchers.IO) {
            val result = if (subscriptionId.isBlank()) {
                RuleSubscriptionManager.add(name, url, outboundTag)
            } else {
                RuleSubscriptionManager.update(subscriptionId, name, url, outboundTag)
            }
            withContext(Dispatchers.Main) {
                saving = false
                hideLoading()
                handleResult(result, finishOnSuccess = true)
            }
        }
    }

    private fun deleteSubscription() {
        if (subscriptionId.isBlank()) return
        AlertDialog.Builder(this)
            .setMessage(R.string.rule_subscription_delete_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val result = RuleSubscriptionManager.remove(subscriptionId)
                    withContext(Dispatchers.Main) {
                        handleResult(result, finishOnSuccess = true)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun handleResult(result: RuleSubscriptionResult, finishOnSuccess: Boolean) {
        if (result.success) {
            toastSuccess(R.string.toast_success)
            if (finishOnSuccess) finish()
        } else {
            LogUtil.w(AppConfig.TAG, "Rule subscription operation failed: ${result.error}")
            toastError(getString(result.error?.messageRes() ?: R.string.toast_failure))
        }
    }
}
