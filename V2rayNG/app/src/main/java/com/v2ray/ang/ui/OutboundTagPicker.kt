package com.v2ray.ang.ui

import android.content.Context
import android.text.InputType
import android.widget.AutoCompleteTextView
import android.widget.ImageButton
import androidx.appcompat.app.AlertDialog
import com.v2ray.ang.R

object OutboundTagPicker {
    fun bind(context: Context, input: AutoCompleteTextView, dropdown: ImageButton) {
        input.inputType = InputType.TYPE_NULL
        input.keyListener = null
        input.isFocusable = false
        input.isFocusableInTouchMode = false
        input.isCursorVisible = false
        input.isClickable = true
        input.setOnClickListener { showPicker(context, input) }
        dropdown.setOnClickListener { showPicker(context, input) }
    }

    fun setTag(
        input: AutoCompleteTextView,
        tag: String,
        snapshot: OutboundSnapshot = OutboundCatalog.snapshot(),
    ) {
        input.tag = tag
        val display = OutboundCatalog.describe(input.context, tag, snapshot)
        input.setText(display.summary, false)
        input.contentDescription = display.summary
    }

    fun getTag(input: AutoCompleteTextView): String {
        return (input.tag as? String) ?: input.text?.toString()?.trim().orEmpty()
    }

    private fun showPicker(context: Context, input: AutoCompleteTextView) {
        val currentTag = getTag(input)
        val snapshot = OutboundCatalog.snapshot()
        val choices = OutboundCatalog.choices(context, snapshot)
        val labels = choices.map { "${it.title}\n${it.path}" }.toTypedArray()
        val checked = choices.indexOfFirst { it.tag == currentTag }
        AlertDialog.Builder(context)
            .setTitle(R.string.outbound_picker_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                if (which in choices.indices) {
                    setTag(input, choices[which].tag, snapshot)
                }
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
