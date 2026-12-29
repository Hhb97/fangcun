package com.example.npuchat

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 助手能用的工具，以及把模型的调用变成确切的动作。
 * “改成 4 点”和“开会前半小时提醒我”不给模型做工具：量过，加了以后模型只认得七成，原来的说法还会选错。
 * 这两种话的句式固定，由程序直接认，见 [direct]。
 * 说明的写法在 app/src/androidTest/agent 里量过：68 句中文指令全部选对。改动以后要重新量。
 */
object AssistantTools {
    /** 模型想调用的一个工具。 */
    data class Call(val name: String, val arguments: Map<String, Any?>)

    /** 要做的一件事。[doubtful] 表示模型抄的时间和用户说的不完全一样，要提醒核对。 */
    sealed interface Step {
        /** [days] 不为空时每周重复，1 是周一。[eventAt] 是会前提醒里那个日程的时间。 */
        data class SetAlarm(
            val moment: When.Moment, val label: String, val doubtful: Boolean, val days: List<Int> = emptyList(), val eventAt: LocalDateTime? = null,
        ) : Step
        data class SetTimer(val seconds: Int, val label: String, val doubtful: Boolean) : Step

        /** [remindMinutes] 是提前几分钟提醒。 */
        data class AddEvent(
            val title: String, val moment: When.Moment, val doubtful: Boolean, val remindMinutes: Int = PhoneTools.REMIND_MINUTES, val eventAt: LocalDateTime? = null,
        ) : Step

        /** 改刚才那一条，见 [AssistantTools.change]。 */
        data class ChangeLast(val question: String) : Step

        /** 在日程 [event] 之前 [seconds] 秒提醒。没说哪天时 [date] 为空，[hours] 是说了“下午”时的钟点范围。日程由程序去日历里找，见 [pick]。 */
        data class RemindBefore(val date: LocalDate?, val event: String, val seconds: Long, val hours: IntRange? = null) : Step
        data class ListEvents(val date: LocalDate) : Step
        data class OpenApp(val name: String) : Step
        data class Flashlight(val on: Boolean) : Step
        data object PhoneStatus : Step
        data class SearchChats(val keyword: String) : Step

        /** 做不了，[reason] 直接给用户看。 */
        data class Unable(val title: String, val reason: String) : Step
    }

    private const val RULES = "你是手机助手。用户要你操作手机，或者问手机、日历、聊天记录里的信息时，调用对应的工具。" +
        "一句话里有几件事，就都要做。闲聊、问知识、写作和翻译时直接回答，不要调用工具。没有合适的工具时，直接说做不到。"

    fun system(today: LocalDate) =
        RULES + "今天是 ${today.format(DateTimeFormatter.ISO_LOCAL_DATE)}，星期${"一二三四五六日"[today.dayOfWeek.value - 1]}。"

    private fun text(name: String, description: String) = name to """{"type":"string","description":"$description"}"""

    private fun tool(name: String, description: String, vararg parameters: Pair<String, String>) =
        """{"name":"$name","description":"$description","parameters":{"type":"object","properties":{""" +
            parameters.joinToString(",") { (key, value) -> "\"$key\":$value" } +
            """},"required":[${parameters.joinToString(",") { "\"${it.first}\"" }}]}}"""

    val descriptions = listOf(
        tool("set_alarm", "设闹钟，在某个钟点叫醒或提醒用户", text("time", "响铃时间，照抄用户说的话，例如“明早7点”“晚上十点半”")),
        tool("set_timer", "倒计时，过一段时间后提醒用户", text("duration", "多长时间，完整照抄用户说的话，一个字都不要改，例如“25分钟”“一个半小时”“90秒”")),
        tool("add_event", "把一件事加进日历", text("title", "什么事"), text("time", "时间，照抄用户说的话，包括哪一天、上午还是下午，例如“明天下午3点”")),
        tool("list_events", "查看日历里某一天的安排，也用来回答那天忙不忙、有没有空", text("date", "哪一天，照抄用户说的话，例如“明天”“周五”")),
        tool("open_app", "打开手机上的一个应用", text("name", "应用名称，例如“微信”“相机”“设置”")),
        tool("set_flashlight", "打开或关闭手电筒", "on" to """{"type":"boolean","description":"true 表示打开，false 表示关闭"}"""),
        tool("get_phone_status", "查看手机现在的时间、电量和剩余存储空间"),
        tool("search_chats", "在以前的聊天记录里查找", text("keyword", "要找的词")),
    )

