package com.example.npuchat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextTaskTest {
    @Test
    fun recognizesChinese() {
        assertTrue(TextTask.isChinese("今天天气很好"))
        assertTrue(TextTask.isChinese("用 Python 写一个 HTTP server，部署到 Docker 里"))
        assertFalse(TextTask.isChinese("The weather is nice today."))
        assertFalse(TextTask.isChinese("The word 你好 means hello in Chinese."))
        assertFalse(TextTask.isChinese("今日は天気がとても良いですね"))
        assertFalse(TextTask.isChinese("오늘은 날씨가 좋네요"))
        assertFalse(TextTask.isChinese("12345 !?"))
    }

    @Test
    fun translatesToTheOtherLanguage() {
        assertTrue("翻译成英文" in TextTask.TRANSLATE.prompt("今天天气很好"))
        assertTrue("翻译成简体中文" in TextTask.TRANSLATE.prompt("Nice weather"))
        assertTrue(TextTask.POLISH.prompt("  原文 \n").contains("<原文>\n原文\n</原文>"))
        assertTrue("Do not translate" in TextTask.POLISH.prompt("Nice weather"))
        assertFalse("会被当成波兰语", TextTask.POLISH.prompt("Nice weather").contains("polish", ignoreCase = true))
    }

    @Test
    fun summarizesShortTextInOneSentence() {
        assertTrue("只写一句话" in TextTask.SUMMARIZE.prompt("运动会推迟到下周六。"))
        assertTrue("最多三个" in TextTask.SUMMARIZE.prompt("运动会推迟到下周六。".repeat(30)))
    }

    /** 原文、指令和同样长的译文要能一起放进上下文。 */
    @Test
    fun leavesRoomForTheResult() {
        for (context in listOf(1280, 2048, 4096)) {
            assertTrue(TextTask.TRANSLATE.maxTokens(context) * 2 < context)
            for (task in TextTask.entries) assertTrue(task.maxTokens(context) in 1 until context * 3 / 4)
        }
        // 与引擎的估计相同：每个汉字一个 token，英文每个字符 0.4 个，每条消息另加 8 个
        for (task in TextTask.entries) for (text in listOf("中", "a")) {
            val tokens = task.prompt(text).sumOf { if (it.code < 0x80) 0.4 else 1.0 } + 8
            assertTrue("$task $tokens", tokens <= 120)
        }
    }
}
