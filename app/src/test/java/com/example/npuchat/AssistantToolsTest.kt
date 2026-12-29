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
        assertTrue("只会设" in reason(step("每个月1号早上7点叫我", "set_alarm", "time" to "早上7点")))
        assertTrue("只会设" in reason(step("每两天早上7点叫我", "set_alarm", "time" to "每两天早上7点")))
        assertTrue("重复" in reason(step("每周一上午9点开会，加到日历", "add_event", "title" to "开会", "time" to "每周一上午9点")))
        assertTrue("加到日历" in reason(step("后天早上8点叫我", "set_alarm", "time" to "后天早上8点")))
        assertTrue("过了" in reason(step("今天上午9点叫我", "set_alarm", "time" to "今天上午9点")))
        assertTrue("没听懂" in reason(step("过会儿叫我", "set_timer", "duration" to "过会儿")))
        assertTrue(step("开灯", "set_flashlight") is Step.Unable)
        assertTrue(step("转账", "send_money", "to" to "x") is Step.Unable)
        assertTrue(step("打开", "open_app", "name" to null) is Step.Unable)
    }

    private fun days(question: String, time: String) = (step(question, "set_alarm", "time" to time) as Step.SetAlarm).let { it.days.joinToString("") to it.moment.at.toString() }

    @Test
    fun setsRepeatingAlarms() {
        assertEquals("1234567" to "2026-12-29T08:00", days("每天早上8点提醒我吃药", "每天早上8点"))
        assertEquals("模型漏抄了“每天”", "1234567" to "2026-12-29T08:00", days("每天早上8点提醒我吃药", "早上8点"))
        assertEquals("模型漏抄了“每”", "3" to "2026-12-30T08:00", days("每周三早上8点叫我", "周三早上8点"))
        assertEquals("1234567" to "2026-12-29T08:00", days("每天都要吃药，早上8点提醒我", "早上8点"))
        assertEquals("一句话里别的事重复，不算这个", "" to "2026-12-29T07:00", days("明早7点叫我，再设一个每天晚上10点的闹钟", "明早7点"))
        assertEquals("1234567" to "2026-12-28T22:00", days("明早7点叫我，再设一个每天晚上10点的闹钟", "晚上10点"))
        for (copy in listOf("每周一三五早上7点", "周一、周三、周五早上7点")) assertFalse((step("每周一三五早上7点叫我", "set_alarm", "time" to copy) as Step.SetAlarm).doubtful)
        assertEquals("模型把“工作日”写成了“明天”", "12345" to "2026-12-29T06:30", days("工作日早上六点半叫我", "明天早上六点半"))
        assertTrue("抄错了几点", (step("每天早上8点叫我", "set_alarm", "time" to "早上9点") as Step.SetAlarm).doubtful)
    }

    private fun change(last: Step, text: String) = AssistantTools.change(last, Step.ChangeLast(text), now)

    @Test
    fun changesTheLastOne() {
        val alarm = Step.SetAlarm(Moment(at("2026-12-29T07:00")), "明早7点叫我起床", false)
        assertEquals(at("2026-12-29T08:00"), (change(alarm, "改成8点") as Step.SetAlarm).moment.at)
        assertEquals("备注写明改过", "明早7点叫我起床（改成8点）", (change(alarm, "改成8点") as Step.SetAlarm).label)
        assertEquals("明早7点叫我起床（改成9点）", (change(change(alarm, "改成8点"), "改成9点") as Step.SetAlarm).label)
        assertEquals(at("2026-12-29T06:30"), (change(alarm, "提前半小时") as Step.SetAlarm).moment.at)
        assertEquals("“太早”是原因，不是要提前", at("2026-12-29T07:30"), (change(alarm, "太早了，晚半个小时") as Step.SetAlarm).moment.at)
        assertEquals("不是明天，是今天", at("2026-12-28T19:00"), (change(alarm, "不是明早，是今晚七点") as Step.SetAlarm).moment.at)
        assertEquals("系统闹钟设不到后天", true, (change(alarm, "改到后天") as Step.Unable).reason.contains("加到日历"))
        assertEquals("改成重复的", (1..7).toList(), (change(alarm, "改成每天") as Step.SetAlarm).days)
        val evening = Step.SetAlarm(Moment(at("2026-12-28T22:30")), "晚上十点半提醒我吃药", false)
        assertEquals(at("2026-12-28T23:00"), (change(evening, "改成11点") as Step.SetAlarm).moment.at)
        val timer = Step.SetTimer(1500, "倒计时25分钟", false)
        assertEquals(1800, (change(timer, "改成半小时") as Step.SetTimer).seconds)
        assertEquals(1800, (change(timer, "再加5分钟") as Step.SetTimer).seconds)
        assertEquals(1200, (change(timer, "减5分钟") as Step.SetTimer).seconds)
        assertTrue(change(timer, "减一小时") is Step.Unable)
        val event = Step.AddEvent("和客户开会", Moment(at("2026-12-29T15:00")), false)
        assertEquals(at("2026-12-29T16:00"), (change(event, "改成4点") as Step.AddEvent).moment.at)
        for (text in listOf("换到后天", "改到后天同一时间")) assertEquals(Moment(at("2026-12-30T15:00")), (change(event, text) as Step.AddEvent).moment)
        assertTrue(change(event, "改成每周") is Step.Unable)
        assertTrue(change(event, "随便改改") is Step.Unable)
        val reminder = Step.SetAlarm(Moment(at("2026-12-29T09:30")), "10:00 部门例会", false, eventAt = at("2026-12-29T10:00"))
        assertEquals("从日程开始往前算", at("2026-12-29T09:00"), (change(reminder, "改成提前一小时") as Step.SetAlarm).moment.at)
        assertEquals("再提前是从现在的提醒算", at("2026-12-29T09:20"), (change(reminder, "再提前10分钟") as Step.SetAlarm).moment.at)
    }

    @Test
    fun picksTheEvent() {
        val events = listOf("交周报", "部门例会", "见客户", "项目会", "体检").map { it to it }
        fun pick(wanted: String) = AssistantTools.pick(wanted, events).let { picked -> picked.events.first().first.takeIf { picked.sure } }
        for ((wanted, expected) in listOf(
            "第一个会" to "部门例会", "第二个会" to "项目会", "最后一个会" to "项目会", "开会" to "部门例会", "体检" to "体检", "见客户的事" to "见客户", "项目会" to "项目会",
            "第一个日程" to "交周报", "" to "交周报", "没说" to "交周报", "最早的会议" to "部门例会", "第三个会" to null, "看电影" to null,
        )) assertEquals(wanted, expected, pick(wanted))
        assertEquals("其他的留给用户换", 5, AssistantTools.pick("体检", events).events.size)
    }

    private val recent = listOf("日程 · 和客户开会", "闹钟 · 明天 12月29日 周二 07:00明早7点叫我起床")

    /** 接着上一句改的，不用问模型。 */
    @Test
    fun knowsChanges() {
        for (text in listOf(
            "改成4点", "推迟半小时", "换到后天", "不对，是下午3点", "改成晚上8点半吧", "提前20分钟", "改到下周三", "再加5分钟", "改成每天", "改成六点半", "晚一个小时", "还是改成10分钟吧",
            "时间改到周五上午九点", "往后推一刻钟", "麻烦把刚才那个闹钟改成8点", "晚一点吧", "和客户开会改到后天", "提前一刻钟", "改成每周一三五", "改成工作日早上7点", "推迟一个小时", "说错了，是二十分钟", "改到后天同一时间", "不是明早，是今晚七点", "晚俩小时", "多给我十分钟", "减掉五分钟", "往后拖一个半小时", "时间不变，日期换成下周二", "周末不用响", "只要周一到周六", "早点吧，十点", "再往前一点",
        )) {
            assertEquals(text, Step.ChangeLast(text), AssistantTools.direct(text, recent, now))
            if ("客户" !in text) assertEquals("没有刚才的，也不用问模型：$text", Step.ChangeLast(text), AssistantTools.direct(text, emptyList(), now))
        }
        assertEquals("前半句只是原因", Step.ChangeLast("晚半个小时"), AssistantTools.direct("客户说有事，晚半个小时", recent, now))
        assertEquals(Step.ChangeLast("不够，要1个小时"), AssistantTools.direct("不够，要1个小时", recent, now))
        assertEquals(Step.ChangeLast("客户说要早一个小时"), AssistantTools.direct("客户说要早一个小时，帮我改下", recent, now))
        for (text in listOf(
            "太早了，换首歌", "后天早上九点加个日程，去换驾照", "刚才那个笑话不好笑，换一个", "再来一个", "晚半个小时，再打开微信",
            "明早7点叫我起床", "改变世界的人有哪些", "推迟退休是什么意思", "怎么把照片改成黑白的", "把这句话改成英文：你好", "再设一个8点的闹钟", "换个话题", "再见", "不对", "还有多少天过年", "倒计时25分钟",
            "晚上8点提醒我吃药", "打开微信", "明天开会改到几号了", "体检改到后天", "再倒计时5分钟然后打开微信", "多少分钟",
        )) assertEquals(text, null, AssistantTools.direct(text, recent, now))
    }

    /** “提前多久提醒我”，要看刚才说的是什么。 */
    @Test
    fun knowsWhatToRemindAbout() {
        val alarm = recent.drop(1)
        val event = recent.take(1)
        for (text in listOf("提前20分钟提醒我", "提前10分钟叫我起床")) assertEquals(text, Step.ChangeLast(text), AssistantTools.direct(text, alarm, now))
        assertEquals("刚说的是日程，不能把日程提前", before("", 1200), AssistantTools.direct("提前20分钟提醒我", event, now))
        assertEquals("说了别的日程，就不是改刚才的", before("会", 600, "2026-12-28", 12..17), AssistantTools.direct("下午的会提前10分钟提醒我", recent, now))
        assertEquals(before("体检", 600), AssistantTools.direct("体检提前10分钟提醒我", alarm, now))
    }

    private fun before(event: String, seconds: Long, date: String? = null, hours: IntRange? = null) = Step.RemindBefore(date?.let(LocalDate::parse), event, seconds, hours)

    /** 会前提醒也不用问模型。 */
    @Test
    fun knowsReminders() {
        for ((text, expected) in listOf(
            "看看明天第一个会是几点，提前半小时提醒我" to before("第一个会", 1800, "2026-12-29"), "明天开会前15分钟提醒我" to before("开会", 900, "2026-12-29"), "体检前一天提醒我" to before("体检", 86400),
            "见客户之前半小时叫我" to before("见客户", 1800), "下午的会提前10分钟提醒我" to before("会", 600, "2026-12-28", 12..17), "周五最后一个会之前提醒我，提前20分钟" to before("最后一个会", 1200, "2027-01-01"),
            "明天例会之前一刻钟提醒我" to before("例会", 900, "2026-12-29"), "面试前一小时叫我" to before("面试", 3600), "今天最后一个会提前5分钟叫我" to before("最后一个会", 300, "2026-12-28"),
        )) assertEquals(text, expected, AssistantTools.direct(text, emptyList(), now))
        assertEquals(
            "说了几点的，不用去日历里找", Step.SetAlarm(Moment(at("2026-12-29T09:30")), "10:00 开会", false, eventAt = at("2026-12-29T10:00")),
            AssistantTools.direct("明天上午10点开会，提前半小时提醒我", emptyList(), now),
        )
        for (text in listOf("每天开会前10分钟提醒我", "每周三的例会提前半小时叫我")) assertTrue(text, AssistantTools.direct(text, emptyList(), now) is Step.Unable)
        for (text in listOf("半小时后叫我", "会前要准备什么", "开会迟到了怎么道歉", "怎么提前半小时叫醒自己", "打开手电筒，开会前10分钟提醒我", "明早7点叫我，开会前半小时也提醒我", "明天下午3点开会，加到日历，提前半小时提醒我")) {
            assertEquals(text, null, AssistantTools.direct(text, emptyList(), now))
        }
    }

    private fun cases() = checkNotNull(javaClass.getResource("/assistant_cases.tsv")).readText().lines().filter { it.isNotBlank() }.map { it.split('\t') }

    /** 请不知道规则的人另外写的说法，看改成的结果对不对。 */
    @Test
    fun changesAsOthersWouldSayIt() {
        val wrong = cases().filter { it[0] == "change" }.mapNotNull { (_, text, kind, old, extra, expected) ->
            val last = when (kind) {
                "alarm" -> Step.SetAlarm(Moment(at(old)), "叫我", false, extra.map { it.digitToInt() })
                "timer" -> Step.SetTimer(old.toInt(), "计时", false)
                else -> Step.AddEvent(extra, Moment(at(old)), false)
            }
            val name = when (last) {
                is Step.AddEvent -> "日程 · $extra"
                is Step.SetAlarm -> "闹钟 · 叫我"
                else -> "倒计时 · 计时"
            }
            val found = (AssistantTools.direct(text, listOf(name), now) as? Step.ChangeLast)?.let { AssistantTools.change(last, it, now) }
            val got = when (found) {
                is Step.SetAlarm -> "${found.moment.at}" + if (found.days.isEmpty()) "" else " ${found.days.joinToString("")}"
                is Step.AddEvent -> "${found.moment.at}"
                is Step.SetTimer -> "${found.seconds}"
                is Step.Unable -> "没听懂"
                else -> "没认出来"
            }
            if (got == expected) null else "$text：$got，应该是 $expected"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun remindsAsOthersWouldSayIt() {
        val wrong = cases().filter { it[0] == "remind" }.mapNotNull { (_, text, seconds, date, event) ->
            val found = AssistantTools.direct(text, emptyList(), now) as? Step.RemindBefore
            if (found != null && "${found.seconds}" == seconds && "${found.date}" == date && (event in found.event || found.event in event)) null else "$text：$found"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    /** 意思不同但有相同字眼的话，都要交给模型。刚设过闹钟和日程时也一样。 */
    @Test
    fun leavesOtherTalkToTheModel() {
        val wrong = cases().filter { it[0] == "other" }.map { it[1] }.filter { text -> listOf(emptyList(), recent).any { AssistantTools.direct(text, it, now) != null } }
        assertEquals(emptyList<String>(), wrong)
    }

    private operator fun <T> List<T>.component6() = this[5]

    /** 和别的事一起说时，模型会把“开会前10分钟”当成倒计时10分钟。 */
    @Test
    fun fixesRemindersTheModelMisread() {
        assertEquals(before("开会", 600), step("打开手电筒，开会前10分钟提醒我", "set_timer", "duration" to "10分钟"))
        assertEquals(before("开会", 1800), step("明早7点叫我，开会前半小时提醒我", "set_alarm", "time" to "开会前半小时"))
        assertEquals("也可能当成加日程", before("例会", 600, "2026-12-29"), step("打开手电筒，明天例会前10分钟提醒我", "add_event", "title" to "例会", "time" to "明天"))
        val event = "明天下午3点开会，加到日历，提前半小时提醒我"
        assertEquals("日程自己带提醒", Step.AddEvent("开会", Moment(at("2026-12-29T15:00")), false, 30), step(event, "add_event", "title" to "开会", "time" to "明天下午3点"))
        val both = listOf(step(event, "add_event", "title" to "开会", "time" to "明天下午3点"), step(event, "set_timer", "duration" to "半小时"))
        assertEquals("日程会提醒，就不用再设一个", listOf(both[0]), both.filterNot { AssistantTools.isRepeated(it, both) })
        assertEquals("模型连时长也写错了", before("", 1800), step(event, "set_timer", "duration" to "3小时"))
        assertEquals("没说提前多久的照旧", 10, (step("明天下午3点开会，加到日历", "add_event", "title" to "开会", "time" to "明天下午3点") as Step.AddEvent).remindMinutes)
        assertEquals("另一件事照旧", at("2026-12-29T07:00"), (step("明早7点叫我，开会前半小时提醒我", "set_alarm", "time" to "明早7点") as Step.SetAlarm).moment.at)
        assertEquals(300, (step("倒计时5分钟，开会前半小时提醒我", "set_timer", "duration" to "5分钟") as Step.SetTimer).seconds)
    }

    @Test
    fun remindsBeforeEvents() {
        fun reminder(start: String, seconds: Long) = AssistantTools.reminder("例会", at(start), before("会", seconds), now)
        assertEquals(Step.SetAlarm(Moment(at("2026-12-29T09:30")), "10:00 例会", false, eventAt = at("2026-12-29T10:00")), reminder("2026-12-29T10:00", 1800))
        assertEquals("闹钟设不到的加日程", Step.AddEvent("提醒：例会", Moment(at("2027-01-04T09:30")), false, 0, at("2027-01-04T10:00")), reminder("2027-01-04T10:00", 1800))
        assertTrue("来不及了", reminder("2026-12-28T11:00", 1800) is Step.Unable)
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
