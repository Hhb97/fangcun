package com.example.npuchat

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.npuchat.AssistantTools.Step
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 用一句话操作手机。Gemma 4 只决定用哪个工具，做了什么由卡片显示，不用模型自己的说法，因为它有时会说错。
 * 会留下东西的操作（闹钟、倒计时、日程）要用户点了才执行。每句话单独处理，不记得上一句，内容也不保存。
 */
class AssistantActivity : Activity() {
    private lateinit var engine: ChatEngine
    private lateinit var phone: PhoneTools
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var send: ImageButton
    private var request: ChatEngine.Request? = null

    /** 离开以后，还在排队的加载就不要了，免得换掉聊天页的模型。 */
    @Volatile
    private var active = false

    /** 正在等模型决定。 */
    var busy = false
        private set(value) {
            field = value
            updateComposer()
        }

    /** 只递增，用来忽略已经停止的指令的回调。 */
    private var runCount = 0

    /** 等用户在系统弹窗里允许以后接着做。 */
    private var afterPermission: ((Boolean) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.assistant)
        phone = PhoneTools(this)
        list = findViewById(R.id.assistant_list)
        scroll = findViewById(R.id.assistant_scroll)
        input = findViewById(R.id.assistant_input)
        send = findViewById(R.id.assistant_send)
        findViewById<View>(R.id.assistant_close).setOnClickListener { finish() }
        send.setOnClickListener { if (busy) stop() else submit(input.text.toString()) }
        input.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = updateComposer()
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        })
        val examples = findViewById<LinearLayout>(R.id.assistant_examples)
        resources.getStringArray(R.array.assistant_examples).forEach { example ->
            val view = layoutInflater.inflate(R.layout.assistant_button, examples, false) as TextView
            view.text = example
            view.setOnClickListener { if (!busy) submit(example) }
            examples.addView(view)
        }
        updateComposer()
    }

    override fun onStart() {
        super.onStart()
        active = true
        engine = ChatEngine.acquire(this)
        FloatingBall.onActivityVisible(true)
        load { engine.prepareTools(AssistantTools.system(LocalDate.now())) }
    }

    override fun onPause() {
        super.onPause()
        if (isFinishing) active = false
    }

    override fun onStop() {
        super.onStop()
        active = false
        if (busy) stop()
        FloatingBall.onActivityVisible(false)
        engine.release()
    }

    /** 固定用 CPU：有人测到 Gemma 4 在 GPU 上调用工具时会写错数字。 */
    private fun load(onReady: () -> Unit) {
        val model = ModelStore.assistant(this) ?: return showStatus("需要 Gemma 4 E2B，请先在方寸里导入")
        engine.load(model, Accelerator.CPU, wanted = { active }) { result ->
            runOnUiThread {
                if (!active) return@runOnUiThread
                result.onSuccess {
                    showStatus(getString(R.string.assistant_status))
                    onReady()
                }.onFailure {
                    showStatus("模型加载失败")
                    if (busy) {
                        busy = false
                        waiting?.let(list::removeView)
                        card("模型加载失败", it.message ?: it.toString())
                    }
                }
            }
        }
    }

    private fun showStatus(text: String) {
        findViewById<TextView>(R.id.assistant_status).text = text
    }

    private fun updateComposer() {
        send.setImageResource(if (busy) R.drawable.ic_stop else R.drawable.ic_send)
        send.contentDescription = getString(if (busy) R.string.stop else R.string.send)
        send.isEnabled = busy || input.text.isNotBlank()
        send.alpha = if (send.isEnabled) 1f else 0.35f
    }

    private var waiting: View? = null

    private fun submit(typed: String) {
        val question = typed.trim()
        if (question.isEmpty() || busy) return
        if (ModelStore.assistant(this) == null) {
            card("还不能用", "助手要用 Gemma 4 E2B，请先在方寸里导入这个模型。")
            return
        }
        input.text.clear()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        findViewById<View>(R.id.assistant_empty).visibility = View.GONE
        val bubble = layoutInflater.inflate(R.layout.message_user, list, false)
        bubble.findViewById<TextView>(R.id.text).text = question
        list.addView(bubble)
        val reply = ReplyView(this, null)
        reply.showWaiting("正在想")
        waiting = reply
        list.addView(reply)
        scrollToEnd()
        busy = true
        val count = ++runCount
        val text = StringBuilder()
        val steps = mutableListOf<Step>()
        // 已经加载好时马上返回
        load {
            if (count != runCount) return@load
            request = engine.act(
                AssistantTools.system(LocalDate.now()), question,
                onText = { piece ->
                    runOnUiThread {
                        if (count != runCount) return@runOnUiThread
                        text.append(piece)
                        if (text.isNotBlank()) reply.show(text.toString(), done = false)
                        scrollToEnd()
                    }
                },
                onCalls = { calls ->
                    runOnUiThread {
                        if (count != runCount) return@runOnUiThread
                        val now = LocalDateTime.now()
                        val fresh = calls.map { AssistantTools.step(it, question, now) }.distinct() - steps.toSet()
                        steps += fresh
                        // 打开应用会离开这里，放到最后
                        list.removeView(reply)
                        fresh.filter { it !is Step.OpenApp }.forEach { show(it, alone = false) }
                        reply.showWaiting("正在看还有没有别的事")
                        list.addView(reply)
                        scrollToEnd()
                    }
                },
                onEnd = { result -> runOnUiThread { if (count == runCount) finish(steps, reply, result) } },
            )
        }
    }

    private fun stop() {
        runCount++
        request?.cancel()
        busy = false
        waiting?.let(list::removeView)
        waiting = null
        card("已停止", "")
    }

    private fun finish(steps: List<Step>, reply: ReplyView, result: Result<ChatEngine.Reply>?) {
        busy = false
        waiting = null
        val answer = result?.getOrNull()
        when {
            steps.isNotEmpty() -> {
                // 调用工具时附带的话不显示，以卡片为准
                list.removeView(reply)
                val apps = steps.filterIsInstance<Step.OpenApp>()
                // 还有卡片等着确认，或者要打开几个应用时，不自动打开，免得盖住
                val alone = apps.size == 1 && steps.none { it is Step.SetAlarm || it is Step.SetTimer || it is Step.AddEvent }
                apps.forEach { show(it, alone) }
            }
            answer == null -> {
                list.removeView(reply)
                card("没有完成", result?.exceptionOrNull()?.message ?: "请再试一次。")
            }
            answer.text.isBlank() -> {
                list.removeView(reply)
                card("没听懂", "请换个说法。")
            }
            else -> reply.show(answer.text, done = true)
        }
        scrollToEnd()
    }

    // region 卡片

    private class Button(val label: String, val primary: Boolean = false, val onClick: () -> Unit)

    private inner class Card(val view: View) {
        fun update(title: String, detail: String, vararg buttons: Button, warning: String = "") {
            view.findViewById<TextView>(R.id.card_title).text = title
            for ((id, text) in listOf(R.id.card_detail to detail, R.id.card_warning to warning)) view.findViewById<TextView>(id).apply {
                this.text = text
                visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            }
            val row = view.findViewById<LinearLayout>(R.id.card_buttons)
            row.removeAllViews()
            row.visibility = if (buttons.isEmpty()) View.GONE else View.VISIBLE
            // 短的并排，长的一行一个
            row.orientation = if (buttons.sumOf { it.label.length } <= 8) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            buttons.forEach { button ->
                val item = layoutInflater.inflate(R.layout.assistant_button, row, false) as TextView
                item.text = button.label
                if (button.primary) {
                    item.setBackgroundResource(R.drawable.button_primary)
                    item.setTextColor(getColor(R.color.on_accent))
                }
                item.setOnClickListener { button.onClick() }
                row.addView(item)
            }
        }
    }

    private fun card(title: String, detail: String, vararg buttons: Button): Card {
        val card = Card(layoutInflater.inflate(R.layout.assistant_card, list, false))
        card.update(title, detail, *buttons)
        list.addView(card.view)
        scrollToEnd()
        return card
    }

    private fun show(step: Step, alone: Boolean) {
        val card = card("", "")
        when (step) {
            is Step.SetAlarm -> confirmAlarm(card, step)
            is Step.SetTimer -> confirmTimer(card, step)
            is Step.AddEvent -> confirmEvent(card, step)
            is Step.ListEvents -> listEvents(card, step.date)
            is Step.OpenApp -> openApp(card, step.name, alone)
            is Step.Flashlight -> flashlight(card, step.on)
            Step.PhoneStatus -> card.update("手机状态", phone.status(LocalDateTime.now()))
            is Step.SearchChats -> searchChats(card, step.keyword)
            is Step.Unable -> card.update(step.title, step.reason)
        }
    }

    private fun warning(doubtful: Boolean) = if (doubtful) "模型记下的时间和你说的不完全一样，请仔细核对。" else ""

    private fun confirmAlarm(card: Card, step: Step.SetAlarm) {
        val today = LocalDate.now()
        val at = step.moment.at
        val other = step.moment.other
        val buttons = listOfNotNull(
            Button("设闹钟", primary = true) {
                // 卡片放久了，这个钟点可能已经过了，再设就会变成第二天
                if (at <= LocalDateTime.now()) card.update("闹钟 · ${When.describe(at, today)}", "这个时间已经过了，没有设。")
                else if (start(phone.alarmIntent(at, step.label), card)) {
                    card.update("闹钟 · ${When.describe(at, today)}", "已交给系统时钟。", openClock)
                    card.view.postDelayed({
                        if (phone.isNextAlarm(at)) card.update("闹钟 · ${When.describe(at, today)}", "已设好，下一个响的就是它。", openClock)
                        else card.update("闹钟 · ${When.describe(at, today)}", "已交给系统时钟。如果前面没有别的闹钟，请到时钟里看一下设好没有。", openClock)
                    }, 1500)
                }
            },
            other?.let { Button("改成 ${When.describe(it, today)}") { confirmAlarm(card, step.copy(moment = When.Moment(it, at))) } },
            cancel(card, "闹钟 · ${When.describe(at, today)}"),
        )
        card.update("闹钟 · ${When.describe(at, today)}", "备注：${step.label}", *buttons.toTypedArray(), warning = warning(step.doubtful))
    }

    private val openClock get() = Button("打开时钟") { start(Intent(AlarmClock.ACTION_SHOW_ALARMS), null) }

    private fun confirmTimer(card: Card, step: Step.SetTimer) {
        val title = "倒计时 · ${When.describe(step.seconds)}"
        card.update(
            title, "备注：${step.label}",
            Button("开始", primary = true) {
                if (start(phone.timerIntent(step.seconds, step.label), card)) card.update(title, "已交给系统时钟，请看一下开始了没有。", Button("打开时钟") {
                    start(Intent(AlarmClock.ACTION_SHOW_TIMERS), null)
                })
            },
            cancel(card, title),
            warning = warning(step.doubtful),
        )
    }

    private fun confirmEvent(card: Card, step: Step.AddEvent) {
        val today = LocalDate.now()
        val moment = step.moment
        fun time(at: LocalDateTime) = if (moment.allDay) "${When.describe(at.toLocalDate(), today)} 全天" else When.describe(at, today)
        val title = "日程 · ${step.title}"
        val calendar = if (phone.canUseCalendar()) runCatching { phone.calendar() }.getOrNull() else null
        val detail = time(moment.at) + if (moment.allDay) "" else "，提前 ${PhoneTools.REMIND_MINUTES} 分钟提醒"
        val buttons = listOfNotNull(
            Button("添加", primary = true) {
                when {
                    calendar != null -> add(card, step, calendar, title, time(moment.at))
                    phone.canUseCalendar() -> addInCalendar(card, step, title)
                    else -> withCalendar { granted ->
                        // 有了权限才知道会放进哪个日历，先显示出来再让用户点一次
                        if (granted) confirmEvent(card, step) else addInCalendar(card, step, title)
                    }
                }
            },
            moment.other?.let { Button("改成 ${When.describe(it, today)}") { confirmEvent(card, step.copy(moment = When.Moment(it, moment.at))) } },
            cancel(card, title),
        )
        val past = moment.at < (if (moment.allDay) today.atStartOfDay() else LocalDateTime.now())
        card.update(
            title, detail + if (calendar == null) "" else "\n放进日历“${calendar.name}”", *buttons.toTypedArray(),
            warning = if (past) "这个时间已经过了。" else warning(step.doubtful),
        )
    }

    private fun add(card: Card, step: Step.AddEvent, calendar: PhoneTools.CalendarInfo, title: String, time: String) {
        val event = runCatching { phone.addEvent(calendar.id, step.title, step.moment) }.getOrNull()
            ?: return card.update(title, "没能添加到日历，可以打开系统日历自己加。", Button("打开日历", primary = true) { addInCalendar(card, step, title) })
        card.update(title, "$time\n已添加到“${calendar.name}”", Button("撤销") {
            val removed = runCatching { phone.removeEvent(event) }.getOrDefault(false)
            card.update(title, if (removed) "已撤销。" else "没能撤销，请到系统日历里删除。")
        })
    }

    /** 没有权限或没有能写的日历时，交给系统日历，由用户自己保存。 */
    private fun addInCalendar(card: Card, step: Step.AddEvent, title: String) {
        if (start(phone.insertIntent(step.title, step.moment), card)) card.update(title, "已打开系统日历，保存以后才算添加。")
    }

    private fun listEvents(card: Card, date: LocalDate) {
        val title = "${When.describe(date, LocalDate.now())} 的日程"
        if (!phone.canUseCalendar()) return card.update(title, "要先允许方寸读取日历。内容只在手机上查看。", Button("去允许", primary = true) {
            withCalendar { granted ->
                if (granted) listEvents(card, date)
                else card.update(title, "没有日历权限，看不了日程。", Button("打开权限设置") {
                    start(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)), null)
                })
            }
        })
        val events = runCatching { phone.events(date) }.getOrElse { return card.update(title, "没能读取日历。") }
        val lines = events.joinToString("\n") {
            val time = if (it.allDay) "全天" else "%02d:%02d–%02d:%02d".format(it.start.hour, it.start.minute, it.end.hour, it.end.minute)
            "$time  ${it.title}"
        }
        card.update(title, lines.ifEmpty { "没有安排。" }, Button("打开日历") {
            val time = date.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            start(Intent(Intent.ACTION_VIEW, CalendarContract.CONTENT_URI.buildUpon().appendPath("time").appendPath("$time").build()), null)
        })
    }

    private fun openApp(card: Card, name: String, alone: Boolean) {
        val found = AssistantTools.findApps(name, phone.apps())
        fun open(app: Pair<String, ComponentName>) {
            if (start(phone.launchIntent(app.second), card)) card.update("打开应用 · ${app.first}", "已打开。")
        }
        when {
            found.isEmpty() -> card.update("打开应用 · $name", "手机上没有找到这个应用。")
            found.size == 1 && alone && AssistantTools.isSameApp(name, found.single().first) -> open(found.single())
            else -> card.update("打开应用 · $name", if (found.size > 1) "找到几个，要打开哪个？" else "点按钮打开。", *found.map { app -> Button(app.first) { open(app) } }.toTypedArray())
        }
    }

    private fun flashlight(card: Card, on: Boolean) {
        val done = runCatching { phone.flashlight(on) }
        val button = Button(if (on) "关闭" else "打开") { flashlight(card, !on) }
        if (done.isSuccess) card.update("手电筒", if (on) "已打开。" else "已关闭。", button)
        else card.update("手电筒", "没能${if (on) "打开" else "关闭"}，可能有别的应用正在用相机。", Button("重试") { flashlight(card, on) })
    }

    private fun searchChats(card: Card, keyword: String) {
        val store = ChatStore.shared(this)
        val ids = store.search(keyword)
        val chats = store.loadAll().filter { it.id in ids }.sortedByDescending { it.updatedAt }
        card.update(
            "找对话 · $keyword",
            when {
                chats.isEmpty() -> "没有找到。"
                chats.size > MAX_CHATS -> "找到 ${chats.size} 个对话，这是最近的 $MAX_CHATS 个。"
                else -> "找到 ${chats.size} 个对话。"
            },
            *chats.take(MAX_CHATS).map { chat ->
                Button(chat.title) {
                    startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_CHAT, chat.id).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                    finish()
                }
            }.toTypedArray(),
        )
    }

    private fun cancel(card: Card, title: String) = Button("取消") { card.update(title, "已取消，什么都没做。") }

    // endregion

    private fun start(intent: Intent, card: Card?): Boolean = runCatching { startActivity(intent) }
        .onFailure { card?.update("打不开", "手机上没有能处理这件事的应用。") }.isSuccess

    private fun withCalendar(then: (Boolean) -> Unit) {
        if (phone.canUseCalendar()) return then(true)
        afterPermission = then
        requestPermissions(PhoneTools.calendarPermissions, CALENDAR)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        if (requestCode != CALENDAR) return
        val then = afterPermission ?: return
        afterPermission = null
        then(phone.canUseCalendar())
    }

    /** 不用 fullScroll，它会抢走输入框的焦点。 */
    private fun scrollToEnd() = scroll.post { scroll.smoothScrollTo(0, list.height) }

    private companion object {
        const val CALENDAR = 1
        const val MAX_CHATS = 5
    }
}
