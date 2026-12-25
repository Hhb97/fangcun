package com.example.npuchat

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTest {
    @Test
    fun groupsByDate() {
        val zone = ZoneId.of("Asia/Shanghai")
        val today = LocalDate.of(2026, 3, 1)
        fun group(time: LocalDateTime) = HistoryDrawer.group(time.atZone(zone).toInstant().toEpochMilli(), today, zone)
        assertEquals("今天", group(LocalDateTime.of(2026, 3, 1, 0, 0)))
        assertEquals("昨天", group(LocalDateTime.of(2026, 2, 28, 23, 59)))
        assertEquals("过去 7 天", group(LocalDateTime.of(2026, 2, 23, 12, 0)))
        assertEquals("更早", group(LocalDateTime.of(2026, 2, 22, 12, 0)))
    }

    @Test
    fun searchesTitleAndMessages() {
        val chat = Chat(messages = mutableListOf(Message(true, "怎么写 Java"), Message(false, "用冒泡排序", done = true)))
        assertTrue(chat.matches(""))
        assertTrue(chat.matches("java"))
        assertTrue(chat.matches("冒泡"))
        assertFalse(chat.matches("python"))
        chat.customTitle = "算法笔记"
        assertEquals("算法笔记", chat.title)
        assertTrue(chat.matches("笔记"))
    }

    @Test
    fun knowsWhichRepliesWereInterrupted() {
        fun reply(text: String, note: String) = Message(false, text, note, done = true).interrupted
        assertFalse(reply("好的", "首字 200 毫秒 · 约 20 token/秒"))
        assertFalse(reply("好的", ""))
        assertTrue(reply("好的", "已停止"))
        assertTrue(reply("", ""))
        assertFalse(Message(false, "正在写").interrupted)
        assertFalse(Message(true, "提问").interrupted)
    }

    @Test
    fun readsPlainText() = assertEquals(
        "步骤\n先运行 ls 再看结果\n1. main 函数\n（代码略）",
        Markdown.plain("## 步骤\n* 先运行 `ls` **再看**结果\n1. **`main` 函数**\n```sh\nls\n```"),
    )
}
