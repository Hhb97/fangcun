package com.example.npuchat

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 助手能用的工具，以及把模型的调用变成确切的动作。
 * 说明的写法在 app/src/androidTest/agent 里量过：68 句中文指令全部选对。改动以后要重新量。
 */
object AssistantTools {
    /** 模型想调用的一个工具。 */
    data class Call(val name: String, val arguments: Map<String, Any?>)

    /** 要做的一件事。[doubtful] 表示模型抄的时间和用户说的不完全一样，要提醒核对。 */
    sealed interface Step {
        data class SetAlarm(val moment: When.Moment, val label: String, val doubtful: Boolean) : Step
        data class SetTimer(val seconds: Int, val label: String, val doubtful: Boolean) : Step
        data class AddEvent(val title: String, val moment: When.Moment, val doubtful: Boolean) : Step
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
        val label = question.trim().replace(Regex("\\s+"), " ").take(30)
        return when (call.name) {
            "set_alarm" -> {
                val time = argument("time")
                if (When.repeats(question)) return Step.Unable("设闹钟", "还不会设重复的闹钟，请到系统时钟里设。")
                when (val alarm = When.alarm(time, now)) {
                    null -> Step.Unable("设闹钟", "没听懂是几点，请说清楚一些，例如“明早7点叫我”。")
                    is When.Alarm.OutOfReach -> Step.Unable(
                        "设闹钟",
                        if (alarm.at <= now) "${When.describe(alarm.at, now.toLocalDate())} 已经过了。"
                        else "系统闹钟只能设到下一次响，设不了 ${When.describe(alarm.at, now.toLocalDate())}。可以说“加到日历”，到时候也会提醒。",
                    )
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
                val moment = When.event(time, now) ?: return Step.Unable("加日程：$title", "没听懂是什么时候，请说清楚一些，例如“明天下午3点开会，加到日历”。")
                Step.AddEvent(title, moment, doubtful = !When.copied(time, question))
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

    /** 说法和应用名不一样的常见应用。 */
    private val aliases = mapOf(
        "拍照" to "相机", "照相机" to "相机", "系统设置" to "设置", "网易云" to "网易云音乐", "计算机" to "计算器", "手机淘宝" to "淘宝",
        "闹钟" to "时钟", "图库" to "相册", "应用市场" to "应用商店",
    )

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
