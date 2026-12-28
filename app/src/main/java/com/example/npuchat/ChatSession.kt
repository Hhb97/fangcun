package com.example.npuchat

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.util.UUID
import kotlin.concurrent.thread

/**
 * 界面背后的全部状态。Activity 因转屏或切换深浅色重建时继续保留，生成也不会中断。
 * 只在主线程读写；引擎的后台回调先切回主线程。
 */
class ChatSession(private val context: Context) {
    sealed interface Phase {
        data object NeedModel : Phase
        data class Importing(val percent: Int) : Phase
        data object Loading : Phase
        data class LoadFailed(val error: String) : Phase
        data class Ready(val loadMs: Long? = null) : Phase
        data object Generating : Phase

        /** 回复完以后，把前面的对话写成摘要。 */
        data object Compacting : Phase
    }

    interface Listener {
        fun onPhaseChanged()
        /** 换了一个对话。 */
        fun onChatChanged()
        fun onMessageAdded(message: Message)
        fun onMessageChanged(message: Message)
        fun onDraftChanged()
        fun onRecordingChanged()
        /** 上下文用量或摘要变了。 */
        fun onContextChanged()
        fun onError(title: String, detail: String)
    }

    var listener: Listener? = null
    var phase: Phase = Phase.NeedModel
        private set(value) {
            field = value
            listener?.onPhaseChanged()
        }

    var models = emptyList<Model>()
        private set
    var model: Model? = null
        private set
    var accelerator = Accelerator.NPU
        private set

    /** 正在用云端模型。 */
    val inCloud get() = accelerator == Accelerator.CLOUD

    private val main = Handler(Looper.getMainLooper())
    private val engine = ChatEngine.acquire(context)
    private val store = ChatStore.shared(context)
    private val images = ImageStore(context)
    private val preferences = context.getSharedPreferences("session", Context.MODE_PRIVATE)
    private val saved = store.loadAll().toMutableList()

    /** 可以发给云端的对话的 id。 */
    private val shared = context.getSharedPreferences("shared_chats", Context.MODE_PRIVATE)

    /** 准备随下一条消息发送的图片。 */
    var draft: File? = null
        private set(value) {
            if (field != value) field?.takeIf { it.parentFile == context.cacheDir }?.delete()
            field = value
            listener?.onDraftChanged()
        }

    /** 正在编辑最后一个问题，下次发送会替换它和它的回复。 */
    var editing = false
        set(value) {
            if (field == value) return
            field = value
            listener?.onDraftChanged()
        }

    class Recording(val durationMs: Long, val level: Float)

    /** 正在录音时不为空。 */
    var recording: Recording? = null
        private set(value) {
            field = value
            listener?.onRecordingChanged()
        }
    private var recorder: Recorder? = null

    /** 正在提前重读的对话的 id。 */
    var preparing: String? = null
        private set

    /** 这次提问要先重读前面的对话，出字之前一直是。 */
    var rereading = false
        private set
    private val prepare = Runnable(::prepareNow)

    /** 正在重读当前对话时不为空，用来显示进度。 */
    val currentReading: Reading? get() = reading?.takeIf { rereading || preparing == chat.id }
    private var reading: Reading? = null
    private var readingEstimate = 0.0
    private var readingKey = ""

    /** 正在生成的回复。 */
    private var active: Message? = null
    private var request: Generation? = null

    /** 正在写摘要，可能是在回复之前，也可能在回复之后。 */
    var compacting = false
        private set

    /** 只递增，用来忽略已经过时的加载结果。 */
    private var loadCount = 0

    /** 上次打开的对话；新对话发出第一条消息后才会保存。 */
    var chat: Chat = saved.find { it.id == preferences.getString(KEY_CHAT, null) } ?: Chat()
        private set(value) {
            field = value
            editing = false
            preferences.edit().putString(KEY_CHAT, value.id).apply()
            listener?.onChatChanged()
        }

    /** 不在屏幕上时不提前重读：引擎里可能正装着助手的模型。 */
    private var hidden = false

    /** 离开一段时间后已经交还引擎，回来时要重新加载。 */
    private var asleep = false
    private val sleep = object : Runnable {
        override fun run() {
            when {
                phase is Phase.Ready -> writeDigest {
                    asleep = true
                    engine.release()
                }
                // 等手头的事做完
                !idle -> main.postDelayed(this, SLEEP_AFTER_MS)
            }
        }
    }

    private var digesting: ChatEngine.Request? = null

