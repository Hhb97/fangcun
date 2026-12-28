package com.example.npuchat

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 在别的应用里选中文字后，从选字菜单或“分享”打开的面板；也可以从控制中心打开，处理刚复制的文字。
 * 与聊天页共用同一个引擎，结果不写进聊天记录。
 */
class TextActivity : Activity() {
    private lateinit var engine: ChatEngine
    private lateinit var reply: ReplyView

    /** 要处理的文字。从剪贴板读取时，要等面板取得焦点后才有。 */
    private var source: String? = null
    private val preferences by lazy { getSharedPreferences("text", Context.MODE_PRIVATE) }
    private var request: ChatEngine.Request? = null
    private var result = ""

    var task = TextTask.TRANSLATE
        private set
    var running = false
        private set

    /** 只递增，用来忽略切换任务或关闭面板之前的回调。 */
    private var runCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.text_panel)
        window.setGravity(Gravity.BOTTOM)
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        engine = ChatEngine.acquire(this)
        reply = findViewById(R.id.reply)

        val tasks = findViewById<LinearLayout>(R.id.tasks)
        TextTask.entries.forEach { task ->
            val tab = layoutInflater.inflate(R.layout.text_task, tasks, false) as TextView
            tab.text = task.label
            tab.setOnClickListener { if (task != this.task || !running) start(task) }
            tasks.addView(tab)
        }
        findViewById<View>(R.id.close).setOnClickListener { finish() }
        findViewById<View>(R.id.copy).setOnClickListener {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, result))
            (it as TextView).setText(R.string.copied)
        }
        findViewById<View>(R.id.replace).setOnClickListener {
            setResult(RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, result))
            finish()
        }
        if (intent.action != ACTION_CLIPBOARD) {
            begin(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT) ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT))
        }
    }

    /** 系统只允许有焦点的应用读剪贴板。 */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || source != null) return
        begin(getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text)
    }

    private fun begin(text: CharSequence?) {
        val source = text?.toString()?.trim().orEmpty()
        this.source = source
        findViewById<TextView>(R.id.source).text = source
        show(R.id.source, source.isNotEmpty())
        // 上次用的那个直接开始，不用每次都选
        start(TextTask.entries.find { it.name == preferences.getString(KEY_TASK, null) } ?: TextTask.TRANSLATE)
    }

    override fun onStart() {
        super.onStart()
        FloatingBall.onActivityVisible(true)
    }

    /** 单独成为一个任务时不会出现在最近任务里，离开后就回不来了，留着只会一直占用模型的内存。 */
    override fun onStop() {
        super.onStop()
        FloatingBall.onActivityVisible(false)
        if (isTaskRoot && !isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        runCount++
        request?.cancel()
        engine.release()
        super.onDestroy()
    }

    private fun start(task: TextTask) {
        val source = source ?: return
        this.task = task
        preferences.edit().putString(KEY_TASK, task.name).apply()
        request?.cancel()
        val count = ++runCount
        val tasks = findViewById<LinearLayout>(R.id.tasks)
        TextTask.entries.forEachIndexed { index, it -> tasks.getChildAt(index).isSelected = it == task }

        val selected = ModelStore.selected(this)
            ?: return fail("还没有导入模型。", R.string.open_app) {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                finish()
            }
        val (model, accelerator) = selected
        if (source.isEmpty()) return fail(
            if (intent.action == ACTION_CLIPBOARD) "剪贴板里没有文字，请先复制一段。" else "没有收到文字。"
        )
        val tokens = ChatEngine.estimateTokens(ChatEngine.Question(source))
        val limit = task.maxTokens(model.contextTokens)
        if (tokens > limit) return fail("选中的文字太长，请少选一些，大约减到现在的 ${limit * 100 / tokens}%。")

        running = true
        result = ""
        showButtons()
        reply.showWaiting("正在加载模型")
        engine.load(model, accelerator) { loaded ->
            runOnUiThread {
                if (count != runCount) return@runOnUiThread
                loaded.onSuccess { generate(count) }
                    .onFailure { fail("模型加载失败：${it.message}", R.string.answer_again) { start(task) } }
            }
        }
    }

    private fun generate(count: Int) {
        val task = task
        val source = source ?: return
        reply.showWaiting("正在${task.label}")
        request = engine.send(
            "text", "", emptyList(), ChatEngine.Question(task.prompt(source)),
            onText = { piece ->
                runOnUiThread {
                    if (count != runCount) return@runOnUiThread
                    result += piece
                    val text = task.clean(result, source, done = false)
                    if (text.isNotEmpty()) reply.show(text, done = false)
                }
            },
            onEnd = { end -> runOnUiThread { if (count == runCount) complete(end) } },
            once = true,
        )
    }

    private fun complete(end: ChatEngine.End) {
        running = false
        result = task.clean(result, source.orEmpty(), done = true)
        val problem = when (end) {
            is ChatEngine.End.Done -> if (result.isEmpty()) "没有得到结果。" else ""
            ChatEngine.End.Stopped -> "已停止。"
            ChatEngine.End.Repeating -> "模型开始重复，已自动停止。"
            ChatEngine.End.ContextFull, is ChatEngine.End.Truncated -> "达到长度上限，结果不完整。"
            is ChatEngine.End.Failed -> "处理失败：${end.error.message}"
        }
        if (result.isEmpty()) return fail(problem, R.string.answer_again) { start(task) }
        reply.show(result, done = true)
        showButtons(problem)
    }

    private fun fail(message: String, action: Int? = null, onAction: () -> Unit = {}) {
        running = false
        result = ""
        reply.showPlaceholder(message)
        showButtons(action = action, onAction = onAction)
    }

    /** 只有完整的结果才能替换原文；总结不是用来替换的。 */
    private fun showButtons(problem: String = "", action: Int? = null, onAction: () -> Unit = {}) {
        val finished = !running && result.isNotEmpty()
        val editable = intent.action == Intent.ACTION_PROCESS_TEXT &&
            !intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false)
        findViewById<TextView>(R.id.problem).text = problem
        show(R.id.problem, problem.isNotEmpty())
        findViewById<TextView>(R.id.copy).setText(R.string.copy_code)
        show(R.id.copy, finished)
        show(R.id.replace, finished && problem.isEmpty() && editable && task != TextTask.SUMMARIZE)
        findViewById<TextView>(R.id.action).apply {
            when {
                running -> {
                    setText(R.string.stop_short)
                    setOnClickListener { stop() }
                }
                problem.isNotEmpty() -> {
                    setText(R.string.answer_again)
                    setOnClickListener { start(task) }
                }
                action != null -> {
                    setText(action)
                    setOnClickListener { onAction() }
                }
            }
        }
        show(R.id.action, running || problem.isNotEmpty() || action != null)
    }

    /** 还在加载模型时没有可以停的生成，直接结束这一次。 */
    private fun stop() {
        request?.cancel()
        runCount++
        complete(ChatEngine.End.Stopped)
    }

    private fun show(id: Int, visible: Boolean) {
        findViewById<View>(id).visibility = if (visible) View.VISIBLE else View.GONE
    }

    companion object {
        const val ACTION_CLIPBOARD = "com.example.npuchat.CLIPBOARD"
        private const val KEY_TASK = "task"
    }
}

/** 随内容变高，最多占屏幕的一半，再长就滚动。 */
class PanelScrollView(context: Context, attributes: AttributeSet?) : ScrollView(context, attributes) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val limit = resources.displayMetrics.heightPixels / 2
        val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) limit
        else MeasureSpec.getSize(heightMeasureSpec).coerceAtMost(limit)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST))
    }
}
