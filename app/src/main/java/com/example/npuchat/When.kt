package com.example.npuchat

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/**
 * 把“下周三下午两点”“一个半小时”这样的说法换算成确切的时间。看不懂就返回空，不猜。
 * 让模型换算时会悄悄出错，所以模型只照抄原话，由这里来算。
 */
object When {
    /** 没说早上还是晚上时，[other] 是另一种可能，给用户选。[allDay] 表示只说了哪一天。 */
    data class Moment(val at: LocalDateTime, val other: LocalDateTime? = null, val allDay: Boolean = false)

    sealed interface Alarm {
        data class Rings(val moment: Moment) : Alarm

        /** 系统闹钟只能设到下一次出现的那个钟点，[at] 不是，设了会响错。 */
        data class OutOfReach(val at: LocalDateTime) : Alarm
    }

    private class Clock(val hour: Int, val minute: Int, val nextDay: Boolean, val ambiguous: Boolean)

    private const val NUMBER = "[0-9零〇一二两三四五六七八九十]+"
    private const val NUMBERS = "0123456789零〇一二两三四五六七八九十"
    private const val WEEK = "一二三四五六日"
    private val monthDay = Regex("($NUMBER)月($NUMBER)[号日]?")
    private val nextMonth = Regex("下个?月($NUMBER)[号日]")
    private val iso = Regex("(\\d{4})-(\\d{1,2})-(\\d{1,2})")
    private val dayOnly = Regex("(?<![0-9零〇一二两三四五六七八九十月])($NUMBER)[号日]")
    private val weekday = Regex("(下下|下|这|本)?个?(?:周|星期|礼拜)([一二三四五六日天])")
    private val daysLater = Regex("($NUMBER)天[之以]?后")
    private val time = Regex("($NUMBER)(?:[:：]([0-5][0-9])|[点时](?:钟|(半|一刻|三刻)|($NUMBER)分?)?)")

    private fun number(text: String): Int? {
        text.toIntOrNull()?.let { return it }
        fun digit(char: Char) = when (char) {
            '零', '〇' -> 0
            '两' -> 2
            else -> "一二三四五六七八九".indexOf(char).takeIf { it >= 0 }?.plus(1)
        }
        if ('十' !in text) return text.trimStart('零', '〇').ifEmpty { "零" }.singleOrNull()?.let(::digit)
        val (tens, ones) = text.split('十', limit = 2)
        val high = if (tens.isEmpty()) 1 else tens.singleOrNull()?.let(::digit) ?: return null
        val low = if (ones.isEmpty()) 0 else ones.singleOrNull()?.let(::digit) ?: return null
        return high * 10 + low
    }

    /** 没有这一天（如 2 月 30 日）时为空。 */
    private fun day(year: Int, month: Int?, day: Int?) = runCatching { LocalDate.of(year, month!!, day!!) }.getOrNull()

    /** 会重复的说法，如“每天”。系统闹钟和日历都要另外处理，第一版不支持。 */
    fun repeats(text: String) = "每" in text || "工作日" in text

    fun date(text: String, today: LocalDate): LocalDate? {
        iso.find(text)?.let { return day(number(it.groupValues[1])!!, number(it.groupValues[2]), number(it.groupValues[3])) }
        monthDay.find(text)?.let {
            val date = day(today.year, number(it.groupValues[1]), number(it.groupValues[2])) ?: return null
            return if (date < today) date.plusYears(1) else date
        }
        nextMonth.find(text)?.let { match ->
            return today.plusMonths(1).let { day(it.year, it.monthValue, number(match.groupValues[1])) }
        }
        weekday.find(text)?.let {
            val index = WEEK.indexOf(it.groupValues[2]).let { found -> if (found < 0) 6 else found }
            val week = when (it.groupValues[1]) {
                "下" -> 1L
                "下下" -> 2L
                else -> 0L
            }
            val date = today.minusDays(today.dayOfWeek.value - 1L).plusDays(week * 7 + index)
            // 没说哪一周，而这周的已经过了，就是下周
            return if (it.groupValues[1].isEmpty() && date < today) date.plusDays(7) else date
        }
        daysLater.find(text)?.let { match -> return number(match.groupValues[1])?.let { today.plusDays(it.toLong()) } }
        for ((word, days) in listOf("大后天" to 3L, "后天" to 2L, "明" to 1L, "今" to 0L)) if (word in text) return today.plusDays(days)
        dayOnly.find(text)?.let {
            val date = day(today.year, today.monthValue, number(it.groupValues[1])) ?: return null
            return if (date < today) date.plusMonths(1) else date
        }
        return null
    }

