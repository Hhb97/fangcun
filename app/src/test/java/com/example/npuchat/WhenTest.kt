package com.example.npuchat

import com.example.npuchat.When.Alarm
import com.example.npuchat.When.Moment
import java.time.LocalDate
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 假设现在是 2026-12-28 星期一 10:50。 */
class WhenTest {
    private val now = LocalDateTime.parse("2026-12-28T10:50")
    private val today: LocalDate = now.toLocalDate()

    @Test
    fun understandsDates() {
        for ((text, expected) in listOf(
            "今天" to "2026-12-28", "明天下午" to "2026-12-29", "后天" to "2026-12-30", "大后天" to "2026-12-31",
            "周五" to "2027-01-01", "这周日" to "2027-01-03", "下周三下午两点" to "2027-01-06", "下下周一" to "2027-01-11", "星期天" to "2027-01-03",
            "1月5号晚上" to "2027-01-05", "十二月三十一号" to "2026-12-31", "30号" to "2026-12-30", "5号" to "2027-01-05",
            "下个月3号" to "2027-01-03", "三天后" to "2026-12-31", "2027-02-01" to "2027-02-01",
        )) assertEquals(text, LocalDate.parse(expected), When.date(text, today))
        for (text in listOf("下午三点", "过几天", "2月30号", "25分钟")) assertNull(text, When.date(text, today))
        // 周四时说“周三”，是下周三
        assertEquals(LocalDate.parse("2027-01-06"), When.date("周三", LocalDate.parse("2026-12-31")))
    }

    private fun event(text: String) = When.event(text, now)

    @Test
    fun understandsEventTimes() {
        for ((text, expected) in listOf(
            "明天下午3点" to "2026-12-29T15:00", "后天上午十点" to "2026-12-30T10:00", "1月5号晚上7点半" to "2027-01-05T19:30",
            "下周三下午两点" to "2027-01-06T14:00", "今天晚上8点" to "2026-12-28T20:00", "周六中午12点" to "2027-01-02T12:00",
            "明天中午1点" to "2026-12-29T13:00", "明天14:30" to "2026-12-29T14:30", "明天上午9点一刻" to "2026-12-29T09:15",
            "明天早上8点05分" to "2026-12-29T08:05", "今晚12点" to "2026-12-29T00:00", "明天下午十二点半" to "2026-12-29T12:30",
            "明天凌晨2点" to "2026-12-29T02:00", "早上9点" to "2026-12-29T09:00",
        )) assertEquals(text, Moment(LocalDateTime.parse(expected)), event(text))
        assertEquals("没说早晚", Moment(LocalDateTime.parse("2026-12-29T15:00"), LocalDateTime.parse("2026-12-29T03:00")), event("明天3点"))
        assertEquals(Moment(LocalDateTime.parse("2026-12-29T09:00"), LocalDateTime.parse("2026-12-29T21:00")), event("明天9点"))
        assertEquals("只说了哪天", Moment(LocalDateTime.parse("2027-01-01T00:00"), allDay = true), event("周五"))
        for (text in listOf("过几天", "明天七八点", "明天差五分八点", "明天25点", "明天8点70分")) assertNull(text, event(text))
    }

    private fun alarm(text: String) = When.alarm(text, now)
    private fun rings(at: String, other: String? = null) = Alarm.Rings(Moment(LocalDateTime.parse(at), other?.let(LocalDateTime::parse)))

    @Test
    fun understandsAlarms() {
        assertEquals(rings("2026-12-29T07:00"), alarm("明早7点"))
        assertEquals(rings("2026-12-28T22:30"), alarm("晚上十点半"))
        assertEquals("已经过了的钟点是明天", rings("2026-12-29T09:30"), alarm("早上9点半"))
        assertEquals("没说早晚，先给最近的", rings("2026-12-28T18:15", "2026-12-29T06:15"), alarm("六点一刻"))
        assertEquals("明天 7 点是早上，晚上 7 点设不到", rings("2026-12-29T07:00"), alarm("明天7点"))
        assertEquals(rings("2026-12-29T00:00"), alarm("晚上12点"))
        assertEquals("后天的设不了，设了明天就会响", Alarm.OutOfReach(LocalDateTime.parse("2026-12-30T08:00")), alarm("后天早上8点"))
        assertEquals("今天的已经过了", Alarm.OutOfReach(LocalDateTime.parse("2026-12-28T09:00")), alarm("今天上午9点"))
        assertNull(alarm("过一会儿"))
        assertTrue(When.repeats("每天早上7点"))
        assertFalse(When.repeats("明早7点"))
    }

    @Test
    fun understandsDurations() {
        for ((text, expected) in listOf(
            "25分钟" to 1500, "三分钟" to 180, "90秒" to 90, "半小时" to 1800, "半个小时" to 1800, "一个半小时" to 5400, "1.5小时" to 5400,
            "两小时三十分" to 9000, "1小时10分钟" to 4200, "一刻钟" to 900, "三分半" to 210, "两个小时" to 7200, "1 分 30 秒" to 90, "二十五分钟后" to 1500, "一小时半" to 5400,
        )) assertEquals(text, expected, When.seconds(text))
        for (text in listOf("一会儿", "两天", "30小时", "0分钟", "十几分钟半")) assertNull(text, When.seconds(text))
    }

    /** 模型只抄了一半时要能看出来。 */
    @Test
    fun noticesPartialCopies() {
        for ((part, question) in listOf(
            "明早7点" to "明早7点叫我起床", "25分钟" to "倒计时25分钟", "一个半小时" to "一个半小时后提醒我关火", "下周三下午两点" to "下周三下午两点体检，帮我安排上",
            "1月5号晚上7点半" to "1月5号晚上7点半同学聚会，记一下", "9点半" to "明天上午10点开会记到日历，再定个9点半的闹钟", "六点一刻" to "帮我定个六点一刻的闹钟", "半小时" to "半小时后叫我",
        )) assertTrue("$part / $question", When.copied(part, question))
        for ((part, question) in listOf(
            "30分钟" to "一个半小时后提醒我关火", "半小时" to "一个半小时后提醒我关火", "六点" to "帮我定个六点一刻的闹钟", "三点" to "下午三点半提醒我喝水",
            "三点半" to "下午三点半提醒我喝水", "周三下午两点" to "下周三下午两点体检", "后天上午" to "大后天上午开会", "下午3点" to "明天下午3点开会", "5分钟" to "倒计时25分钟", "" to "你好",
        )) assertFalse("$part / $question", When.copied(part, question))
    }

    @Test
    fun describesTimes() {
        assertEquals("明天 12月29日 周二 07:00", When.describe(LocalDateTime.parse("2026-12-29T07:00"), today))
        assertEquals("2027年1月5日 周二 19:30", When.describe(LocalDateTime.parse("2027-01-05T19:30"), today))
        assertEquals("1 小时 30 分钟", When.describe(5400))
        assertEquals("90 秒是 1 分钟 30 秒", "1 分钟 30 秒", When.describe(90))
    }
}