    /**
     * 卸载模型之前，趁它还记着，把重读要很久的对话写成摘要。中途回来就取消，不影响对话。
     * 只为以后省时间，所以重读本来就快的不写。
     */
    private fun writeDigest(then: () -> Unit) {
        val chat = chat
        val slow = readingMs(turns(chat).map { it.second }, chat.summary) >= SLOW_READING_MS
        val room = contextTokens - chat.usedTokens >= Compaction.DIGEST_ROOM
        if (inCloud || accelerator == Accelerator.NPU || chat.digest.isNotEmpty() || !slow || !room || !engine.isOpen(chat.id)) return then()
        val count = chat.messages.size
        lateinit var request: ChatEngine.Request
        request = engine.digest(chat.id, Compaction.DIGEST) { text ->
            main.post {
                if (digesting !== request) return@post
                digesting = null
                if (text.isNotEmpty() && chat.messages.size == count && saved.any { it.id == chat.id }) {
                    chat.digest = text.take(MAX_DIGEST)
                    save(chat)
                }
                then()
            }
        }
        digesting = request
    }

    /** 隔了很久再打开时，用预先写好的摘要代替前面的内容，只原样保留最后一轮。相当于压缩，界面上会有标记。 */
    private fun useDigest(chat: Chat) {
        if (inCloud || chat.digest.isEmpty() || System.currentTimeMillis() - chat.updatedAt < OLD_AFTER_MS || engine.isOpen(chat.id)) return
        val last = turns(chat).lastOrNull()?.first ?: return
        chat.summary = chat.digest
        chat.summarized = last
        chat.digest = ""
        chat.usedTokens = estimate(chat)
        engine.forget(chat.id)
        save(chat)
        if (chat === this.chat) listener?.onContextChanged()
    }

    /** 按最近使用排序。 */
    val chats: List<Chat> get() = saved.sortedByDescending { it.updatedAt }

    /** 标题或内容里包含 [query] 的对话。 */
    fun search(query: String): List<Chat> {
        if (query.isEmpty()) return chats
        val found = store.search(query)
        return chats.filter { it.id in found }
    }
    val idle get() = phase !is Phase.Importing && phase !is Phase.Loading && phase !is Phase.Generating && phase !is Phase.Compacting

    init {
        images.clearDrafts()
        // 上次导入到一半被关闭时留下的文件
        context.filesDir.listFiles { file -> file.name.endsWith(".part") }?.forEach { it.delete() }
        refreshModels()
        val cloud = ModelStore.selectedCloud(context)
        if (cloud != null) select(cloud, Accelerator.CLOUD)
        else ModelStore.selected(context)?.let { (model, accelerator) -> select(model, accelerator) }
    }

    /** 悬浮球会让应用一直留在后台，系统无法自动回收内存，所以离开聊天页一会儿就卸载模型。 */
    fun onHidden() {
        hidden = true
        main.postDelayed(sleep, SLEEP_AFTER_MS)
    }

    fun onVisible() {
        hidden = false
        main.removeCallbacks(sleep)
        digesting?.cancel()
        digesting = null
        prepareSoon()
        // 用云端时，刚才划词加载的本地模型不用留着
        if (!asleep && inCloud) engine.unload()
        val model = model
        // 助手用的是另一个模型，回来要换回去
        if (!asleep && !inCloud && phase is Phase.Ready && model != null && !engine.holds(model, accelerator)) return load()
        if (!asleep) return
        asleep = false
        ChatEngine.acquire(context)
        load()
    }

    // region 模型

    fun select(model: Model, accelerator: Accelerator) {
        this.model = model
        this.accelerator = accelerator
        ModelStore.select(context, model, accelerator)
        load()
    }

    fun load() {
        val model = model ?: return
        val count = ++loadCount
        if (inCloud) {
            // 不用加载，顺便把本地模型占的内存还回去
            engine.unload()
            phase = Phase.Ready()
            return
        }
        phase = Phase.Loading
        engine.load(model, accelerator) { result ->
            main.post {
                if (count != loadCount) return@post
                phase = result.fold({ Phase.Ready(it) }, { Phase.LoadFailed(it.message ?: it.toString()) })
                prepareSoon()
            }
        }
    }