    fun step(call: Call, question: String, now: LocalDateTime): Step {
        fun argument(name: String) = call.arguments[name]?.toString()?.trim().orEmpty()
        // “打开手电筒，开会前 10 分钟提醒我”，后半句会被模型当成倒计时 10 分钟
        val parts = question.split(clauses)
        val early = parts.indexOfFirst { remind(it, now) != null }
        val before = if (early < 0) null else remind(parts[early], now)
        if (call.name == "set_timer" || call.name == "set_alarm") before?.let { found ->
            val said = argument(if (call.name == "set_timer") "duration" else "time")
            // 除了“提前多久”，没说过别的时长，就不会是真的要倒计时
            val misread = if (call.name == "set_alarm") When.alarm(said, now) == null
                else parts.filterIndexed { index, _ -> index != early }.none { Regex(LENGTH).containsMatchIn(it) }
            if (misread || When.length(said) == (found as? Step.RemindBefore)?.seconds) return found
        }
        val label = question.trim().replace(Regex("\\s+"), " ").take(30)
        return when (call.name) {
            "set_alarm" -> {
                val time = argument("time")
                repeating(time, question, now.toLocalDate())?.let { spoken ->
                    val days = When.days(spoken) ?: return Step.Unable("设闹钟", ONLY_WEEKLY)
                    val found = When.repeating(time, days, now) ?: return Step.Unable("设闹钟", "没听懂是几点，请说清楚一些，例如“每天早上8点叫我”。")
                    // 模型常把“每周一三五早上7点”抄成“周一、周三、周五早上7点”，算出来一样就不用提醒
                    return Step.SetAlarm(found.moment, label, doubtful = !When.copied(time, question) && When.repeating(spoken, days, now) != found, days = found.days)
                }
                when (val alarm = When.alarm(time, now)) {
                    null -> Step.Unable("设闹钟", "没听懂是几点，请说清楚一些，例如“明早7点叫我”。")
                    is When.Alarm.OutOfReach -> tooFar(alarm.at, now)
                    is When.Alarm.Rings -> Step.SetAlarm(alarm.moment, label, doubtful = !When.copied(time, question))
                }
            }
            "set_timer" -> {
                val duration = argument("duration")
                val seconds = When.seconds(duration) ?: return Step.Unable("倒计时", "没听懂要多久，请说清楚一些，例如“倒计时25分钟”。最长 24 小时。")
                Step.SetTimer(seconds, label, doubtful = !When.copied(duration, question))
            }
            "add_event" -> {
                val time = argument("time")
                val title = argument("title").ifEmpty { label }
                if (When.repeats(question)) return Step.Unable("加日程", "还不会加重复的日程，请到日历里加。")
                val event = When.event(time, now)
                val remind = before as? Step.RemindBefore
                // 也可能当成加日程，那时没有几点
                if (remind != null && remind.event.isNotEmpty() && (event == null || event.allDay)) return remind
                val moment = event ?: return Step.Unable("加日程：$title", "没听懂是什么时候，请说清楚一些，例如“明天下午3点开会，加到日历”。")
                // “明天下午3点开会，加到日历，提前半小时提醒我”
                val minutes = remind?.takeIf { it.event.isEmpty() && it.seconds % 60 == 0L }?.let { (it.seconds / 60).toInt() }
                Step.AddEvent(title, moment, doubtful = !When.copied(time, question), remindMinutes = minutes ?: PhoneTools.REMIND_MINUTES)
            }
            "list_events" -> When.date(argument("date"), now.toLocalDate())?.let(Step::ListEvents)
                ?: Step.Unable("查日程", "没听懂是哪一天，请说清楚一些，例如“明天有什么安排”。")
            "open_app" -> argument("name").let { if (it.isEmpty()) Step.Unable("打开应用", "没听懂要打开哪个应用。") else Step.OpenApp(it) }
            "set_flashlight" -> when (argument("on").lowercase()) {
                "true" -> Step.Flashlight(true)
                "false" -> Step.Flashlight(false)
                else -> Step.Unable("手电筒", "没听懂要打开还是关闭。")
            }
            "get_phone_status" -> Step.PhoneStatus
            "search_chats" -> argument("keyword").let { if (it.isEmpty()) Step.Unable("找对话", "没听懂要找什么。") else Step.SearchChats(it) }
            else -> Step.Unable(call.name, "没有这个工具。")
        }
    }

