package com.v2ray.ang.ui

import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.databinding.ActivityRuleSubscriptionBinding
import com.v2ray.ang.dto.entities.RuleSubscriptionItem
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.extension.toastSuccess
import com.v2ray.ang.handler.RuleSubscriptionManager
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RuleSubscriptionActivity : BaseActivity() {
    private val binding by lazy { ActivityRuleSubscriptionBinding.inflate(layoutInflater) }
    private lateinit var adapter: RuleSubscriptionRecyclerAdapter
    private var refreshing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentViewWithToolbar(binding.root, showHomeAsUp = true, title = getString(R.string.rule_subscription_title))

        adapter = RuleSubscriptionRecyclerAdapter(
            onRefresh = { refreshSubscription(it) },
            onEdit = { openEditor(it.id) },
        )
        binding.recyclerView.setHasFixedSize(true)
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        addCustomDividerToRecyclerView(binding.recyclerView, this, R.drawable.custom_divider)
        binding.recyclerView.adapter = adapter
    }

    override fun onResume() {
        super.onResume()
        refreshData()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_rule_subscription, menu)
        return super.onCreateOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.add_rule_subscription -> {
            openEditor("")
            true
        }

        else -> super.onOptionsItemSelected(item)
    }

    private fun openEditor(id: String) {
        startActivity(
            Intent(this, RuleSubscriptionEditActivity::class.java)
                .putExtra("subscriptionId", id)
        )
    }

    private fun refreshData() {
        val items = RuleSubscriptionManager.list()
        adapter.submit(items, OutboundCatalog.snapshot())
        binding.tvEmpty.isVisible = items.isEmpty()
    }

    private fun refreshSubscription(item: RuleSubscriptionItem) {
        if (refreshing) return
        refreshing = true
        showLoading()
        lifecycleScope.launch(Dispatchers.IO) {
            val result = RuleSubscriptionManager.refresh(item.id)
            withContext(Dispatchers.Main) {
                refreshing = false
                hideLoading()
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
                    LogUtil.w(AppConfig.TAG, "Rule subscription refresh failed: ${result.error}")
                    toastError(getString(result.error?.messageRes() ?: R.string.toast_failure))
                }
                refreshData()
            }
        }
    }
}