    fun importModel(uri: Uri) {
        if (!idle) return
        val before = phase
        phase = Phase.Importing(0)
        thread {
            val result = runCatching {
                ModelStore.import(context, uri) { percent -> main.post { phase = Phase.Importing(percent) } }
            }
            main.post {
                refreshModels()
                result.onSuccess { imported -> models.first { it.fileName == imported.fileName }.let { select(it, it.accelerators.first()) } }.onFailure {
                    phase = before
                    listener?.onError("没能导入模型", it.message ?: it.toString())
                }
            }
        }
    }

    fun delete(target: Model) {
        target.file.delete()
        // GPU 和 CPU 运行时会生成与模型差不多大的缓存，文件名以模型文件名开头
        context.cacheDir.listFiles { file -> file.name.startsWith(target.fileName) }?.forEach { it.delete() }
        refreshModels()
        if (target == model) selectLocal()
    }

    /** 当前的模型不能用了，换成一个本地模型。不会自动换成云端的。 */
    private fun selectLocal() {
        model = null
        accelerator = Accelerator.NPU
        val next = ModelStore.selected(context)
        if (next != null) {
            select(next.first, next.second)
        } else {
            loadCount++
            engine.unload()
            phase = Phase.NeedModel
        }
    }

    private fun refreshModels() {
        models = ModelStore.list(context) + ModelStore.listCloud(context)
    }

    /** 删掉 API Key 以后，云端模型就不能用了。 */
    fun removeCloudKey() {
        Cloud.saveKey(context, "")
        if (inCloud) selectLocal()
    }

    /** 当前对话里有没同意发给云端的内容，要先问用户。 */
    val needsConsent get() = inCloud && chat.messages.isNotEmpty() && !shared.contains(chat.id)

    fun allowCloud() = shared.edit().putBoolean(chat.id, true).apply()

    // endregion

    // region 对话

    fun newChat() {
        if (chat.messages.isNotEmpty()) open(Chat())
    }

    fun open(target: Chat) {
        if (target.id == chat.id) return
        interrupt()
        chat = target
        prepareSoon()
    }

    /** 停留一会儿才开始，免得只是翻看旧对话，或者马上要开新对话时白等。 */
    private fun prepareSoon() {
        main.removeCallbacks(prepare)
        main.postDelayed(prepare, PREPARE_AFTER_MS)
    }

    private fun startReading(chat: Chat, turns: List<ChatEngine.Turn>) {
        // 读到一半可能换了模型，所以先记下来
        readingKey = "reading:$accelerator:${model?.fileName}"
        readingEstimate = readingMs(turns, chat.summary)
        val factor = preferences.getString(readingKey, null)?.toDoubleOrNull()
        reading = Reading(SystemClock.elapsedRealtime(), (readingEstimate * (factor ?: 1.0)).toLong())
        listener?.onPhaseChanged()
    }

    private fun readingMs(turns: List<ChatEngine.Turn>, summary: String) =
        Reading.estimateMs(accelerator, Compaction.estimateTokens(summary) + turns.sumOf(::tokens))

    /** 读完了就用实际用时校准，下次更准。 */
    private fun endReading(succeeded: Boolean) {
        val finished = reading ?: return
        reading = null
        if (!succeeded) return
        val factor = preferences.getString(readingKey, null)?.toDoubleOrNull()
        val actual = SystemClock.elapsedRealtime() - finished.startedAt
        preferences.edit().putString(readingKey, Reading.calibrate(factor, readingEstimate, actual).toString()).apply()
    }

    /** 用户准备提问了，马上开始重读。已经读过，或者提问时要先压缩的，不用读。 */
    fun prepareNow() {
        main.removeCallbacks(prepare)
        val chat = chat
        if (inCloud || hidden || asleep || phase !is Phase.Ready || preparing != null || engine.isOpen(chat.id)) return
        useDigest(chat)
        val turns = turns(chat).map { it.second }
        if (turns.isEmpty() && chat.summary.isEmpty() || isCrowded(chat, ChatEngine.Question(""))) return
        preparing = chat.id
        startReading(chat, turns)
        engine.prepare(chat.id, chat.summary, turns) {
            main.post {
                endReading(succeeded = engine.isOpen(chat.id))
                preparing = null
                listener?.onPhaseChanged()
                active?.let { changed(this.chat, it) }
                if (this.chat !== chat) prepareSoon()
            }
        }
    }

    fun delete(target: Chat) {
        if (target.id == chat.id) {
            interrupt()
            chat = Chat()
        }
        saved.removeAll { it.id == target.id }
        engine.forget(target.id)
        shared.edit().remove(target.id).apply()
        store.delete(target)
    }