    private const val ONLY_WEEKLY = "只会设每天，或者每周固定几天的闹钟，其他的请到系统时钟里设。"

    private val clauses = Regex("[，,。；;]|然后|再|顺便|接着|还有|最后|并且|同时")

    /** 这个闹钟要重复时，返回说了哪几天的那段话。一句话里可能还有别的不重复的事。 */
    private fun repeating(time: String, question: String, today: LocalDate): String? {
        if (When.repeats(time)) return time
        if (!When.repeats(question)) return null
        val clause = question.split(clauses).find { time.isNotEmpty() && plain(time) in plain(it) }
        return when {
            clause == null -> question
            When.repeats(clause) -> clause
            // 如“每天要吃药，早上8点提醒我”
            When.date(time, today) == null -> question
            else -> null
        }
    }

    /** 把刚才的 [last] 按 [step] 说的改掉。改不了时返回 [Step.Unable]。 */
    fun change(last: Step, step: Step.ChangeLast, now: LocalDateTime): Step {
        // “不是明早，是今晚七点”“太早了，晚半个小时”，前半句不算
        val text = step.question.replace(Regex("不是.{1,12}?[，, ]|太[长短早晚]了?"), "")
        // 备注里还有原来的时间，写上改成了什么，免得看错
        fun label(old: String) = "${old.substringBefore("（").take(18)}（${step.question.take(12)}）"
        val unclear = Step.Unable("改刚才那条", "没听懂怎么改，请说清楚一些，例如“改成下午4点”“推迟半小时”。")
        // 会前提醒说“改成提前一小时”，是从日程开始往前算
        fun fromEvent(eventAt: LocalDateTime?) = eventAt?.takeIf { "提前" in text && "再" !in text }?.let { at ->
            When.shift(text)?.let { When.Moment(at.plusSeconds(it)) }
        }
        return when (last) {
            is Step.SetAlarm -> {
                if (last.days.isNotEmpty() || When.repeats(text)) {
                    if (When.repeats(text) && When.days(text) == null) return Step.Unable("改刚才那条", ONLY_WEEKLY)
                    val new = When.changed(text, When.Repeating(last.days, last.moment), now) ?: return unclear
                    return last.copy(moment = new.moment, days = new.days, label = label(last.label), doubtful = false, eventAt = null)
                }
                val new = fromEvent(last.eventAt) ?: When.changed(text, last.moment, now) ?: return unclear
                val moment = When.reachable(new, now)
                    // 只说了几点，而今天的已经过了，就是明天
                    ?: new.takeIf { When.date(text, now.toLocalDate()) == null && When.shift(text) == null && it.at <= now }?.let { When.reachable(When.Moment(it.at.plusDays(1), it.other?.plusDays(1)), now) }
                    ?: return tooFar(new.at, now)
                last.copy(moment = moment, label = label(last.label), doubtful = false)
            }
            is Step.SetTimer -> {
                val shift = When.shift(text)
                val seconds = if (shift != null) (last.seconds + shift).toInt() else When.seconds(text) ?: return unclear
                if (seconds !in 1..86400) Step.Unable("改刚才那条", "倒计时最长 24 小时，也不能少于 1 秒。")
                else last.copy(seconds = seconds, label = label(last.label), doubtful = false)
            }
            is Step.AddEvent -> {
                if (When.repeats(text)) return Step.Unable("改刚才那条", "还不会加重复的日程，请到日历里改。")
                last.copy(moment = fromEvent(last.eventAt) ?: When.changed(text, last.moment, now) ?: return unclear, doubtful = false)
            }
            else -> unclear
        }
    }

    private fun tooFar(at: LocalDateTime, now: LocalDateTime) = Step.Unable(
        "设闹钟",
        if (at <= now) "${When.describe(at, now.toLocalDate())} 已经过了。"
        else "系统闹钟只能设到下一次响，设不了 ${When.describe(at, now.toLocalDate())}。可以说“加到日历”，到时候也会提醒。",
    )

