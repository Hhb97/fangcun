package com.example.npuchat

import com.example.npuchat.ChatEngine.Question
import com.example.npuchat.ChatEngine.Turn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactionTest {
    @Test
    fun keepsRecentTurnsThatFit() {
        assertEquals(2, Compaction.keepCount(listOf(900, 100, 200), 400))
        assertEquals(0, Compaction.keepCount(listOf(100, 900), 400))
        assertEquals(3, Compaction.keepCount(listOf(100, 100, 100), 400))
        assertEquals(0, Compaction.keepCount(emptyList(), 400))
    }

    @Test
    fun promptStaysWithinLimit() {
        val turns = List(20) { Turn(Question("第 $it 个问题，" + "说说春天。".repeat(40)), "春天来了，花开了。".repeat(60)) }
        val prompt = Compaction.prompt("用户叫小明", turns, 1200)
        assertTrue(Compaction.estimateTokens(prompt) <= 1200)
        assertTrue("小明" in prompt && "第 0 个" in prompt && "第 19 个" in prompt)
    }

    @Test
    fun shortConversationIsNotCut() {
        val prompt = Compaction.prompt("", listOf(Turn(Question("我叫小明"), "你好，小明")), 1200)
        assertTrue("用户：我叫小明\n助手：你好，小明" in prompt && "……" !in prompt && "更早" !in prompt)
    }
}