    fun deleteAll() {
        interrupt()
        chat = Chat()
        saved.forEach { engine.forget(it.id) }
        saved.clear()
        shared.edit().clear().apply()
        store.deleteAll()
    }

    fun rename(target: Chat, title: String) {
        target.customTitle = title.trim().take(60)
        save(target)
    }

    fun cameraUri(): Uri = images.cameraUri()

    /** [uri] 为空表示刚拍的照片。 */
    fun attach(uri: Uri?) {
        thread {
            val result = runCatching { images.prepare(uri ?: images.cameraPhoto()) }
            main.post {
                result.onSuccess { draft = it }.onFailure { listener?.onError("没能读取图片", it.message ?: it.toString()) }
            }
        }
    }

    fun removeDraft() {
        draft = null
    }

    /** 调用前要先取得录音权限。 */
    fun startRecording() {
        if (recorder != null || phase !is Phase.Ready) return
        try {
            recorder = Recorder { duration, level ->
                main.post { if (recorder != null) recording = Recording(duration, level) }
            }
            recording = Recording(0, 0f)
        } catch (e: Exception) {
            listener?.onError("无法录音", e.message ?: e.toString())
        }
    }

    fun cancelRecording() {
        val active = recorder ?: return
        recorder = null
        recording = null
        active.stop()
    }

    /** 结束录音并发送，[text] 和待发图片会一起带上。 */
    fun sendRecording(text: String) {
        val active = recorder ?: return
        recorder = null
        recording = null
        val pcm = active.stop()
        if (pcm == null) listener?.onError("没有录到声音", "请靠近麦克风，说完再点发送。")
        else sendAudio(text, pcm)
    }

    fun sendAudio(text: String, pcm: ByteArray) {
        if (phase !is Phase.Ready || needsConsent) return
        val file = File(context.filesDir, "audio/${UUID.randomUUID()}.wav")
        file.parentFile!!.mkdirs()
        Recorder.writeWav(file, pcm)
        send(text, file)
    }

    fun send(text: String, audio: File? = null) {
        if (phase !is Phase.Ready || needsConsent) return
        val image = draft?.let(images::keep)
        draft = null
        if (!editing) return ask(text, image, audio)
        editing = false
        val old = removeLastTurn() ?: return ask(text, image, audio)
        if (image != null) old.image?.delete()
        ask(text, image ?: old.image, audio ?: old.audio)
    }

    /** 重新回答最后一个问题。NPU 每次都选概率最高的词，说完的回复重来结果一样，所以只用于没说完的。 */
    fun retry() {
        if (phase !is Phase.Ready || needsConsent || chat.messages.lastOrNull()?.interrupted != true) return
        val question = removeLastTurn() ?: return
        ask(question.text, question.image, question.audio)
    }

    /** 去掉最后一问一答，返回那个问题。 */
    private fun removeLastTurn(): Message? {
        val index = chat.messages.indexOfLast { it.fromUser }
        if (index < 0) return null
        val question = chat.messages[index]
        chat.truncate(index)
        if (chat.summarized > index) {
            chat.summary = ""
            chat.summarized = 0
        }
        chat.usedTokens = estimate(chat)
        engine.forget(chat.id)
        listener?.onChatChanged()
        return question
    }

    private fun ask(text: String, image: File?, audio: File?) {
        val chat = chat
        // 能走到这里，说明已经同意，或者是新对话。用本地模型聊过以后又有了新内容，下次要重新问
        if (inCloud) allowCloud() else shared.edit().remove(chat.id).apply()
        useDigest(chat)
        chat.digest = ""
        val question = ChatEngine.Question(text, image, audio)
        val crowded = isCrowded(chat, question)
        val earlier = turns(chat)
        val reply = Message(fromUser = false)
        active = reply
        add(chat, Message(fromUser = true, text = text, image = image, audio = audio))
        add(chat, reply)
        if (saved.none { it.id == chat.id }) {
            saved += chat
            // 刚打开应用时的空白对话没有记过，不记的话，重开后回不到这里
            preferences.edit().putString(KEY_CHAT, chat.id).apply()
        }
        save(chat)
        phase = Phase.Generating
        // 剩下的位置不够写回答时，先压缩再回答
        if (crowded) compact(chat, earlier) { stopped ->
            if (stopped) finish(chat, reply, ChatEngine.End.Stopped) else answer(chat, question, reply)
        }
        else answer(chat, question, reply)
    }