    /**
     * 不用问模型就能确定的话：接着刚才的改，或者在某个日程之前提醒。别的话返回空，交给模型。
     * [recent] 是刚才那几张卡片的标题和备注，日程以“日程”开头。没有时为空。
     */
    fun direct(question: String, recent: List<String>, now: LocalDateTime): Step? {
        val found = remind(question, now) ?: return changeOnly(question, recent)
        if (found is Step.RemindBefore && found.date == null && found.hours == null && "提前" in question) {
            val events = recent.any { it.startsWith("日程") }
            // 刚设了闹钟，再说“提前10分钟叫我起床”，是改闹钟
            if (if (found.event.isEmpty()) recent.isNotEmpty() && !events else recent.any { !it.startsWith("日程") && found.event in it }) return Step.ChangeLast(question.trim())
        }
        return found
    }

    private const val COUNT = "[0-9零〇一二两俩三四五六七八九十.]+"
    private const val LENGTH = "(?:(?:$COUNT|半)个?半?(?:小时|钟头|刻钟?|分钟?|天|星期|礼拜|周)半?)+"
    private val changing = Regex("改|换|调|挪|移到|推[到迟后]|往[前后]|延[后迟长]|提[前早]|[晚迟早多少加减](?:给我|掉|去|上)?$LENGTH|(?:[晚迟早长短]|往[前后])一?点(?![钟半])|不对|不是|还是|再|错了|不够|太[长短早晚]|只[要留在]|(?:不用|不要|别)再?(?:响|叫|提醒|闹)")

    // 整句话去掉这些以后什么也不剩，才是在改刚才的
    private val timeWords = Regex(
        "$LENGTH|[早晚]上|上午|中午|下午|傍晚|凌晨|清晨|[今明后]早|[今明后]晚|大?后天|[今明每天]天|每[早晚]|工作日|周末|下*个?月|[下这本每]*个?(?:周|星期|礼拜)[一二三四五六日天]?|" +
            "$COUNT|[点时分秒半刻号日月:：钟、和到至-]",
    )
    private val changeWords = Regex(
        "改期|日期|[改换调挪移推延变拖][成到为迟后长]?|往[前后]|只[要留在]|不够|不用|太[长短早晚]|(?:不要|别)再?(?=响|叫|提醒|闹)|[响闹叫掉长短哎诶]|提[前早]|(?<![今明后每])[晚早](?![上晨])|[迟多少加减再]|不对|不是|不要|还是|[是到成]|算了|那就?|就|把|将|给|它|说错|记错|错|说|同一时间|同样时间|时间不变|刚才|刚刚|上面|这个|那个|这条|那条|闹钟|倒计时|日程|时间|" +
            "提醒|麻烦|帮我|请|可以|能|行|好|一下|一点|点|个|的|了|吧|啊|呀|呢|哈|哦|嗯|吗|我|要|想|谢谢",
    )

    private fun changeOnly(question: String, recent: List<String>): Step.ChangeLast? {
        fun left(text: String) = plain(timeWords.replace(changeWords.replace(Regex(LENGTH).replace(text, " "), " "), " "))
        // 说了改成什么时候，“换一个”里的“一”不算
        fun says(text: String) = listOf(Regex(LENGTH), clockWords, dateWords, Regex("每|工作日|周末|(?:[早晚迟长短]|往[前后])一?点|[改换调]个?时间|改期")).any { it.containsMatchIn(text) }
        // “体检改到后天”，说的是刚才那条的名字
        fun only(text: String) = says(text) && left(text).let { rest -> rest.isEmpty() || recent.any { name -> rest.all { it in name } } }
        if ("多少" in question || !changing.containsMatchIn(question)) return null
        if (only(question)) return Step.ChangeLast(question.trim())
        // “太早了，晚半个小时”，只看后半句。前面要是还有别的事，就交给模型
        if (recent.isEmpty() || Regex("$CALL|打开|关[掉上]|设|定|倒计时|加到|记|怎么|什么|[?？]").containsMatchIn(question)) return null
        val reason = Regex("不够|错了|不对|太[长短早晚]").containsMatchIn(question)
        return question.split(Regex("[，,。；;]")).filter { only(it) && (reason || changing.containsMatchIn(it)) }.singleOrNull()?.let { Step.ChangeLast(it.trim()) }
    }

