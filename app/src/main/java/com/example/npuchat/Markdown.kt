package com.example.npuchat

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan

/** 只处理小模型常用的几种标记：代码块、标题、列表、粗体和行内代码。没写完的标记原样显示。 */
object Markdown {
    sealed interface Block {
        data class Text(val source: String) : Block
        data class Code(val language: String, val code: String) : Block
    }

    private val fence = Regex("^(\\s*)`{3,}\\s*([^`]*)$")
    private val partialFence = Regex("^\\s*`{1,2}$")
    private val heading = Regex("^#{1,6}\\s+(.*)$")
    private val bullet = Regex("^(\\s*)[*+-]\\s+(.*)$")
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

    const val BULLET = "•  "

    /** [bulletWidth] 是 [BULLET] 的宽度，列表项换行后与文字对齐。 */
    fun render(source: String, codeBackground: Int, bulletWidth: Int): CharSequence {
        val out = SpannableStringBuilder()
        source.lines().forEachIndexed { index, line ->
            if (index > 0) out.append('\n')
            val title = heading.find(line)
            val item = bullet.find(line)
            when {
                title != null -> {
                    val start = out.length
                    out.inline(title.groupValues[1], codeBackground)
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(1.1f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                item != null -> {
                    val start = out.length
                    out.append(item.groupValues[1]).append(BULLET)
                    out.inline(item.groupValues[2], codeBackground)
                    out.setSpan(LeadingMarginSpan.Standard(0, bulletWidth), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                else -> out.inline(line, codeBackground)
            }
        }
        return out
    }

    private fun SpannableStringBuilder.inline(text: String, codeBackground: Int) {
        var from = 0
        inline.findAll(text).forEach { match ->
            append(text, from, match.range.first)
            val (bold, code) = match.destructured
            if (bold.isNotEmpty()) span(bold, StyleSpan(Typeface.BOLD))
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
