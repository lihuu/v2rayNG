package com.v2ray.ang.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.databinding.ItemRecyclerRuleSubscriptionBinding
import com.v2ray.ang.dto.entities.RuleSubscriptionItem
import com.v2ray.ang.handler.RuleSubscriptionManager

class RuleSubscriptionRecyclerAdapter(
    private val onRefresh: (RuleSubscriptionItem) -> Unit,
    private val onEdit: (RuleSubscriptionItem) -> Unit,
) : RecyclerView.Adapter<RuleSubscriptionRecyclerAdapter.ViewHolder>() {
    private val items = mutableListOf<RuleSubscriptionItem>()

    fun submit(newItems: List<RuleSubscriptionItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        return ViewHolder(
            ItemRecyclerRuleSubscriptionBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
        )
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        val context = holder.binding.root.context

        holder.binding.tvName.text = item.name
        holder.binding.tvSource.text = context.getString(
            R.string.rule_subscription_source,
            RuleSubscriptionManager.sanitizeUrlForDisplay(item.url)
        )
        holder.binding.tvCount.text = if (item.ignoredLines > 0) {
            context.getString(
                R.string.rule_subscription_count_ignored,
                item.ruleCount,
                item.ignoredLines
            )
        } else {
            context.getString(R.string.rule_subscription_count, item.ruleCount)
        }
        holder.binding.tvPolicy.text = when (item.outboundTag) {
            AppConfig.TAG_DIRECT -> context.getString(R.string.rule_subscription_policy_direct)
            AppConfig.TAG_PROXY -> context.getString(R.string.rule_subscription_policy_proxy)
            AppConfig.TAG_BLOCKED -> context.getString(R.string.rule_subscription_policy_block)
            else -> context.getString(R.string.rule_subscription_policy_custom, item.outboundTag)
        }

        holder.binding.infoContainer.setOnClickListener { onEdit(item) }
        holder.binding.layoutEdit.setOnClickListener { onEdit(item) }
        holder.binding.layoutRefresh.setOnClickListener { onRefresh(item) }
    }

    class ViewHolder(val binding: ItemRecyclerRuleSubscriptionBinding) :
        RecyclerView.ViewHolder(binding.root)
}
