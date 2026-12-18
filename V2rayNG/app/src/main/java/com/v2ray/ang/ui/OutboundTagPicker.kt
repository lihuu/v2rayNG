package com.v2ray.ang.ui

import android.content.Context
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.ImageButton
import com.v2ray.ang.AppConfig.BUILTIN_OUTBOUND_TAGS
import com.v2ray.ang.R
import com.v2ray.ang.handler.MmkvManager

object OutboundTagPicker {
    fun suggestions(): List<String> {
        val profileRemarks = MmkvManager.decodeAllServerList()
            .mapNotNull { id -> MmkvManager.decodeServerConfig(id)?.remarks }
            .filter { it.isNotBlank() }
        return (BUILTIN_OUTBOUND_TAGS.toList() + profileRemarks).distinct()
    }

    fun bind(context: Context, input: AutoCompleteTextView, dropdown: ImageButton) {
        val adapter = ArrayAdapter(
            context,
            android.R.layout.simple_dropdown_item_1line,
            suggestions()
        )
        input.setAdapter(adapter)
        input.threshold = 0
        dropdown.setOnClickListener {
            input.requestFocus()
            input.showDropDown()
        }
        input.setOnClickListener {
            input.showDropDown()
        }
        input.contentDescription = context.getString(R.string.routing_settings_outbound_tag)
    }
}