    private const val CALL = "(?:提醒|叫|喊|通知|告诉|响铃?|闹)"
    private const val SOFT = "(?:左右|的时候|时|就|再|记得|请|要|给|来|帮我|，|,| )*"
    private val reminding = listOf(
        Regex("(.*?)提前$SOFT($LENGTH)$SOFT$CALL(.*)"),
        Regex("(.*?)(?:之前|以前|前)的?$SOFT($LENGTH)$SOFT$CALL(.*)"),
        Regex("(.*?)$CALL(?:一下|一声|我|下)*[，, ]*(?:要|请)?提前($LENGTH)(.*)"),
    )
    private val asking = Regex("怎么|如何|为什么|为啥|什么意思|翻译|写[一个篇封]")
    private val dateWords = Regex("大?后天|[今明][天早晚]|(?:下下|下|这|本)?个?(?:周|星期|礼拜)[一二三四五六日天]|${COUNT}月${COUNT}[号日]?|${COUNT}[号日]|${COUNT}天[之以]?后|早上|上午|中午|下午|傍晚|晚上")
    private val eventNoise = Regex(
        "看看|看一?下|查一?下|帮我|麻烦你?|请|记得|一定要?|是几点|几点|是?什么时候|开始|之前|以前|的时候|^在|^等|^我|我要|我的?|日历[里上]?|有个?|一下|一声|[，,。.！!？? 吧啊呀哦的]|前$",
    )

    /** “明天开会前 15 分钟提醒我”。说了日程几点的直接算，没说的去日历里找。 */
    private fun remind(question: String, now: LocalDateTime): Step? {
        if (asking.containsMatchIn(question)) return null
        val match = reminding.firstNotNullOfOrNull { it.find(question) } ?: return null
        val (before, length, after) = match.destructured
        val seconds = When.length(length)?.takeIf { it <= 14 * 86400 } ?: return null
        val about = "$before，$after"
        // 还有别的事要做，交给模型
        if (Regex("$CALL|打开|关[掉上]|手电|设[个一]|定[个一]|倒计时|加到|记到|加进|放进|记一?下|安排上").containsMatchIn(about)) return null
        if (When.repeats(question)) return Step.Unable("提前提醒", "一次只能给一个日程设提醒，还不会每次都提醒。可以在日历里给那个日程设。")
        val today = now.toLocalDate()
        val event = plain(eventNoise.replace(dateWords.replace(clockWords.replace(about, ""), ""), ""))
        if (clockWords.containsMatchIn(about)) {
            val stated = When.event(about, now)?.takeIf { !it.allDay } ?: return null
            val step = Step.RemindBefore(null, event, seconds)
            val title = event.ifEmpty { "日程" }
            val found = reminder(title, stated.at, step, now)
            val other = stated.other?.minusSeconds(seconds)
            return if (found is Step.SetAlarm && other != null) found.copy(moment = When.reachable(When.Moment(found.moment.at, other), now) ?: found.moment) else found
        }
        val hours = when {
            Regex("早上|上午|[今明]早").containsMatchIn(about) -> 0..11
            "下午" in about -> 12..17
            Regex("晚上|傍晚|[今明]晚").containsMatchIn(about) -> 17..23
            else -> null
        }
        return Step.RemindBefore(When.date(about, today) ?: today.takeIf { hours != null }, event, seconds, hours)
    }

    private val clockWords = Regex("(?:早上|上午|中午|下午|傍晚|晚上|凌晨)?$COUNT(?:[:：][0-5][0-9]|[点时](?:钟|半|一刻|三刻|${COUNT}分?)?)")

    private val order = Regex("(?:第([一二三四五1-5])|(最早|首)|(最后|最晚))(?:一?个|场|项)?")

