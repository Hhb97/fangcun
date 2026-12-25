package com.example.npuchat

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan

/** 只处理小模型常用的几种标记：代码块、标题、列表、粗体、行内代码和简单的公式。没写完的标记原样显示。 */
object Markdown {
    sealed interface Block {
        data class Text(val source: String) : Block
        data class Code(val language: String, val code: String) : Block
    }

    private val fence = Regex("^(\\s*)`{3,}\\s*([^`]*)$")
    private val partialFence = Regex("^\\s*`{1,2}$")
    private val heading = Regex("^#{1,6}\\s+(.*)$")
    private val bullet = Regex("^(\\s*)[*+-]\\s+(.*)$")
    private val numbered = Regex("^(\\s*\\d+[.)]\\s+)(.*)$")
    private val inline = Regex("\\*\\*(.+?)\\*\\*|`([^`]+)`")

    /** 把正文和代码块分开。边生成边调用，所以没有结尾的代码块也算。 */
    fun parse(source: String): List<Block> {
        val lines = source.lines().toMutableList()
        // 刚输出了一两个反引号，还看不出是不是代码块的边界，先不显示
        if (partialFence.matches(lines.last())) lines.removeAt(lines.lastIndex)

        val blocks = mutableListOf<Block>()
        val current = mutableListOf<String>()
        var language: String? = null
        var indent = 0

        fun finish() {
            val code = language
            val text = current.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }.joinToString("\n")
            if (code != null) blocks += Block.Code(code, text) else if (text.isNotEmpty()) blocks += Block.Text(text)
            current.clear()
        }

        for (line in lines) {
            val match = fence.find(line)
            when {
                match != null && language == null -> {
                    finish()
                    indent = match.groupValues[1].length
                    language = match.groupValues[2].trim().substringBefore(' ')
                }
                match != null && match.groupValues[2].isBlank() -> {
                    finish()
                    language = null
                }
                // 列表里的代码块整体有缩进，去掉与边界相同的部分
                language != null -> current += line.drop(line.take(indent).takeWhile { it.isWhitespace() }.length)
                else -> current += line
            }
        }
        if (language != null || current.isNotEmpty()) finish()
        return blocks
    }

    /** 去掉标记的纯文字，用于朗读。代码读出来没有意义，跳过。 */
    fun plain(source: String): String = parse(source).joinToString("\n") { block ->
        when (block) {
            is Block.Code -> "（代码略）"
            is Block.Text -> Formula.readable(block.source).lines().joinToString("\n") { line ->
                val content = heading.find(line)?.groupValues?.get(1) ?: bullet.find(line)?.groupValues?.get(2) ?: line
                content.replace("**", "").replace("`", "")
            }
        }
    }

    private const val BULLET = "•  "

    /** [measure] 返回文字的显示宽度，用来让列表项换行后与文字对齐。 */
    fun render(source: String, codeBackground: Int, measure: (String) -> Int): CharSequence {
        val out = SpannableStringBuilder()
        Formula.readable(source).lines().forEachIndexed { index, line ->
            if (index > 0) out.append('\n')
            val title = heading.find(line)
            val item = bullet.find(line)
            val number = numbered.find(line)
            when {
                title != null -> {
                    val start = out.length
                    out.inline(title.groupValues[1], codeBackground)
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(1.1f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                item != null -> out.listItem(item.groupValues[1] + BULLET, item.groupValues[2], codeBackground, measure)
                number != null -> out.listItem(number.groupValues[1], number.groupValues[2], codeBackground, measure)
                else -> out.inline(line, codeBackground)
            }
        }
        return out
    }

    private fun SpannableStringBuilder.listItem(marker: String, text: String, codeBackground: Int, measure: (String) -> Int) {
        val start = length
        append(marker)
        inline(text, codeBackground)
        setSpan(LeadingMarginSpan.Standard(0, measure(marker)), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun SpannableStringBuilder.inline(text: String, codeBackground: Int) {
        var from = 0
        inline.findAll(text).forEach { match ->
            append(text, from, match.range.first)
            val (bold, code) = match.destructured
            if (bold.isNotEmpty()) {
                // 粗体里可能还有代码
                val start = length
                inline(bold, codeBackground)
                setSpan(StyleSpan(Typeface.BOLD), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            // 两侧的窄空格让底色不贴着文字
            else span("\u2009$code\u2009", TypefaceSpan("monospace"), RelativeSizeSpan(0.92f), BackgroundColorSpan(codeBackground))
            from = match.range.last + 1
        }
        append(text, from, text.length)
    }

    private fun SpannableStringBuilder.span(text: String, vararg spans: Any) {
        val start = length
        append(text)
        spans.forEach { setSpan(it, start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
    }
}
