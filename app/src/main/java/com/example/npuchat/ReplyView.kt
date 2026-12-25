package com.example.npuchat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.example.npuchat.CodeHighlighter.Kind
import com.example.npuchat.Markdown.Block

/** 模型的回复：正文和代码块交替排列。生成过程中会反复调用 [show]，只更新变化的部分。 */
class ReplyView(context: Context, attributes: AttributeSet?) : LinearLayout(context, attributes) {
    private var shown = emptyList<Block>()

    init {
        orientation = VERTICAL
    }

    fun showPlaceholder(text: String) {
        reset()
        addText().apply {
            this.text = text
            setTextColor(context.getColor(R.color.muted))
        }
    }

    fun show(source: String, done: Boolean) {
        val blocks = Markdown.parse(source)
        if (shown.isEmpty()) removeAllViews()
        blocks.forEachIndexed { index, block ->
            val old = shown.getOrNull(index)
            if (old != null && old::class != block::class) removeViews(index, childCount - index)
            val isNew = index >= childCount
            when (block) {
                is Block.Text -> {
                    val view = if (isNew) addText() else getChildAt(index) as TextView
                    if (isNew || old != block) {
                        val bulletWidth = view.paint.measureText(Markdown.BULLET).toInt()
                        view.text = Markdown.render(block.source, context.getColor(R.color.code_background), bulletWidth)
                    }
                    if (done) view.setTextIsSelectable(true)
                }
                is Block.Code -> {
                    val view = if (isNew) addCode() else getChildAt(index)
                    if (isNew || old != block) bindCode(view, block)
                    if (done) view.findViewById<TextView>(R.id.code).setTextIsSelectable(true)
                }
            }
        }
        if (childCount > blocks.size) removeViews(blocks.size, childCount - blocks.size)
        shown = blocks
    }

    private fun reset() {
        removeAllViews()
        shown = emptyList()
    }

    private fun addText() = add(R.layout.reply_text) as TextView

    private fun addCode() = add(R.layout.reply_code)

    private fun add(layout: Int): View {
        val view = LayoutInflater.from(context).inflate(layout, this, false)
        if (childCount > 0) (view.layoutParams as MarginLayoutParams).topMargin = (12 * resources.displayMetrics.density).toInt()
        addView(view)
        return view
    }

    private fun bindCode(view: View, block: Block.Code) {
        view.findViewById<TextView>(R.id.code_language).text = block.language.ifEmpty { context.getString(R.string.code) }
        view.findViewById<TextView>(R.id.code).text = SpannableString(block.code).apply {
            CodeHighlighter.tokens(block.code, block.language).forEach {
                setSpan(ForegroundColorSpan(color(it.kind)), it.start, it.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        view.findViewById<TextView>(R.id.code_copy).setOnClickListener { button ->
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, block.code))
            (button as TextView).setText(R.string.copied)
            button.postDelayed({ button.setText(R.string.copy_code) }, 2000)
        }
    }

    private fun color(kind: Kind) = context.getColor(
        when (kind) {
            Kind.COMMENT -> R.color.code_comment
            Kind.STRING -> R.color.code_string
            Kind.NUMBER -> R.color.code_number
            Kind.KEYWORD -> R.color.code_keyword
        }
    )
}