    private fun clock(text: String): Clock? {
        if ("差" in text) return null
        val match = time.find(text) ?: return null
        val (hours, colon, part, spoken) = match.destructured
        val hour = number(hours)?.takeIf { it <= 24 } ?: return null
        val minute = when {
            colon.isNotEmpty() -> colon.toInt()
            part == "半" -> 30
            part == "一刻" -> 15
            part == "三刻" -> 45
            spoken.isNotEmpty() -> number(spoken)?.takeIf { it < 60 } ?: return null
            else -> 0
        }
        if (hour > 12) return Clock(hour % 24, minute, nextDay = hour == 24, ambiguous = false)
        return when {
            // “晚上 12 点”“今晚 1 点”已经是第二天了
            Regex("晚|夜").containsMatchIn(text) ->
                if (hour in 5..11) Clock(hour + 12, minute, nextDay = false, ambiguous = false) else Clock(hour % 12, minute, nextDay = true, ambiguous = false)
            "下午" in text || "傍" in text -> Clock(hour % 12 + 12, minute, nextDay = false, ambiguous = false)
            "中午" in text -> Clock(if (hour < 5) hour + 12 else hour, minute, nextDay = false, ambiguous = false)
            "凌晨" in text -> Clock(hour % 12, minute, nextDay = false, ambiguous = false)
            Regex("早|上午|清晨").containsMatchIn(text) || hour == 0 || hour == 12 || hours.startsWith("0") ->
                Clock(hour, minute, nextDay = false, ambiguous = false)
            else -> Clock(hour, minute, nextDay = false, ambiguous = true)
        }
    }

    fun alarm(text: String, now: LocalDateTime): Alarm? {
        val clock = clock(text) ?: return null
        val date = date(text, now.toLocalDate())
        fun next(hour: Int): LocalDateTime {
            val today = now.toLocalDate().atTime(hour, clock.minute)
            return if (today > now) today else today.plusDays(1)
        }
        val hours = if (clock.ambiguous) listOf(clock.hour, clock.hour + 12) else listOf(clock.hour)
        if (date == null) {
            val times = hours.map(::next).sorted()
            return Alarm.Rings(Moment(times.first(), times.getOrNull(1)))
        }
        val wanted = hours.map { date.plusDays(if (clock.nextDay) 1 else 0).atTime(it, clock.minute) }
        val reachable = wanted.filter { it == next(it.hour) }
        // 都可以时，5 点到 11 点当成早上
        val first = (if (clock.ambiguous && clock.hour < 5) reachable.lastOrNull() else reachable.firstOrNull()) ?: return Alarm.OutOfReach(wanted.first())
        return Alarm.Rings(Moment(first, reachable.find { it != first }))
    }

    fun event(text: String, now: LocalDateTime): Moment? {
        val date = date(text, now.toLocalDate())
        val clock = clock(text)
        if (clock == null) return if (date == null || time.containsMatchIn(text)) null else Moment(date.atStartOfDay(), allDay = true)
        fun at(hour: Int): LocalDateTime {
            val time = (date ?: now.toLocalDate()).plusDays(if (clock.nextDay) 1 else 0).atTime(hour, clock.minute)
            return if (date == null && time < now) time.plusDays(1) else time
        }
        if (!clock.ambiguous) return Moment(at(clock.hour))
        // 约人见面多在白天：1 点到 6 点当成下午，7 点到 11 点当成上午
        val afternoon = clock.hour <= 6
        return Moment(at(if (afternoon) clock.hour + 12 else clock.hour), at(if (afternoon) clock.hour else clock.hour + 12))
    }

