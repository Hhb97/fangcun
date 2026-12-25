package com.example.npuchat

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan

/** 只处理小模型常用的几种标记：标题、列表、粗体和代码。没写完的标记原样显示。 */
object Markdown {
    private val heading = Regex("^#{1,6}\\s+(.*)$")
    private val bullet = Regex("^(\\s*)[*+-]\\s+(.*)$")
    private val inline = Regex("\\*\\*(.+?)\\*\\*|`([^`]+)`")

    fun render(source: String): CharSequence {
        val out = SpannableStringBuilder()
        var inCode = false
        source.trim().lines().forEach { line ->
            if (line.trimStart().startsWith("```")) {
                inCode = !inCode
                return@forEach
            }
            if (out.isNotEmpty()) out.append('\n')
            if (inCode) {
                out.span(line, TypefaceSpan("monospace"), RelativeSizeSpan(0.9f))
                return@forEach
            }
            val title = heading.find(line)
            val item = bullet.find(line)
            when {
                title != null -> {
                    val start = out.length
                    out.inline(title.groupValues[1])
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(1.1f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                item != null -> {
                    out.append(item.groupValues[1]).append("•  ")
                    out.inline(item.groupValues[2])
                }
                else -> out.inline(line)
            }
        }
        return out
    }

    private fun SpannableStringBuilder.inline(text: String) {
        var from = 0
        inline.findAll(text).forEach { match ->
            append(text, from, match.range.first)
            val (bold, code) = match.destructured
            if (bold.isNotEmpty()) span(bold, StyleSpan(Typeface.BOLD))
            else span(code, TypefaceSpan("monospace"))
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
