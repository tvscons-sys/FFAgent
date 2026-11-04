package com.ffassistant.sdk.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.ffassistant.sdk.R
import com.ffassistant.sdk.data.AssistantLanguage
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetBehavior

internal object LanguagePicker {
    fun show(
        context: Context,
        selectedCode: String,
        onSelected: (AssistantLanguage) -> Unit,
        onDismiss: () -> Unit = {}
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val dialog = BottomSheetDialog(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_chat_menu_sheet)
            setPadding(dp(20), dp(12), dp(20), dp(16))
        }

        val handle = View(context).apply {
            setBackgroundResource(R.drawable.bg_voice_bar)
        }
        root.addView(handle, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })

        val current = AssistantLanguage.fromCode(selectedCode)
        val header = TextView(context).apply {
            text = context.getString(R.string.choose_language)
            setTextColor(context.getColor(R.color.ff_ink))
            textSize = 21f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(18), 0, dp(2))
        }
        root.addView(header)

        val subtitle = TextView(context).apply {
            text = context.getString(R.string.language_current, current.label)
            setTextColor(context.getColor(R.color.ff_muted))
            textSize = 14f
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(subtitle)

        val search = EditText(context).apply {
            hint = context.getString(R.string.search_languages)
            setSingleLine(true)
            textSize = 16f
            setTextColor(context.getColor(R.color.ff_ink))
            setHintTextColor(context.getColor(R.color.ff_muted))
            setPadding(dp(14), 0, dp(14), 0)
            setBackgroundResource(R.drawable.bg_composer)
        }
        root.addView(search, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(50)
        ))

        val rows = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            clipToPadding = false
            setPadding(0, dp(8), 0, dp(4))
            addView(rows)
        }
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(440)
        ))

        fun renderRows(filterText: String) {
            rows.removeAllViews()
            val filter = filterText.trim().lowercase()
            val matches = AssistantLanguage.options.filter {
                filter.isEmpty() || it.label.lowercase().contains(filter) || it.code.lowercase().contains(filter)
            }
            matches.forEach { option ->
                val isSelected = option.code == selectedCode
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), 0, dp(12), 0)
                    isClickable = true
                    isFocusable = true
                    if (isSelected) setBackgroundResource(R.drawable.bg_voice_language)
                    setOnClickListener {
                        onSelected(option)
                        dialog.dismiss()
                    }
                }
                val label = TextView(context).apply {
                    text = option.label
                    textSize = 16f
                    setTextColor(context.getColor(R.color.ff_ink))
                    setTypeface(typeface, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                }
                row.addView(label, LinearLayout.LayoutParams(0, dp(52), 1f))
                val check = ImageView(context).apply {
                    visibility = if (isSelected) View.VISIBLE else View.INVISIBLE
                    setImageResource(R.drawable.ic_check_circle)
                    imageTintList = context.getColorStateList(R.color.ff_cyan_700)
                    contentDescription = if (isSelected) context.getString(R.string.selected_language) else null
                }
                row.addView(check, LinearLayout.LayoutParams(dp(22), dp(22)))
                rows.addView(row, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(52)
                ))
            }
            if (matches.isEmpty()) {
                val empty = TextView(context).apply {
                    text = context.getString(R.string.no_languages_found)
                    setTextColor(context.getColor(R.color.ff_muted))
                    textSize = 14f
                    gravity = Gravity.CENTER
                }
                rows.addView(empty, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(72)
                ))
            }
        }

        renderRows("")
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderRows(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        dialog.setContentView(root)
        dialog.behavior.isFitToContents = true
        dialog.behavior.skipCollapsed = true
        dialog.setOnDismissListener { onDismiss() }
        dialog.window?.navigationBarColor = Color.TRANSPARENT
        dialog.show()
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
    }
}
