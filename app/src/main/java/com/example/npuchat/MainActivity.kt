package com.example.npuchat

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.example.npuchat.ChatSession.Phase
import java.io.File

class MainActivity : Activity(), ChatSession.Listener {
    private lateinit var session: ChatSession
    private lateinit var messages: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var scrollDown: View
    private lateinit var input: EditText
    private lateinit var send: ImageButton
    private lateinit var history: HistoryDrawer
    private val rows = HashMap<Message, View>()
    private var dialog: Dialog? = null
    private var player: MediaPlayer? = null
    private var speaking: Message? = null

    /** 刚打开系统的授权页面，回来时如果已允许就打开悬浮球。 */
    private var askedForBall = false
    private val speaker by lazy {
        Speaker(applicationContext, onStopped = ::stopSpeaking) {
            onError("无法朗读", "手机上没有可用的语音朗读服务，可以在系统设置里安装或启用。")
        }
    }

    /** 本次提问的回复，见 [reserveSpace]。打开旧对话时为空。 */
    private var latestReply: View? = null

    /** 停在底部时跟随新内容；用户往上翻时不打扰。 */
    private var following = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        messages = findViewById(R.id.messages)
        scroll = findViewById(R.id.scroll)
        scrollDown = findViewById(R.id.scroll_down)
        input = findViewById(R.id.input)
        send = findViewById(R.id.send)

        @Suppress("DEPRECATION")
        session = lastNonConfigurationInstance as ChatSession? ?: ChatSession(applicationContext)
        session.listener = this
        history = HistoryDrawer(this, session)