    private fun answer(chat: Chat, question: ChatEngine.Question, reply: Message) {
        // 这时 chat 里已经有刚提的问题和空的回复，turns 会略过没有回复的问题
        val history = turns(chat).map { it.second }
        rereading = !inCloud && (history.isNotEmpty() || chat.summary.isNotEmpty()) && !engine.isOpen(chat.id) && preparing != chat.id
        if (rereading) startReading(chat, history)
        changed(chat, reply)
        request = generate(
            chat.id, chat.summary, history, question,
            onText = { piece ->
                main.post {
                    if (rereading) {
                        rereading = false
                        endReading(succeeded = true)
                        listener?.onPhaseChanged()
                    }
                    reply.text += piece
                    changed(chat, reply)
                }
            },
            onEnd = { end -> main.post { finish(chat, reply, end) } },
        )
    }

    private fun generate(
        chatId: String, summary: String, history: List<ChatEngine.Turn>, question: ChatEngine.Question,
        onText: (String) -> Unit, onEnd: (ChatEngine.End) -> Unit, once: Boolean = false,
    ): Generation {
        val model = model
        return if (model?.cloud != null) Cloud.send(context, model, summary, history, question, onText, onEnd)
        else engine.send(chatId, summary, history, question, onText, onEnd, once)
    }

    fun stop() {
        request?.cancel()
        // 排在重读后面的提问还没开始，不用等它，直接结束
        val reply = active
        if (preparing != null && !compacting && reply != null) finish(chat, reply, ChatEngine.End.Stopped)
    }

    fun release() {
        cancelRecording()
        listener = null
        stop()
        main.removeCallbacks(sleep)
        main.removeCallbacks(prepare)
        digesting?.cancel()
        digesting = null
        if (!asleep) engine.release()
    }

    /** 离开正在生成的对话：停止生成，已有的内容照常保存，界面立刻可用。 */
    private fun interrupt() {
        if (active == null && phase !is Phase.Compacting) return
        active = null
        stop()
        if (rereading) {
            rereading = false
            endReading(succeeded = false)
        }
        phase = Phase.Ready()
    }

    private fun finish(chat: Chat, reply: Message, end: ChatEngine.End) {
        // 已经按停止处理过的，引擎稍后还会再报告一次
        if (reply.done) return
        reply.done = true
        if (rereading) {
            rereading = false
            endReading(succeeded = false)
        }
        reply.note = when (end) {
            is ChatEngine.End.Done -> end.stats?.let {
                "${Message.STATS_PREFIX} ${it.firstTokenMs} 毫秒 · 约 ${it.tokensPerSecond.toInt()} token/秒"
            }.orEmpty()
            ChatEngine.End.Stopped -> "已停止"
            ChatEngine.End.Repeating -> "模型开始重复，已自动停止"
            ChatEngine.End.ContextFull, is ChatEngine.End.Truncated -> "回复达到长度上限，发“继续”可以接着说"
            is ChatEngine.End.Failed -> "生成失败：${end.error.message}"
        }
        chat.usedTokens = when (end) {
            is ChatEngine.End.Done -> end.usedTokens
            is ChatEngine.End.Truncated -> end.usedTokens
            ChatEngine.End.ContextFull -> contextTokens
            else -> estimate(chat)
        }
        changed(chat, reply)
        // 对话可能在停止期间被删除
        if (saved.any { it.id == chat.id }) save(chat)
        if (reply !== active) return
        active = null
        listener?.onContextChanged()
        if (contextUsage >= Compaction.THRESHOLD && end !is ChatEngine.End.Failed) return compact()
        phase = Phase.Ready()
        // 没说完的回复会让模型的状态作废，趁用户还没提下一个问题先重读
        prepareSoon()
    }

    /** 没有得到回复的问题不算，否则模型会看到两条连续的提问。已经压缩的不算。前一项是问题的位置。 */
    private fun turns(chat: Chat): List<Pair<Int, ChatEngine.Turn>> = (chat.summarized until chat.messages.size - 1).mapNotNull { index ->
        val question = chat.messages[index]
        val answer = chat.messages[index + 1]
        if (!question.fromUser || answer.fromUser || answer.text.isBlank()) null
        else index to ChatEngine.Turn(ChatEngine.Question(question.text, question.image, question.audio), answer.text)
    }

    // region 上下文

    val contextTokens: Int get() = model?.contextTokens ?: 1

