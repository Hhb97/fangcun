package com.example.npuchat

import android.app.Activity
import android.app.Dialog
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/** 从底部弹出的列表，用于选择模型和添加内容。 */
class Sheet(private val activity: Activity, title: String) : Dialog(activity, R.style.SheetTheme) {
    private val list: LinearLayout

    init {
        setContentView(R.layout.sheet)
        list = findViewById(R.id.sheet_list)
        findViewById<TextView>(R.id.sheet_title).text = title
        findViewById<View>(R.id.sheet_close).setOnClickListener { dismiss() }
        window?.apply {
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    fun row(title: String, detail: String, selected: Boolean, onDelete: ((View) -> Unit)?, onClick: () -> Unit) {
        val row = layoutInflater.inflate(R.layout.sheet_row, list, false)
        row.findViewById<TextView>(R.id.row_title).apply {
            text = title
            if (selected) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        row.findViewById<TextView>(R.id.row_detail).text = detail
        row.findViewById<View>(R.id.row_check).visibility = if (selected) View.VISIBLE else View.GONE
        row.isSelected = selected
        row.setOnClickListener {
            dismiss()
            onClick()
        }
        row.findViewById<View>(R.id.row_delete).apply {
            visibility = if (onDelete != null) View.VISIBLE else View.GONE
            setOnClickListener { onDelete?.invoke(row) }
        }
        list.addView(row)
    }

    fun option(icon: Int, title: String, onClick: () -> Unit) {
        val row = layoutInflater.inflate(R.layout.sheet_option, list, false) as TextView
        row.text = title
        row.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
        row.setOnClickListener {
            dismiss()
            onClick()
        }
        list.addView(row)
    }

    fun empty(message: String) {
        findViewById<TextView>(R.id.sheet_empty).apply {
            text = message
            visibility = View.VISIBLE
        }
    }

    fun action(label: String, enabled: Boolean = true, onClick: () -> Unit) {
        findViewById<TextView>(R.id.sheet_action).apply {
            text = label
            visibility = View.VISIBLE
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.35f
            setOnClickListener {
                dismiss()
                onClick()
            }
        }
    }

    override fun show() {
        super.show()
        // 列表很长时最多占屏幕的四分之三
        val limit = activity.window.decorView.height * 3 / 4
        window?.decorView?.post {
            if (window!!.decorView.height > limit) window!!.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, limit)
        }
    }
}