        findViewById<View>(R.id.new_chat).setOnClickListener { session.newChat() }
        findViewById<View>(R.id.history).setOnClickListener { history.open() }
        findViewById<View>(R.id.model).setOnClickListener { showModels() }
        findViewById<View>(R.id.setup_secondary).setOnClickListener { showModels() }
        findViewById<View>(R.id.add_image).setOnClickListener { showAttachments() }
        findViewById<View>(R.id.editing_cancel).setOnClickListener { cancelEditing() }
        findViewById<View>(R.id.draft_remove).setOnClickListener { session.removeDraft() }
        findViewById<View>(R.id.record).setOnClickListener { record() }
        findViewById<View>(R.id.recording_cancel).setOnClickListener { session.cancelRecording() }
        findViewById<View>(R.id.recording_send).setOnClickListener {
            session.sendRecording(input.text.toString().trim())
        }
        send.setOnClickListener {
            val typed = input.text.toString()
            when {
                session.phase is Phase.Generating || session.phase is Phase.Compacting -> session.stop()
                typed.isBlank() && session.draft != null -> submit(getString(R.string.describe_image))
                else -> submit(typed)
            }
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = updateComposer()
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        })
        findViewById<View>(R.id.ball).setOnClickListener { toggleBall() }
        findViewById<View>(R.id.assistant).setOnClickListener {
            history.close()
            startActivity(Intent(this, AssistantActivity::class.java))
        }
        findViewById<View>(R.id.context).setOnClickListener { showContext() }
        input.setOnFocusChangeListener { _, focused -> if (focused) session.prepareNow() }
        addSuggestions()
        setUpScrolling()

        session.chat.messages.forEach(::onMessageAdded)
        onPhaseChanged()
        onContextChanged()
        onDraftChanged()
        onRecordingChanged()
        if (savedInstanceState == null) openRequested(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openRequested(intent)
    }

    /** 从助手里点了找到的对话。 */
    private fun openRequested(intent: Intent) {
        val id = intent.getStringExtra(EXTRA_CHAT) ?: return
        session.chats.find { it.id == id }?.let(session::open)
    }

    @Deprecated("Deprecated in Java")
    override fun onRetainNonConfigurationInstance(): Any = session

    override fun onStart() {
        super.onStart()
        FloatingBall.onActivityVisible(true)
        session.onVisible()
    }

    /** 从系统设置授权回来，或重启手机后第一次打开，都在这里让悬浮球恢复。 */
    override fun onResume() {
        super.onResume()
        if (askedForBall) {
            askedForBall = false
            if (FloatingBall.isAllowed(this)) FloatingBall.setEnabled(this, true)
        } else {
            FloatingBall.sync(this)
        }
        updateBallSwitch()
    }

    override fun onStop() {
        super.onStop()
        FloatingBall.onActivityVisible(false)
        session.onHidden()
        stopPlaying()
        stopSpeaking()
        // 退到后台后系统不再提供声音，继续录没有意义
        if (!isChangingConfigurations) session.cancelRecording()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            history.isOpen -> history.close()
            session.editing -> cancelEditing()
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        speaker.release()
        if (isChangingConfigurations) session.listener = null else session.release()
        super.onDestroy()
    }

    // region 会话回调

    override fun onPhaseChanged() {
        val phase = session.phase
        val target = session.accelerator.name
        val (text, color) = when (phase) {
            Phase.NeedModel -> "未导入模型" to R.color.muted
            is Phase.Importing -> "正在导入 ${phase.percent}%" to R.color.busy
            Phase.Loading -> "正在加载到 $target" to R.color.busy
            is Phase.LoadFailed -> "$target 加载失败" to R.color.error
            Phase.Compacting -> "正在压缩前面的对话" to R.color.busy
            is Phase.Ready, Phase.Generating ->
                when {
                    session.currentReading != null -> getString(R.string.rereading) to R.color.busy
                    // 一直显示，免得忘了内容会发出去
                    session.inCloud -> getString(R.string.in_cloud) to if (phase is Phase.Generating) R.color.busy else R.color.ready
                    else -> "" to R.color.muted
                }
        }
        onContextChanged()
        findViewById<TextView>(R.id.title).text = session.model?.name ?: getString(R.string.app_name)
        // 一切正常时只留模型名
        findViewById<View>(R.id.status_row).setVisibleOrGone(text.isNotEmpty())
        findViewById<TextView>(R.id.status).text = text
        findViewById<ImageView>(R.id.status_dot).setColorFilter(getColor(color))
        findViewById<ReadingBar>(R.id.reading).reading = session.currentReading
        findViewById<View>(R.id.new_chat).setVisibleOrGone(session.chat.messages.isNotEmpty())

        findViewById<View>(R.id.add_image).setVisibleOrGone(session.model?.supportsImages == true)

        showSetup(phase)
        updateComposer()

        val busy = phase is Phase.Importing || phase is Phase.Loading || phase is Phase.Generating || phase is Phase.Compacting
        if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onChatChanged() {
        messages.removeAllViews()
        rows.clear()
        latestReply = null
        stopSpeaking()
        following = true
        scrollDown.setVisibleOrGone(false)
        session.chat.messages.forEach(::onMessageAdded)
        onPhaseChanged()
        onContextChanged()
    }

    override fun onContextChanged() {
        val chat = session.chat
        findViewById<ContextRing>(R.id.context).apply {
            usage = session.contextUsage
            setVisibleOrGone(chat.usedTokens > 0 || session.model?.contextChoices?.isNotEmpty() == true)
        }
        messages.findViewById<View>(R.id.compacted)?.let(messages::removeView)
        if (chat.summary.isEmpty()) return
        val divider = layoutInflater.inflate(R.layout.compacted, messages, false)
        divider.id = R.id.compacted
        divider.setOnClickListener {
            showDialog(AlertDialog.Builder(this).setTitle(R.string.summary_title).setMessage(chat.summary).setPositiveButton(android.R.string.ok, null).create())
        }
        val next = chat.messages.getOrNull(chat.summarized)?.let(rows::get)
        messages.addView(divider, if (next != null) messages.indexOfChild(next) else messages.childCount)
    }

    private fun showContext() {
        val used = session.chat.usedTokens.coerceAtMost(session.contextTokens)
        val sheet = Sheet(this, getString(R.string.context_title))
        val why = if (session.inCloud) "每次提问都会重发前面的对话，都算进额度。" else "模型一次只能记住这么多内容。"
        sheet.empty(
            "已用 $used / ${session.contextTokens} token（${(session.contextUsage * 100).toInt()}%）\n\n" +
                "${why}到 ${(Compaction.THRESHOLD * 100).toInt()}%，或剩下的位置不够写回答时，会自动把前面的对话压缩成摘要，聊天记录不会删除。"
        )
        val choices = session.model?.contextChoices.orEmpty()
        choices.forEach { tokens ->
            sheet.row(
                title = "${tokens / 1024}K" + if (tokens == choices.first()) "（推荐）" else "",
                detail = if (session.inCloud) "每次提问最多带上约 ${if (tokens < 20000) "1.6 万" else if (tokens < 40000) "3 万" else "13 万"}字，越长越费额度"
                else when (tokens) {
                    4096 -> "约 4 千字，用 CPU，最省内存"
                    8192 -> "约 8 千字，用 GPU，读满约 7 秒"
                    16384 -> "约 1.6 万字，用 GPU，读满约 20 秒"
                    else -> "约 3 万字，用 GPU，读满约 80 秒，多占 3 GB 内存"
                },
                selected = tokens == session.contextTokens,
                onDelete = null,
                onClick = { session.chooseContext(tokens) },
            )
        }
        sheet.action(getString(R.string.compact_now), session.canCompact) { withConsent { session.compact() } }
        showDialog(sheet)
    }

    override fun onDraftChanged() {
        val draft = session.draft
        findViewById<View>(R.id.draft).setVisibleOrGone(draft != null)
        findViewById<ImageView>(R.id.draft_image).setImageBitmap(draft?.let { BitmapFactory.decodeFile(it.path) })
        input.hint = getString(if (draft != null) R.string.describe_image else R.string.hint)
        findViewById<View>(R.id.editing).setVisibleOrGone(session.editing)
        updateComposer()
    }

    override fun onRecordingChanged() {
        val recording = session.recording
        findViewById<View>(R.id.recording).setVisibleOrGone(recording != null)
        findViewById<View>(R.id.typing).setVisibleOrGone(recording == null)
        updateComposer()
        if (recording == null) return
        val seconds = recording.durationMs / 1000
        val full = seconds >= Recorder.MAX_SECONDS
        findViewById<TextView>(R.id.recording_time).text =
            if (full) "已录满 ${Recorder.MAX_SECONDS} 秒，请发送" else "正在录音 ${DateUtils.formatElapsedTime(seconds)}"
        val scale = if (full) 1f else 1f + recording.level
        findViewById<View>(R.id.recording_level).apply {
            scaleX = scale
            scaleY = scale
        }
    }

    override fun onError(title: String, detail: String) = showDialog(
        AlertDialog.Builder(this).setTitle(title).setMessage(detail).setPositiveButton(android.R.string.ok, null).create()
    )

    override fun onMessageAdded(message: Message) {
        val layout = if (message.fromUser) R.layout.message_user else R.layout.message_model
        val row = layoutInflater.inflate(layout, messages, false)
        rows[message] = row
        messages.addView(row)
        if (message.fromUser) {
            // 多了一轮，上一条“重试”不再适用，也不用再占位
            latestReply?.minimumHeight = 0
            latestReply = null
            messages.children().forEach { it.findViewById<View>(R.id.retry)?.setVisibleOrGone(false) }
            row.findViewById<View>(R.id.text).setOnLongClickListener { showQuestionMenu(it, message); true }
        } else {
            row.findViewById<View>(R.id.copy).setOnClickListener { copy(message.text) }
            row.findViewById<View>(R.id.speak).setOnClickListener { speak(message) }
            row.findViewById<View>(R.id.retry).setOnClickListener { withConsent(again = true) { session.retry() } }
            row.findViewById<View>(R.id.more).setOnClickListener { showReplyMenu(it, message) }
            if (!message.done) {
                latestReply = row
                following = true
                hideKeyboard()
            }
        }
        onMessageChanged(message)
    }

    override fun onMessageChanged(message: Message) {
        val row = rows[message] ?: return
        if (message.fromUser) {
            val text = row.findViewById<TextView>(R.id.text)
            text.text = message.text
            text.setVisibleOrGone(message.text.isNotEmpty())
            message.audio?.let { audio ->
                row.findViewById<TextView>(R.id.audio).apply {
                    setVisibleOrGone(true)
                    this.text = "语音 ${DateUtils.formatElapsedTime((Recorder.durationMs(audio) + 500) / 1000)}"
                    contentDescription = "${getString(R.string.play_audio)}，${this.text}"
                    setOnClickListener { play(audio) }
                }
            }
            message.image?.let { image ->
                row.findViewById<ImageView>(R.id.image).apply {
                    setVisibleOrGone(true)
                    setImageBitmap(BitmapFactory.decodeFile(image.path))
                    setOnClickListener { showImage(image) }
                }
            }
            return
        }
        val reply = row.findViewById<ReplyView>(R.id.reply)
        if (message.text.isNotBlank()) {
            reply.show(message.text, message.done)
        } else {
            // 回复的前一条就是提问
            val question = session.chat.messages.getOrNull(session.chat.messages.indexOf(message) - 1)
            when {
                message.done -> reply.showPlaceholder("（没有回复内容）")
                session.compacting -> reply.showWaiting("正在压缩前面的对话")
                session.rereading || session.preparing == session.chat.id -> reply.showWaiting(getString(R.string.rereading))
                session.preparing != null -> reply.showWaiting("正在等上一个对话读完")
                question?.image != null -> reply.showWaiting("正在看图")
                question?.audio != null -> reply.showWaiting("正在听")
                else -> reply.showWaiting("正在思考")
            }
        }
        if (message.done) {
            row.findViewById<View>(R.id.footer).setVisibleOrGone(true)
            row.findViewById<TextView>(R.id.note).apply {
                text = message.note
                setVisibleOrGone(message.interrupted && message.note.isNotEmpty())
            }
            val hasText = message.text.isNotBlank()
            for (id in intArrayOf(R.id.copy, R.id.speak, R.id.more)) row.findViewById<View>(id).setVisibleOrGone(hasText)
            row.findViewById<View>(R.id.retry)
                .setVisibleOrGone(message.interrupted && message === session.chat.messages.last())
        }
    }

    // endregion

    private fun showSetup(phase: Phase) {
        val setup = findViewById<View>(R.id.setup)
        val title = findViewById<TextView>(R.id.setup_title)
        val body = findViewById<TextView>(R.id.setup_body)
        val error = findViewById<TextView>(R.id.setup_error)
        val progress = findViewById<ProgressBar>(R.id.setup_progress)
        val primary = findViewById<TextView>(R.id.setup_primary)
        val secondary = findViewById<View>(R.id.setup_secondary)

        // 已有对话时不遮住内容，加载状态看标题栏即可
        val visible = phase is Phase.NeedModel || phase is Phase.Importing || phase is Phase.LoadFailed ||
            (phase is Phase.Loading && session.chat.messages.isEmpty())
        setup.setVisibleOrGone(visible)
        findViewById<View>(R.id.composer).setVisibleOrGone(!visible)
        if (!visible) return

        val message = (phase as? Phase.LoadFailed)?.error
        error.text = message
        error.setVisibleOrGone(message != null)
        progress.setVisibleOrGone(phase is Phase.Importing || phase is Phase.Loading)
        progress.isIndeterminate = phase is Phase.Loading
        primary.setVisibleOrGone(phase is Phase.NeedModel || phase is Phase.LoadFailed)
        secondary.setVisibleOrGone(phase is Phase.LoadFailed)

        when (phase) {
            is Phase.Importing -> {
                title.text = "正在导入 ${phase.percent}%"
                body.text = "正在复制并校验文件，请不要离开此页面。"
                progress.progress = phase.percent
            }
            is Phase.LoadFailed -> {
                title.text = "没能加载到 ${session.accelerator}"
                body.text = "可以重新加载，或者换一个模型。"
                primary.setText(R.string.retry)
                primary.setOnClickListener { session.load() }
            }
            Phase.Loading -> {
                title.text = "正在加载模型"
                body.text = "正在把 ${session.model?.name} 加载到 ${session.accelerator}，第一次会慢一些。"
            }
            else -> {
                title.text = "导入模型"
                body.text = "选择下载好的模型文件，约 4.3 GB：\n${ModelStore.recommended.fileName}"
                primary.setText(R.string.choose_file)
                primary.setOnClickListener { pickModel() }
            }
        }
    }

    private fun updateComposer() {
        val fresh = session.phase is Phase.Ready && session.chat.messages.isEmpty()
        findViewById<View>(R.id.empty).setVisibleOrGone(fresh)
        findViewById<View>(R.id.suggestions)
            .setVisibleOrGone(fresh && input.text.isBlank() && session.draft == null && session.recording == null)

        val generating = session.phase is Phase.Generating || session.phase is Phase.Compacting
        send.setImageResource(if (generating) R.drawable.ic_stop else R.drawable.ic_send)
        send.contentDescription = getString(if (generating) R.string.stop else R.string.send)
        send.isEnabled = generating || (session.phase is Phase.Ready && (input.text.isNotBlank() || session.draft != null))
        send.alpha = if (send.isEnabled) 1f else 0.35f
        findViewById<View>(R.id.record).setVisibleOrGone(
            session.model?.supportsAudio == true && session.phase is Phase.Ready && input.text.isBlank()
        )
    }

    private fun addSuggestions() {
        val list = findViewById<LinearLayout>(R.id.suggestion_list)
        resources.getStringArray(R.array.suggestions).forEach { suggestion ->
            val view = TextView(this, null, 0, R.style.PrimaryButton).apply {
                text = suggestion
                textSize = 15f
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), 0, dp(18), 0)
                setBackgroundResource(R.drawable.button_outline)
                setTextColor(getColor(R.color.text))
                setOnClickListener { submit(suggestion) }
            }
            val params = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48))
            params.marginEnd = dp(8)
            list.addView(view, params)
        }
    }

    private fun setUpScrolling() {
        scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            following = distanceToEnd() < dp(48)
            scrollDown.setVisibleOrGone(!following)
        }
        // 内容变长或键盘弹出时，视图大小会变
        val keepAtEnd = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top == oldBottom - oldTop) return@OnLayoutChangeListener
            scroll.post(::reserveSpace)
            if (following) scroll.post(::scrollToEnd)
        }
        messages.addOnLayoutChangeListener(keepAtEnd)
        scroll.addOnLayoutChangeListener(keepAtEnd)
        scrollDown.setOnClickListener { scroll.smoothScrollBy(0, distanceToEnd()) }
    }

    /**
     * 刚提的问题停在屏幕顶部，回复在下面的空白里展开，写满一屏才开始滚动。
     * 做法是让回复至少占满问题以下的空间。
     */
    private fun reserveSpace() {
        val reply = latestReply ?: return
        val question = messages.getChildAt(messages.indexOfChild(reply) - 1) ?: return
        val space = (scroll.height - scroll.paddingBottom - question.height).coerceAtLeast(0)
        if (reply.minimumHeight != space) reply.minimumHeight = space
    }

    private fun distanceToEnd() =
        (messages.height + scroll.paddingBottom - scroll.height - scroll.scrollY).coerceAtLeast(0)

    private fun scrollToEnd() = scroll.scrollBy(0, distanceToEnd())

    private fun submit(text: String) {
        val message = text.trim()
        if (message.isEmpty() || session.phase !is Phase.Ready) return
        withConsent(again = session.editing) {
            send.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            // 点示例问题时保留已输入的内容
            if (message == input.text.toString().trim()) input.text.clear()
            session.send(message)
        }
    }

    /** 把用本地模型聊过的内容发给云端之前，先问一次。[again] 表示重发上一个问题，里面的图片也会发出去。 */
    private fun withConsent(again: Boolean = false, action: () -> Unit) {
        if (!session.needsConsent) return action()
        val withImage = again && session.chat.messages.lastOrNull { it.fromUser }?.image != null
        val sent = if (withImage) "这个对话前面的文字，和上一个问题里的图片，会一起发过去" else "这个对话前面的文字会一起发过去，以前的图片和语音不会"
        showDialog(
            AlertDialog.Builder(this)
                .setTitle("把前面的对话发给云端？")
                .setMessage("${session.model?.name} 在阿里云上运行。接着聊时，$sent。\n\n不想发的话，可以换回本地模型，或者开一个新对话。")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.send) { _, _ ->
                    session.allowCloud()
                    action()
                }
                .create()
        )
    }

    private fun hideKeyboard() {
        input.clearFocus()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun LinearLayout.children() = (0 until childCount).map(::getChildAt)

    private fun showModels() {
        val sheet = Sheet(this, "选择模型")
        val canSwitch = session.idle
        if (!canSwitch) sheet.empty("模型正在使用，稍后再切换。")
        else session.models.filter { it.cloud == null }.forEach { model ->
            val size = Formatter.formatShortFileSize(this, model.file.length())
            model.accelerators.forEachIndexed { index, accelerator ->
                sheet.row(
                    title = "${model.name} · $accelerator",
                    detail = "$size · ${model.fileName}",
                    selected = model == session.model && accelerator == session.accelerator,
                    // 同一个文件可以用两种硬件运行，只在第一行放删除按钮
                    onDelete = if (index > 0) null else { _ ->
                        confirmDelete("删除这个模型？", "${model.fileName} 会从应用里删除，再用时需要重新导入。") {
                            sheet.dismiss()
                            session.delete(model)
                        }
                    },
                    onClick = {
                        if (model != session.model || accelerator != session.accelerator) session.select(model, accelerator)
                    },
                )
            }
        }
        if (canSwitch) addCloudModels(sheet)
        sheet.action("导入其他模型", canSwitch) { pickModel() }
        showDialog(sheet)
    }

    private fun addCloudModels(sheet: Sheet) {
        val models = session.models.filter { it.cloud != null }
        if (models.isEmpty()) return
        val hasKey = Cloud.hasKey(this)
        models.forEach { model ->
            val used = Cloud.usedTokens(this, model.fileName)
            sheet.row(
                title = "${model.name} · 云端",
                detail = when {
                    !hasKey -> "需要填写 API Key"
                    used == 0L -> "消息会发给阿里云 · 还没用过"
                    used < 10_000 -> "消息会发给阿里云 · 本机已用 $used token"
                    else -> "消息会发给阿里云 · 本机已用 %.1f 万 token".format(used / 10_000.0)
                },
                selected = model == session.model,
                onDelete = null,
                onClick = {
                    if (!hasKey) showCloudSettings { session.select(model, Accelerator.CLOUD) }
                    else if (model != session.model) session.select(model, Accelerator.CLOUD)
                },
            )
        }
        sheet.option(R.drawable.ic_edit, getString(R.string.cloud_settings)) { showCloudSettings {} }
    }

    private fun showCloudSettings(onSaved: () -> Unit) {
        val hasKey = Cloud.hasKey(this)
        val view = layoutInflater.inflate(R.layout.cloud_settings, null)
        val key = view.findViewById<EditText>(R.id.cloud_key)
        val address = view.findViewById<EditText>(R.id.cloud_address)
        if (hasKey) key.setHint(R.string.cloud_key_saved)
        address.setText(Cloud.address(this))
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.cloud_settings)
            .setView(view)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save, null)
            .apply { if (hasKey) setNeutralButton(R.string.cloud_key_delete) { _, _ -> session.removeCloudKey() } }
            .create()
        showDialog(dialog)
        // 填错时不关闭，所以显示以后再设置
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val typed = key.text.toString().trim()
            when {
                typed.isEmpty() && !hasKey -> key.error = "请填写 API Key"
                typed.any { it.isWhitespace() || it.code !in 33..126 } -> key.error = "里面有不该有的字符，请重新复制"
                !Cloud.saveAddress(this, address.text.toString()) -> address.error = "这不是百炼的接口地址"
                else -> {
                    if (typed.isNotEmpty()) Cloud.saveKey(this, typed)
                    dialog.dismiss()
                    onSaved()
                }
            }
        }
    }

    /** 叠在列表上方，所以不走 [showDialog]，否则会关掉列表。 */
    private fun confirmDelete(title: String, detail: String, onConfirm: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(detail)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ -> onConfirm() }
            .show()
    }

    private fun showDialog(next: Dialog) {
        dialog?.dismiss()
        dialog = next
        next.show()
    }

    private fun toggleBall() {
        if (FloatingBall.isAllowed(this)) {
            FloatingBall.setEnabled(this, !FloatingBall.isEnabled(this))
            updateBallSwitch()
            return
        }
        showDialog(
            AlertDialog.Builder(this)
                .setTitle("允许显示在其他应用上面")
                .setMessage("悬浮球需要这个权限。在接下来的页面里打开“${getString(R.string.app_name)}”，再返回这里。\n\n只有点悬浮球时才会读取剪贴板，内容只在手机上处理。")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("去设置") { _, _ ->
                    askedForBall = true
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", packageName, null)))
                }
                .create()
        )
    }

    private fun updateBallSwitch() {
        findViewById<Switch>(R.id.ball_switch).isChecked = FloatingBall.isEnabled(this)
    }

    private fun record() {
        stopPlaying()
        stopSpeaking()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) session.startRecording()
        else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        if (requestCode != RECORD || results.isEmpty()) return
        if (results[0] == PackageManager.PERMISSION_GRANTED) session.startRecording()
        else onError("需要麦克风权限", "请在系统设置里允许“${getString(R.string.app_name)}”使用麦克风。录音只在手机上处理。")
    }

    /** 再点一次停止。 */
    private fun play(audio: File) {
        stopSpeaking()
        val wasPlaying = player != null
        stopPlaying()
        if (wasPlaying) return
        runCatching {
            player = MediaPlayer().apply {
                setDataSource(audio.path)
                setOnCompletionListener { stopPlaying() }
                prepare()
                start()
            }
        }.onFailure { stopPlaying() }
    }

    private fun stopPlaying() {
        player?.release()
        player = null
    }

    private fun showAttachments() {
        val sheet = Sheet(this, getString(R.string.add_image))
        sheet.option(R.drawable.ic_camera, getString(R.string.take_photo)) {
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                .putExtra(MediaStore.EXTRA_OUTPUT, session.cameraUri())
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            launch(intent, TAKE_PHOTO)
        }
        sheet.option(R.drawable.ic_image, getString(R.string.choose_image)) {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Intent(MediaStore.ACTION_PICK_IMAGES)
            else Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            launch(intent.setType("image/*"), PICK_IMAGE)
        }
        showDialog(sheet)
    }

    /** 长按自己的消息。只有最后一个问题能改，改了会重新回答。 */
    private fun showQuestionMenu(anchor: View, message: Message) {
        PopupMenu(this, anchor, Gravity.END).apply {
            menu.add(R.string.copy_code).setOnMenuItemClickListener { copy(message.text); true }
            if (session.phase is Phase.Ready && message === session.chat.messages.lastOrNull { it.fromUser }) {
                menu.add(R.string.edit).setOnMenuItemClickListener { edit(message); true }
            }
            show()
        }
    }

    private fun edit(message: Message) {
        session.editing = true
        input.setText(message.text)
        input.setSelection(input.text.length)
        input.requestFocus()
        getSystemService(InputMethodManager::class.java).showSoftInput(input, 0)
    }

    private fun cancelEditing() {
        session.editing = false
        input.text.clear()
    }

    private fun showReplyMenu(anchor: View, message: Message) {
        PopupMenu(this, anchor).apply {
            menu.add(R.string.share).setOnMenuItemClickListener {
                val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, message.text.trim())
                startActivity(Intent.createChooser(intent, null))
                true
            }
            if (message.note.startsWith(Message.STATS_PREFIX)) menu.add(message.note).isEnabled = false
            show()
        }
    }

    /** 再点一次停止。 */
    private fun speak(message: Message) {
        val previous = speaking
        stopSpeaking()
        if (previous === message) return
        stopPlaying()
        speaking = message
        updateSpeakButton(message)
        speaker.speak(Markdown.plain(message.text))
    }

    private fun stopSpeaking() {
        val message = speaking ?: return
        speaking = null
        speaker.stop()
        updateSpeakButton(message)
    }

    private fun updateSpeakButton(message: Message) {
        val button = rows[message]?.findViewById<ImageButton>(R.id.speak) ?: return
        val active = speaking === message
        button.setImageResource(if (active) R.drawable.ic_stop else R.drawable.ic_speak)
        button.contentDescription = getString(if (active) R.string.stop_speaking else R.string.speak)
    }

    private fun launch(intent: Intent, requestCode: Int): Boolean {
        @Suppress("DEPRECATION")
        runCatching { startActivityForResult(intent, requestCode) }
            .onFailure { onError("无法打开", "手机上没有可用的相机或相册应用。") }
        return true
    }

    private fun showImage(image: File) {
        val view = ImageView(this).apply {
            setImageBitmap(BitmapFactory.decodeFile(image.path))
            contentDescription = getString(R.string.sent_image)
        }
        val viewer = Dialog(this, android.R.style.Theme_Black_NoTitleBar)
        viewer.setContentView(view)
        view.setOnClickListener { viewer.dismiss() }
        showDialog(viewer)
    }

    // Android 13 起系统会自己弹出“已复制”的提示，低版本不另外提示
    private fun copy(text: String) =
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text.trim()))

    @Suppress("DEPRECATION")
    private fun pickModel() = startActivityForResult(ModelStore.pickIntent(), PICK_MODEL)

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data
        if (requestCode == PICK_MODEL && resultCode == RESULT_OK && uri != null) session.importModel(uri)
        if (requestCode == PICK_IMAGE && resultCode == RESULT_OK && uri != null) session.attach(uri)
        if (requestCode == TAKE_PHOTO && resultCode == RESULT_OK) session.attach(null)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun View.setVisibleOrGone(visible: Boolean) {
        visibility = if (visible) View.VISIBLE else View.GONE
    }

    companion object {
        const val EXTRA_CHAT = "chat"
        private const val PICK_MODEL = 1
        private const val PICK_IMAGE = 2
        private const val TAKE_PHOTO = 3
        private const val RECORD = 4
    }
}