    /** 剩下的位置不够写回答，要先压缩。问题本身就太长时，压缩也没有用。 */
    private fun isCrowded(chat: Chat, question: ChatEngine.Question): Boolean {
        val room = contextTokens - Compaction.replyRoom(contextTokens) - tokens(question)
        return room > 0 && (if (chat.usedTokens == 0) estimate(chat) else chat.usedTokens) > room
    }

    /** 0 到 1。 */
    val contextUsage: Double get() = (chat.usedTokens.toDouble() / contextTokens).coerceIn(0.0, 1.0)

    fun chooseContext(tokens: Int) {
        val current = model ?: return
        if (!idle || tokens == current.contextTokens) return
        ModelStore.chooseContext(context, current, tokens)
        refreshModels()
        // 实测读 1.5 万字，CPU 要 143 秒，GPU 只要 22 秒；短的时候 CPU 更省内存，加载也快
        val hardware = if (!inCloud && tokens > current.contextChoices.first()) Accelerator.GPU else current.accelerators.first()
        models.find { it.fileName == current.fileName }?.let { select(it, hardware) }
        listener?.onContextChanged()
    }

    val canCompact: Boolean get() = phase is Phase.Ready && turns(chat).isNotEmpty()

    private fun tokens(question: ChatEngine.Question) =
        ChatEngine.estimateTokens(question, model?.audioTokensPerSecond ?: 25.0)

    /** 重读时不含图片和语音。 */
    private fun tokens(turn: ChatEngine.Turn) =
        tokens(ChatEngine.Question(ChatEngine.retold(turn.question))) + tokens(ChatEngine.Question(turn.answer))

    private fun estimate(chat: Chat) = Compaction.estimateTokens(chat.summary) + turns(chat).sumOf { tokens(it.second) }

    /** 压缩当前的对话。 */
    fun compact() {
        if (needsConsent) return
        val chat = chat
        phase = Phase.Compacting
        compact(chat, turns(chat)) {
            if (phase !is Phase.Compacting || chat !== this.chat) return@compact
            phase = Phase.Ready()
            prepareSoon()
        }
    }

    /**
     * 让模型把 [turns] 里较早的部分写成摘要，最近的原样保留。写不出来时保持原样，发送时会只留最近的内容。
     * [then] 的参数表示是不是用户停止的。
     */
    private fun compact(chat: Chat, turns: List<Pair<Int, ChatEngine.Turn>>, then: (stopped: Boolean) -> Unit) {
        val keep = Compaction.keepCount(turns.map { tokens(it.second) }, contextTokens / 4).coerceAtMost(turns.size - 1)
        val old = turns.dropLast(keep.coerceAtLeast(0))
        if (old.isEmpty()) return then(false)
        val end = old.last().first + 2
        val text = StringBuilder()
        compacting = true
        active?.let { changed(chat, it) }
        request = generate(
            "compact", "", emptyList(), ChatEngine.Question(Compaction.prompt(chat.summary, old.map { it.second }, contextTokens * 6 / 10)),
            onText = { piece -> main.post { text.append(piece) } },
            onEnd = { result ->
                main.post {
                    compacting = false
                    val summary = text.trim().toString().take(minOf(contextTokens / 5, 800))
                    val finished = result is ChatEngine.End.Done || result is ChatEngine.End.ContextFull
                    if (finished && summary.isNotEmpty()) {
                        chat.summary = summary
                        chat.summarized = end
                        chat.usedTokens = estimate(chat)
                        engine.forget(chat.id)
                        if (saved.any { it.id == chat.id }) save(chat)
                    }
                    active?.let { changed(chat, it) }
                    if (chat === this.chat) listener?.onContextChanged()
                    then(result is ChatEngine.End.Stopped)
                }
            },
            once = true,
        )
    }

    // endregion

    private fun add(chat: Chat, message: Message) {
        chat.messages += message
        chat.updatedAt = System.currentTimeMillis()
        listener?.onMessageAdded(message)
    }

    private fun changed(chat: Chat, message: Message) {
        if (chat === this.chat) listener?.onMessageChanged(message)
    }

    private fun save(chat: Chat) = store.save(chat)

    // endregion

    private companion object {
        const val KEY_CHAT = "chat"
        const val SLEEP_AFTER_MS = 60_000L
        const val PREPARE_AFTER_MS = 1_500L

        /** 超过一天没聊，就只读摘要。 */
        const val OLD_AFTER_MS = 24 * 60 * 60_000L
        const val SLOW_READING_MS = 4_000.0
        const val MAX_DIGEST = 800
    }
}
