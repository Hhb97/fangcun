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
        assertNull("没说周六还是周日，不能当成明天", alarm("周末早上9点"))
        assertTrue(When.repeats("每天早上7点"))
        assertFalse(When.repeats("明早7点"))
    }

    @Test
    fun understandsDurations() {
        for ((text, expected) in listOf(
            "25分钟" to 1500, "三分钟" to 180, "90秒" to 90, "半小时" to 1800, "半个小时" to 1800, "一个半小时" to 5400, "1.5小时" to 5400,
            "两小时三十分" to 9000, "1小时10分钟" to 4200, "一刻钟" to 900, "三分半" to 210, "两个小时" to 7200, "俩小时" to 7200, "1 分 30 秒" to 90, "二十五分钟后" to 1500, "一小时半" to 5400,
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
    fun understandsRepeats() {
        for ((text, expected) in listOf(
            "每天早上8点" to "1234567", "天天晚上10点" to "1234567", "每晚十点半" to "1234567", "每个早上7点" to "1234567", "每一天7点" to "1234567", "工作日早上7点" to "12345", "周一到周五早上7点" to "12345",
            "每周三下午两点" to "3", "每周一三五早上7点" to "135", "每周二和周四晚上8点" to "24", "每个周末上午9点" to "67", "每周一、三、五早上7点" to "135",
            "每周日早上9点" to "7", "周六到周日" to "67", "周五到周一" to "1567", "每周三四点" to "3", "每周三三点半" to "3", "每周一十点" to "1", "每个星期天10点" to "7", "周一三五早上7点" to "135", "周二和周四晚上8点" to "24",
        )) assertEquals(text, expected.map { it.digitToInt() }, When.days(text))
        for (text in listOf("明早7点", "每个月1号", "每两天", "每隔一天早上8点", "每周提醒我", "每年1月1日", "每小时", "每10分钟", "隔天早上8点", "除了周日每天7点")) assertNull(text, When.days(text))
        for (text in listOf("每天早上7点", "周一到周五7点", "工作日")) assertTrue(text, When.repeats(text))
        for (text in listOf("明早7点", "下周三", "周一早上", "周三四点", "周五五点半", "周三十点", "下周一一点")) assertFalse(text, When.repeats(text))
    }

    private fun repeating(text: String) = When.repeating(text, When.days(text)!!, now)!!
    private fun at(text: String) = LocalDateTime.parse(text)

    @Test
    fun findsTheNextRepeat() {
        assertEquals("今天 8 点已经过了", When.Repeating((1..7).toList(), Moment(at("2026-12-29T08:00"))), repeating("每天早上8点"))
        assertEquals(When.Repeating((1..7).toList(), Moment(at("2026-12-28T22:30"))), repeating("每晚十点半"))
        assertEquals("没说早晚，5 点以后先当上午", Moment(at("2026-12-29T08:00"), at("2026-12-28T20:00")), repeating("每天8点").moment)
        assertEquals("3 点先当下午", Moment(at("2026-12-28T15:00"), at("2026-12-29T03:00")), repeating("每天3点").moment)
        assertEquals("周三的四点", When.Repeating(listOf(3), Moment(at("2026-12-30T16:00"), at("2026-12-30T04:00"))), repeating("每周三四点"))
        assertEquals("今天是周一，但已经过了，是下周一", at("2027-01-04T09:00"), repeating("每周一上午9点").moment.at)
        assertEquals("周五晚上 12 点是周六", When.Repeating(listOf(6), Moment(at("2027-01-02T00:00"))), repeating("每周五晚上12点"))
        assertNull(When.repeating("每天早上", (1..7).toList(), now))
    }

    private fun changed(text: String, old: String, allDay: Boolean = false) = When.changed(text, Moment(at(old), allDay = allDay), now)

    @Test
    fun changesTimes() {
        val old = "2026-12-29T15:00"
        for ((text, expected) in listOf(
            "改到后天" to "2026-12-30T15:00", "改成下午4点" to "2026-12-29T16:00", "改到周五上午十点" to "2027-01-01T10:00", "推迟半小时" to "2026-12-29T15:30",
            "提前一小时" to "2026-12-29T14:00", "晚20分钟" to "2026-12-29T15:20", "早一个小时" to "2026-12-29T14:00", "推迟一天" to "2026-12-30T15:00", "往后推一周" to "2027-01-05T15:00", "推迟两个小时" to "2026-12-29T17:00",
            "改成晚上8点半" to "2026-12-29T20:30", "推迟到下周三" to "2027-01-06T15:00",
        )) assertEquals(text, Moment(at(expected)), changed(text, old))
        assertEquals("没说早晚，和原来一样是下午", Moment(at("2026-12-29T16:00"), at("2026-12-29T04:00")), changed("改成4点", old))
        assertEquals("“早点”不算几点", at("2026-12-28T22:00"), changed("早点吧，十点", "2026-12-28T22:30")!!.at)
        assertEquals("原来是早上", Moment(at("2026-12-29T08:00"), at("2026-12-29T20:00")), changed("改成8点", "2026-12-29T07:00"))
        assertEquals("提前到几点，不是提前多久", at("2026-12-29T14:00"), changed("提前到两点", old)!!.at)
        assertEquals("全天的改日期还是全天", Moment(at("2026-12-31T00:00"), allDay = true), changed("改到大后天", "2026-12-30T00:00", allDay = true))
        assertEquals("全天的改成有钟点的", at("2026-12-30T15:00"), changed("改成3点", "2026-12-30T00:00", allDay = true)!!.at)
        for (text in listOf("改一下", "晚一点", "早点", "再往前一点", "短一点", "别提前，推迟半小时", "改成别的", "推迟一会儿", "换个标题", "挪到明天下午")) assertNull(text, changed(text, old))
        assertNull(changed("推迟半小时", "2026-12-30T00:00", allDay = true))
    }

    @Test
    fun changesRepeats() {
        val old = When.Repeating((1..7).toList(), Moment(at("2026-12-29T08:00")))
        fun change(text: String) = When.changed(text, old, now)
        assertEquals(Moment(at("2026-12-29T09:00"), at("2026-12-28T21:00")), change("改成9点")!!.moment)
        assertEquals(When.Repeating((1..5).toList(), Moment(at("2026-12-29T08:00"))), change("改成工作日"))
        assertEquals(When.Repeating(listOf(3), Moment(at("2026-12-30T19:00"))), change("改成每周三晚上7点"))
        assertEquals(at("2026-12-29T08:30"), change("推迟半小时")!!.moment.at)
        assertEquals((1..5).toList(), change("周末不用响")!!.days)
        assertEquals(listOf(1, 2, 4, 5, 6, 7), change("每周三就别响了")!!.days)
        assertEquals(listOf(6, 7), change("只留周末的就好")!!.days)
        assertNull("一天都不剩", change("每天都别响了"))
        assertEquals("没说“每”，也是每周", listOf(1, 3, 5), change("改成周一三五")!!.days)
        assertEquals(When.Repeating(listOf(3), Moment(at("2026-12-30T08:00"))), change("改成周三"))
        for (text in listOf("推迟一天", "改成每个月", "随便")) assertNull(text, change(text))
    }

    @Test
    fun understandsLengths() {
        for ((text, expected) in listOf("提前半小时" to 1800L, "10分钟" to 600L, "一天" to 86400L, "两天" to 172800L, "一个星期" to 604800L, "一个小时" to 3600L)) assertEquals(text, expected, When.length(text))
        for (text in listOf("没说", "一天半", "一会儿", "0天")) assertNull(text, When.length(text))
    }

    @Test
    fun describesTimes() {
        assertEquals("每天", When.describe((1..7).toList()))
        assertEquals("周一到周五", When.describe((1..5).toList()))
        assertEquals("每周一、三、日", When.describe(listOf(1, 3, 7)))
        assertEquals("明天 12月29日 周二 07:00", When.describe(LocalDateTime.parse("2026-12-29T07:00"), today))
        assertEquals("2027年1月5日 周二 19:30", When.describe(LocalDateTime.parse("2027-01-05T19:30"), today))
        assertEquals("1 小时 30 分钟", When.describe(5400))
        assertEquals("90 秒是 1 分钟 30 秒", "1 分钟 30 秒", When.describe(90))
    }
}