    private val hoursPart = Regex("(?:(\\d+\\.\\d+|$NUMBER)个?(半)?|(半)个?)(?:小时|钟头)(半)?")
    private val quarterPart = Regex("($NUMBER)刻钟?")
    private val minutesPart = Regex("(?:(\\d+\\.\\d+|$NUMBER)|(半))分(半)?钟?")
    private val secondsPart = Regex("($NUMBER)秒")

    /** 一段时间有多少秒。系统倒计时最长 24 小时。 */
    fun seconds(text: String): Int? {
        var rest = text.replace(" ", "")
        var total = 0.0
        fun take(pattern: Regex, unit: Int): Boolean {
            val match = pattern.find(rest) ?: return true
            val groups = match.groupValues.drop(1)
            val written = groups.first()
            val halves = groups.drop(1).count { it == "半" }
            val count = if (written.isEmpty()) 0.0 else written.toDoubleOrNull() ?: number(written)?.toDouble() ?: return false
            total += (count + halves * 0.5) * unit
            rest = rest.removeRange(match.range)
            return true
        }
        if (!take(hoursPart, 3600) || !take(quarterPart, 900) || !take(minutesPart, 60) || !take(secondsPart, 1)) return null
        // 剩下的部分还有数字或“半”，说明没看全
        if (rest.any { it in NUMBERS || it == '半' || it == '天' }) return null
        return total.roundToInt().takeIf { it in 1..86400 }
    }

    /**
     * [part] 是不是从 [question] 里完整照抄的。模型可能只抄一部分，如把“一个半小时”抄成“半小时”，
     * 把“下午三点半”抄成“三点”，那样算出来的时间就错了，要提醒用户核对。
     */
    fun copied(part: String, question: String): Boolean {
        fun plain(text: String) = text.filter { it.isLetterOrDigit() || it in ":：." }
        val all = plain(question)
        val copy = plain(part)
        if (copy.isEmpty()) return false
        var index = all.indexOf(copy)
        while (index >= 0) {
            val before = all.getOrNull(index - 1)
            val after = all.substring(index + copy.length)
            val cutBefore = before != null && (before in NUMBERS || before in "大下午晚早上天明今后:." || before == '个' && copy[0] == '半')
            val cutAfter = after.isNotEmpty() && (after[0] in NUMBERS && copy.last() in "点时:：.$NUMBERS" || after[0] == '半' || after.startsWith("一刻") || after.startsWith("三刻"))
            if (!cutBefore && !cutAfter) return true
            index = all.indexOf(copy, index + 1)
        }
        return false
    }

    private val week = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

    /** 如“明天 12月29日 周二”。 */
    fun describe(date: LocalDate, today: LocalDate): String {
        val near = when (ChronoUnit.DAYS.between(today, date)) {
            0L -> "今天 "
            1L -> "明天 "
            2L -> "后天 "
            else -> ""
        }
        val year = if (date.year == today.year) "" else "${date.year}年"
        return "$near$year${date.monthValue}月${date.dayOfMonth}日 ${week[date.dayOfWeek.value - 1]}"
    }

    fun describe(at: LocalDateTime, today: LocalDate) = "${describe(at.toLocalDate(), today)} ${"%02d:%02d".format(at.hour, at.minute)}"

    fun describe(seconds: Int): String = listOf(seconds / 3600 to "小时", seconds % 3600 / 60 to "分钟", seconds % 60 to "秒")
        .filter { it.first > 0 }.joinToString(" ") { "${it.first} ${it.second}" }
}
