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
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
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
    private val rows = HashMap<Message, View>()
    private var dialog: Dialog? = null
    private var player: MediaPlayer? = null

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

        findViewById<View>(R.id.new_chat).setOnClickListener { session.newChat() }
        findViewById<View>(R.id.history).setOnClickListener { showHistory() }
        findViewById<View>(R.id.model).setOnClickListener { showModels() }
        findViewById<View>(R.id.more).setOnClickListener(::showMenu)
        findViewById<View>(R.id.setup_secondary).setOnClickListener { showModels() }
        findViewById<View>(R.id.add_image).setOnClickListener(::showImageMenu)
        findViewById<View>(R.id.draft_remove).setOnClickListener { session.removeDraft() }
        findViewById<View>(R.id.record).setOnClickListener { record() }
        findViewById<View>(R.id.recording_cancel).setOnClickListener { session.cancelRecording() }
        findViewById<View>(R.id.recording_send).setOnClickListener {
            following = true
            session.sendRecording(input.text.toString().trim())
        }
        send.setOnClickListener {
            if (session.phase is Phase.Generating) session.stop() else submit(input.text.toString().ifBlank { if (session.draft != null) getString(R.string.describe_image) else "" })
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = updateSendButton()
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        })
        addSuggestions()
        setUpScrolling()

        session.chat.messages.forEach(::onMessageAdded)
        onPhaseChanged()
        onDraftChanged()
        onRecordingChanged()
    }

    @Deprecated("Deprecated in Java")
    override fun onRetainNonConfigurationInstance(): Any = session

    override fun onStop() {
        super.onStop()
        stopPlaying()
        // 退到后台后系统不再提供声音，继续录没有意义
        if (!isChangingConfigurations) session.cancelRecording()
    }

    override fun onDestroy() {
        dialog?.dismiss()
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
            is Phase.Ready -> {
                val load = phase.loadMs?.let { " · 加载用时 %.1f 秒".format(it / 1000.0) }.orEmpty()
                "$target 已就绪$load" to R.color.accent
            }
            Phase.Generating -> "$target 正在生成" to R.color.accent
        }
        findViewById<TextView>(R.id.title).text = session.model?.name ?: getString(R.string.app_name)
        findViewById<TextView>(R.id.status).text = text
        findViewById<ImageView>(R.id.status_dot).setColorFilter(getColor(color))
        findViewById<View>(R.id.new_chat).setVisibleOrGone(session.chat.messages.isNotEmpty())

        findViewById<View>(R.id.add_image).setVisibleOrGone(session.model?.supportsImages == true)

        showSetup(phase)
        updateEmptyState()
        updateSendButton()

        val busy = phase is Phase.Importing || phase is Phase.Loading || phase is Phase.Generating
        if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onChatChanged() {
        messages.removeAllViews()
        rows.clear()
        following = true
        scrollDown.setVisibleOrGone(false)
        session.chat.messages.forEach(::onMessageAdded)
        onPhaseChanged()
    }

    override fun onDraftChanged() {
        val draft = session.draft
        findViewById<View>(R.id.draft).setVisibleOrGone(draft != null)
        findViewById<ImageView>(R.id.draft_image).setImageBitmap(draft?.let { BitmapFactory.decodeFile(it.path) })
        input.hint = getString(if (draft != null) R.string.describe_image else R.string.hint)
        updateSendButton()
    }

    override fun onRecordingChanged() {
        val recording = session.recording
        findViewById<View>(R.id.recording).setVisibleOrGone(recording != null)
        findViewById<View>(R.id.typing).setVisibleOrGone(recording == null)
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
        if (!message.fromUser) {
            row.findViewById<View>(R.id.copy).setOnClickListener { copy(message.text) }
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
            reply.showPlaceholder(
                when {
                    message.done -> "（没有回复内容）"
                    question?.image != null -> "正在看图…"
                    question?.audio != null -> "正在听…"
                    else -> "正在思考…"
                }
            )
        }
        if (message.done) {
            row.findViewById<View>(R.id.footer).setVisibleOrGone(true)
            row.findViewById<TextView>(R.id.note).text = message.note
            row.findViewById<View>(R.id.copy).setVisibleOrGone(message.text.isNotBlank())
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

    private fun updateEmptyState() {
        findViewById<View>(R.id.empty)
            .setVisibleOrGone(session.phase is Phase.Ready && session.chat.messages.isEmpty())
    }

    private fun updateSendButton() {
        val generating = session.phase is Phase.Generating
        send.setImageResource(if (generating) R.drawable.ic_stop else R.drawable.ic_send)
        send.contentDescription = getString(if (generating) R.string.stop else R.string.send)
        send.isEnabled = generating || (session.phase is Phase.Ready && (input.text.isNotBlank() || session.draft != null))
        send.alpha = if (send.isEnabled) 1f else 0.35f
        findViewById<View>(R.id.record).setVisibleOrGone(
            session.model?.supportsAudio == true && session.phase is Phase.Ready && input.text.isBlank()
        )
    }

    private fun addSuggestions() {
        val container = findViewById<LinearLayout>(R.id.empty_content)
        resources.getStringArray(R.array.suggestions).forEach { suggestion ->
            val view = TextView(this, null, 0, R.style.PrimaryButton).apply {
                text = suggestion
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.button_outline)
                setTextColor(getColor(R.color.text))
                setOnClickListener { submit(suggestion) }
            }
            val params = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48))
            params.topMargin = dp(8)
            container.addView(view, params)
        }
    }

    private fun setUpScrolling() {
        scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            following = distanceToEnd() < dp(48)
            scrollDown.setVisibleOrGone(!following)
        }
        // 内容变长或键盘弹出时，视图大小会变
        val keepAtEnd = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop && following) scroll.post(::scrollToEnd)
        }
        messages.addOnLayoutChangeListener(keepAtEnd)
        scroll.addOnLayoutChangeListener(keepAtEnd)
        scrollDown.setOnClickListener { scroll.smoothScrollBy(0, distanceToEnd()) }
    }

    private fun distanceToEnd() =
        (messages.height + scroll.paddingBottom - scroll.height - scroll.scrollY).coerceAtLeast(0)

    private fun scrollToEnd() = scroll.scrollBy(0, distanceToEnd())

    private fun submit(text: String) {
        val message = text.trim()
        if (message.isEmpty() || session.phase !is Phase.Ready) return
        send.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        following = true
        if (message == input.text.toString().trim()) input.text.clear()
        session.send(message)
    }

    private fun showHistory() {
        val sheet = Sheet(this, "历史对话")
        val chats = session.chats
        if (chats.isEmpty()) sheet.empty("还没有对话。发出第一条消息后会自动保存。")
        chats.forEach { chat ->
            val now = System.currentTimeMillis()
            val time = if (now - chat.updatedAt < DateUtils.MINUTE_IN_MILLIS) "刚刚"
            else DateUtils.getRelativeTimeSpanString(chat.updatedAt, now, DateUtils.MINUTE_IN_MILLIS)
            sheet.row(
                title = chat.title,
                detail = "$time · ${chat.messages.count { it.fromUser }} 个问题",
                selected = chat.id == session.chat.id,
                onDelete = { row ->
                    confirmDelete("删除这个对话？", "“${chat.title}”会被永久删除，无法恢复。") {
                        session.delete(chat)
                        sheet.remove(row)
                    }
                },
                onClick = { session.open(chat) },
            )
        }
        showDialog(sheet)
    }

    private fun showModels() {
        val sheet = Sheet(this, "选择模型")
        val canSwitch = session.idle
        if (!canSwitch) sheet.empty("模型正在使用，稍后再切换。")
        else session.models.forEach { model ->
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
        sheet.action("导入其他模型", canSwitch) { pickModel() }
        showDialog(sheet)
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

    private fun record() {
        stopPlaying()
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

    private fun showImageMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(R.string.take_photo).setOnMenuItemClickListener {
                val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                    .putExtra(MediaStore.EXTRA_OUTPUT, session.cameraUri())
                    .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                launch(intent, TAKE_PHOTO)
            }
            menu.add(R.string.choose_image).setOnMenuItemClickListener {
                val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Intent(MediaStore.ACTION_PICK_IMAGES)
                else Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                launch(intent.setType("image/*"), PICK_IMAGE)
            }
            show()
        }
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

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor, Gravity.END).apply {
            menu.add(R.string.benchmark).setEnabled(session.idle).setOnMenuItemClickListener {
                session.unload()
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(this@MainActivity, BenchmarkActivity::class.java), BENCHMARK)
                true
            }
            show()
        }
    }

    // Android 13 起系统会自己弹出“已复制”的提示，低版本不另外提示
    private fun copy(text: String) =
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text.trim()))

    @Suppress("DEPRECATION")
    private fun pickModel() = startActivityForResult(ModelStore.pickIntent(), PICK_MODEL)

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == BENCHMARK) session.load()
        val uri = data?.data
        if (requestCode == PICK_MODEL && resultCode == RESULT_OK && uri != null) session.importModel(uri)
        if (requestCode == PICK_IMAGE && resultCode == RESULT_OK && uri != null) session.attach(uri)
        if (requestCode == TAKE_PHOTO && resultCode == RESULT_OK) session.attach(null)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun View.setVisibleOrGone(visible: Boolean) {
        visibility = if (visible) View.VISIBLE else View.GONE
    }

    private companion object {
        const val PICK_MODEL = 1
        const val BENCHMARK = 2
        const val PICK_IMAGE = 3
        const val TAKE_PHOTO = 4
        const val RECORD = 5
    }
}
