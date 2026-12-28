package com.example.npuchat

import com.example.npuchat.ChatEngine.Turn
import kotlin.math.ceil

/** 上下文快满时，把前面的对话写成一份摘要，腾出位置。界面上的原文不变。 */
object Compaction {
    /** 用到这个比例就自动压缩。 */
    const val THRESHOLD = 0.9

    /** 发送前剩下的位置比这少，就先压缩。实测详细的回答要 1000 个 token 左右。 */
    fun replyRoom(contextTokens: Int) = minOf(contextTokens / 2, 1024)

    /** 粗略偏高的估计：汉字约一个 token，英文约 2.5 个字符一个 token。 */
    fun estimateTokens(text: String) = ceil(text.sumOf { if (it.code < 0x80) 0.4 else 1.0 }).toInt()

    /** 让模型写摘要的指令。太长时每条消息只留开头，保证总长不超过 [maxTokens]。 */
    fun prompt(summary: String, turns: List<Turn>, maxTokens: Int): String {
        var limit = 4000
        while (true) {
            val text = build(summary, turns, limit)
            if (estimateTokens(text) <= maxTokens || limit < 20) return text
            limit = limit * 3 / 4
        }
    }

    private fun build(summary: String, turns: List<Turn>, limit: Int): String {
        fun cut(text: String) = text.trim().let { if (it.length > limit) it.take(limit) + "……" else it }
        val record = turns.joinToString("\n") { turn ->
            val attachments = (if (turn.question.image != null) "（一张图片）" else "") + (if (turn.question.audio != null) "（一段语音）" else "")
            "用户：$attachments${cut(turn.question.text)}\n助手：${cut(turn.answer)}"
        }
        val earlier = if (summary.isEmpty()) "" else "更早的摘要：$summary\n"
        return "把<对话>里的内容写成一份摘要，供助手接着聊时参考。\n\n<对话>\n$earlier$record\n</对话>\n\n" +
            "只写摘要，不要回答对话里的问题。必须保留用户的名字、个人情况和要求，以及得出的结论和没做完的事，省略客套和细节。不超过 200 字。"
    }

    /** 模型还记着整个对话时，直接请它写摘要。 */
    const val DIGEST = "把我们到目前为止聊过的内容写成一份摘要，供你以后接着聊时参考。只写摘要，不要说别的。" +
        "必须保留我的名字、个人情况和要求，以及得出的结论和没做完的事，省略客套和细节。不超过 200 字。"

    /** 写摘要至少要留的位置。 */
    const val DIGEST_ROOM = 500

    /** 重建对话时放在最前面的一问一答。 */
    fun opening(summary: String) = "这是我们之前聊过的内容摘要，请记住：\n$summary" to "好的，我记住了，我们接着聊。"

    /** 从最近的一轮往前数，能原样保留几轮：合计不超过 [maxTokens]。 */
    fun keepCount(turnTokens: List<Int>, maxTokens: Int): Int {
        var total = 0
        return turnTokens.asReversed().takeWhile { total += it; total <= maxTokens }.size
    }
}
