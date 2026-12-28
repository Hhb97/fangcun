package com.example.npuchat

import com.example.npuchat.AssistantTools.Call
import com.example.npuchat.AssistantTools.Step
import com.example.npuchat.When.Moment
import java.time.LocalDate
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantToolsTest {
    private val now = LocalDateTime.parse("2026-12-28T10:50")

    private fun step(question: String, name: String, vararg arguments: Pair<String, Any?>) = AssistantTools.step(Call(name, mapOf(*arguments)), question, now)

    private fun at(text: String) = LocalDateTime.parse(text)

    @Test
    fun turnsCallsIntoSteps() {
        assertEquals(Step.SetAlarm(Moment(at("2026-12-29T07:00")), "明早7点叫我起床", false), step("明早7点叫我起床", "set_alarm", "time" to "明早7点"))
        assertEquals(Step.SetTimer(1500, "倒计时25分钟", false), step("倒计时25分钟", "set_timer", "duration" to "25分钟"))
        assertEquals(
            Step.AddEvent("体检", Moment(at("2027-01-06T14:00")), false),
            step("下周三下午两点体检，帮我安排上", "add_event", "title" to "体检", "time" to "下周三下午两点"),
        )
        assertEquals(Step.ListEvents(LocalDate.parse("2026-12-30")), step("后天忙不忙", "list_events", "date" to "后天"))
        assertEquals(Step.Flashlight(false), step("关灯", "set_flashlight", "on" to false))
        assertEquals(Step.PhoneStatus, step("还剩多少电", "get_phone_status"))
        assertEquals(Step.OpenApp("微信"), step("打开微信", "open_app", "name" to "微信"))
    }

    /** 这几个是模型真的犯过的错。 */
    @Test
    fun warnsWhenTheTimeWasNotCopiedExactly() {
        assertTrue((step("一个半小时后提醒我关火", "set_timer", "duration" to "30分钟") as Step.SetTimer).doubtful)
        assertTrue((step("帮我定个六点一刻的闹钟", "set_alarm", "time" to "06:00") as Step.SetAlarm).doubtful)
    }

    @Test
    fun refusesWhatItCannotDoRight() {
        fun reason(step: Step) = (step as Step.Unable).reason
        assertTrue("重复" in reason(step("每天早上7点叫我", "set_alarm", "time" to "早上7点")))
        assertTrue("加到日历" in reason(step("后天早上8点叫我", "set_alarm", "time" to "后天早上8点")))
        assertTrue("过了" in reason(step("今天上午9点叫我", "set_alarm", "time" to "今天上午9点")))
        assertTrue("没听懂" in reason(step("过会儿叫我", "set_timer", "duration" to "过会儿")))
        assertTrue(step("开灯", "set_flashlight") is Step.Unable)
        assertTrue(step("转账", "send_money", "to" to "x") is Step.Unable)
        assertTrue(step("打开", "open_app", "name" to null) is Step.Unable)
    }

    @Test
    fun asksForMoreOnlyWhenThereMayBeMore() {
        for (text in listOf("把手电筒关了，然后打开音乐", "打开手电筒再倒计时5分钟", "先关灯 然后睡觉")) assertTrue(text, AssistantTools.mayHaveMore(text))
        for (text in listOf("明早7点叫我起床", "打开微信。", "现在几点了？")) assertFalse(text, AssistantTools.mayHaveMore(text))
    }

    @Test
    fun findsApps() {
        val apps = listOf("微信", "企业微信", "相机", "高德地图", "百度地图", "设置", "QQ音乐", "时钟").map { it to it }
        fun find(name: String) = AssistantTools.findApps(name, apps).map { it.first }
        assertEquals("完全一样的优先", listOf("微信"), find("微信"))
        assertEquals(listOf("相机"), find("照相机"))
        assertEquals("有几个就让用户选", listOf("高德地图", "百度地图"), find("地图"))
        assertEquals(listOf("QQ音乐"), find("qq音乐"))
        assertEquals(listOf("时钟"), find("闹钟"))
        assertEquals(emptyList<String>(), find("抖音"))
        assertTrue(AssistantTools.isSameApp("地图", "高德地图"))
        assertFalse("没装时不能直接打开名字相近的", AssistantTools.isSameApp("网易云音乐", "音乐"))
    }

    @Test
    fun describesToolsAsJson() {
        assertEquals("你是手机助手。", AssistantTools.system(now.toLocalDate()).take(7))
        assertTrue(AssistantTools.system(now.toLocalDate()).endsWith("今天是 2026-12-28，星期一。"))
        assertEquals(8, AssistantTools.descriptions.size)
        assertFalse(AssistantTools.descriptions.any { "\n" in it })
    }
}