    /**
     * 用户说的 [wanted]（如“第一个会”“体检”）是哪个日程。[events] 按时间排好。
     * 最像的排在最前面，后面是给用户换的；一个都不像时，[Picked.sure] 是 false。
     */
    fun <T> pick(wanted: String, events: List<Pair<String, T>>): Picked<T> {
        val place = order.find(wanted)
        val word = plain(order.replace(wanted, "").replace(Regex("没说|那个|这个|日程|安排|事情|活动|之前|的|前|我"), ""))
        fun score(title: String): Int {
            val name = plain(title)
            if (word.isEmpty()) return 1
            // 最长的相同部分，至少两个字，一个字太容易碰巧。只说“会”的，名字里有“会”就算
            return (word.length downTo minOf(2, word.length)).firstOrNull { size -> word.windowed(size).any { it in name } }
                ?: if ("会" in word && ("会" in name || "meeting" in name)) 1 else 0
        }
        val best = events.maxOfOrNull { score(it.first) } ?: 0
        if (best == 0) return Picked(events, sure = false)
        val same = events.filter { score(it.first) == best }
        val index = when {
            place == null -> 0
            place.groupValues[3].isNotEmpty() -> same.lastIndex
            place.groupValues[2].isNotEmpty() -> 0
            else -> "一二三四五".indexOf(place.groupValues[1]).let { if (it < 0) place.groupValues[1].toInt() - 1 else it }
        }
        val chosen = same.getOrNull(index) ?: return Picked(events, sure = false)
        return Picked(listOf(chosen) + (same - chosen) + (events - same.toSet()), sure = true)
    }

    data class Picked<T>(val events: List<Pair<String, T>>, val sure: Boolean)

    /** 日程 [title] 在 [start] 开始，提前 [seconds] 秒提醒：一天以内用闹钟，更远的加一条到时提醒的日程。 */
    fun reminder(title: String, start: LocalDateTime, step: Step.RemindBefore, now: LocalDateTime): Step {
        val at = start.minusSeconds(step.seconds)
        val moment = When.Moment(at)
        return when {
            at <= now -> Step.Unable("提前提醒 · $title", "${When.describe(start, now.toLocalDate())} 开始，要提醒的时间已经过了。")
            When.reachable(moment, now) != null -> Step.SetAlarm(moment, "%02d:%02d %s".format(start.hour, start.minute, title.take(24)), doubtful = false, eventAt = start)
            else -> Step.AddEvent("提醒：$title", moment, doubtful = false, remindMinutes = 0, eventAt = start)
        }
    }

    /** 说法和应用名不一样的常见应用。 */
    private val aliases = mapOf(
        "拍照" to "相机", "照相机" to "相机", "系统设置" to "设置", "网易云" to "网易云音乐", "计算机" to "计算器", "手机淘宝" to "淘宝",
        "闹钟" to "时钟", "图库" to "相册", "应用市场" to "应用商店",
    )

    /** “开会加到日历，提前半小时提醒我”，日程自己会提醒，模型另外给的那个提醒就不要了。[all] 是这句话里所有要做的事。 */
    fun isRepeated(step: Step, all: List<Step>) =
        step is Step.RemindBefore && step.event.isEmpty() && all.any { it is Step.AddEvent && it.remindMinutes * 60L == step.seconds }

    /** 可能不止一件事。模型有时要先知道第一件做完了，才会说第二件，如“关掉手电筒，然后打开音乐”。 */
    fun mayHaveMore(question: String) = Regex("[，,。；;、]|然后|再|顺便|接着|还有|最后|并且|同时").containsMatchIn(question.trim().trimEnd('。', '！', '？'))

    private fun plain(text: String) = text.lowercase().filter { it.isLetterOrDigit() }

    private fun wanted(name: String) = listOfNotNull(name, aliases[name]).map(::plain).filter { it.isNotEmpty() }.distinct()

    /** 说的名字完整出现在应用名里。反过来不算：没装“网易云音乐”时，不能直接打开“音乐”。 */
    fun isSameApp(name: String, label: String) = wanted(name).any { it in plain(label) }

    /** 按应用名找，完全一样的优先，否则返回名字互相包含的几个，让用户选。 */
    fun <T> findApps(name: String, apps: List<Pair<String, T>>): List<Pair<String, T>> {
        val wanted = wanted(name)
        for (word in wanted) apps.filter { plain(it.first) == word }.let { if (it.isNotEmpty()) return it.take(1) }
        for (word in wanted) apps.filter { word in plain(it.first) || plain(it.first).length > 1 && plain(it.first) in word }
            .let { if (it.isNotEmpty()) return it.sortedBy { app -> app.first.length }.take(4) }
        return emptyList()
    }
}
