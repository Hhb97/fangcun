package com.example.npuchat

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message as ModelMessage
import com.google.ai.edge.litertlm.RepetitionPenaltyConfig
import java.io.File
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 只用指定的后端，不自动回退：加载成功就说明模型确实交给了它。
 * 所有操作由 [lock] 串行，生成结束前不会关闭原生对象。回调都在后台线程。
 *
 * 模型要占几 GB 内存，所以整个应用共用一个实例：用 [acquire] 取得，用完调用 [release]。
 */
class ChatEngine private constructor(context: Context) {
    data class Stats(val firstTokenMs: Long, val tokensPerSecond: Double)

    data class Question(val text: String, val image: File? = null, val audio: File? = null)

    /** 一问一答。 */
    data class Turn(val question: Question, val answer: String)

    sealed interface End {
        /** [usedTokens] 是这轮结束后上下文已用的长度。 */
        data class Done(val stats: Stats?, val usedTokens: Int) : End
        data object ContextFull : End
        data object Stopped : End

        /** 模型陷入循环，已主动停止。 */
        data object Repeating : End
        data class Failed(val error: Throwable) : End
    }

    /** 一次生成。取消只影响它自己，不会打断别处正在进行的生成。 */
    inner class Request internal constructor() {
        @Volatile
        internal var cancelled = false

        fun cancel() {
            cancelled = true
            if (running === this) runCatching { conversation?.cancelProcess() }
        }
    }

    private val nativeLibraryDir = context.applicationInfo.nativeLibraryDir
    private val cacheDir = context.cacheDir.path
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var engine: Engine? = null

    /** [engine] 里加载的模型和硬件。 */
    private var loaded: Pair<Model, Accelerator>? = null
    private var contextTokens = 0
    private var supportsImages = false
    private var supportsAudio = false
    private var audioTokensPerSecond = 0.0
    private var repetitionPenalty: RepetitionPenaltyConfig? = null

    /** [conversation] 对应的对话；为空表示它的状态不可靠，下次要用文字记录重建。 */
    @Volatile
    private var openChat: String? = null

    @Volatile
    private var conversation: Conversation? = null

    @Volatile
    private var running: Request? = null

    /** 已经加载好同一个模型时直接返回。 */
    fun load(model: Model, accelerator: Accelerator, onResult: (Result<Long>) -> Unit) {
        scope.launch {
            lock.withLock {
                if (loaded == model to accelerator) return@withLock onResult(Result.success(0))
                closeAll()
                val start = System.nanoTime()
                val result = runCatching {
                    val backend = when (accelerator) {
                        Accelerator.NPU -> Backend.NPU(nativeLibraryDir)
                        Accelerator.GPU -> Backend.GPU()
                        Accelerator.CPU -> Backend.CPU()
                    }
                    // 实测图像和语音编码在 CPU 上比 NPU 快，也更省内存；GPU 不支持。生成仍用 backend
                    val vision = if (model.supportsImages) Backend.CPU() else null
                    val audio = if (model.supportsAudio) Backend.CPU() else null
                    val created = Engine(
                        EngineConfig(model.file.path, backend, vision, audio, maxNumTokens = model.exactContextTokens, cacheDir = cacheDir)
                    )
                    engine = created
                    created.initialize()
                    contextTokens = model.contextTokens
                    supportsImages = model.supportsImages
                    supportsAudio = model.supportsAudio
                    audioTokensPerSecond = model.audioTokensPerSecond
                    // NPU 后端总是选概率最高的词，不加惩罚时 Gemma 3n 很容易复读。
                    // 实测 1.05 到 1.1 效果正常，1.2 会破坏菜谱、列表这类本来就有重复的内容
                    repetitionPenalty = model.repetitionPenalty?.let { RepetitionPenaltyConfig(repetitionPenalty = it, windowSize = 64) }
                    loaded = model to accelerator
                    elapsedMs(start)
                }
                result.onFailure {
                    Log.e(TAG, "Could not load ${model.fileName} on $accelerator", it)
                    closeAll()
                }
                onResult(result)
            }
        }
    }

    /** [summary] 和 [history] 是这个对话之前的内容，换了对话或上下文快满时用它们重建模型的记忆。 */
    fun send(
        chatId: String,
        summary: String,
        history: List<Turn>,
        question: Question,
        onText: (String) -> Unit,
        onEnd: (End) -> Unit,
    ): Request {
        val request = Request()
        scope.launch {
            lock.withLock {
                val end = try {
                    if (request.cancelled) return@withLock onEnd(End.Stopped)
                    val chat = conversationFor(chatId, summary, history, question)
                    running = request
                    if (request.cancelled) End.Stopped else generate(chat, question, onText)
                } catch (e: CancellationException) {
                    End.Stopped
                } catch (e: Throwable) {
                    Log.e(TAG, "Generation failed", e)
                    End.Failed(e)
                } finally {
                    running = null
                }
                if (end !is End.Done) openChat = null
                onEnd(end)
            }
        }
        return request
    }

    private fun conversationFor(chatId: String, summary: String, history: List<Turn>, question: Question): Conversation {
        val engine = checkNotNull(engine) { "模型未加载" }
        val needed = estimateTokens(question, audioTokensPerSecond) + replyRoom(contextTokens)
        require(needed < contextTokens) { "这条消息太长，请缩短后再发" }

        conversation?.let { open ->
            val used = runCatching { open.getTokenCount() }.getOrDefault(contextTokens)
            if (openChat == chatId && used + needed <= contextTokens) return open
        }

        // 正常情况下已经压缩过，放得下。万一放不下，就只留最近的内容
        var budget = contextTokens - needed - Compaction.estimateTokens(summary)
        val recent = history.takeLastWhile { turn ->
            budget -= estimateTokens(turn.question, audioTokensPerSecond) + estimateTokens(Question(turn.answer))
            budget >= 0
        }
        Log.i(TAG, "Rebuilding conversation with ${recent.size} of ${history.size} turns")
        openChat = null
        conversation?.close()
        conversation = null
        val opening = if (summary.isEmpty()) emptyList() else Compaction.opening(summary).let { (question, answer) ->
            listOf(ModelMessage.user(question), ModelMessage.model(answer))
        }
        val initial = opening + recent.flatMap { listOf(ModelMessage.user(contents(it.question)), ModelMessage.model(it.answer)) }
        return engine.createConversation(ConversationConfig(initialMessages = initial)).also {
            conversation = it
            openChat = chatId
        }
    }

    /** 换成了不能看图或听语音的模型时，至少让它知道这里有过图片或语音。 */
    private fun contents(question: Question): Contents {
        val parts = mutableListOf<Content>()
        question.image?.let { parts += if (supportsImages) Content.ImageFile(it.path) else Content.Text("（一张图片）") }
        question.audio?.let { parts += if (supportsAudio) Content.AudioFile(it.path) else Content.Text("（一段语音）") }
        parts += Content.Text(question.text.ifEmpty { "请直接回应这段语音。" })
        return Contents.of(parts)
    }

    private suspend fun generate(chat: Conversation, question: Question, onText: (String) -> Unit): End {
        val start = System.nanoTime()
        var firstMs = 0L
        var firstAt = 0L
        var lastAt = 0L
        var pieces = 0
        var contextFull = false
        var repeating = false
        val answer = StringBuilder()
        val replies = chat.sendMessageStream(contents(question), repetitionPenaltyConfig = repetitionPenalty)
        replies.catch { if (!repeating) throw it }.collect { message ->
            if (repeating) return@collect
            if (message.finishReason != null) {
                contextFull = message.finishReason == "max_tokens"
                return@collect
            }
            val piece = message.contents.toString()
            if (piece.isEmpty()) return@collect
            lastAt = System.nanoTime()
            if (pieces++ == 0) {
                firstAt = lastAt
                firstMs = elapsedMs(start)
            }
            onText(piece)
            answer.append(piece)
            if (isLooping(answer)) {
                repeating = true
                chat.cancelProcess()
            }
        }
        if (repeating) return End.Repeating
        if (contextFull) return End.ContextFull
        // 流式输出基本是一个 token 一段，所以速度是近似值
        val seconds = (lastAt - firstAt) / 1e9
        return End.Done(
            if (pieces > 1 && seconds > 0) Stats(firstMs, (pieces - 1) / seconds) else null,
            runCatching { chat.getTokenCount() }.getOrDefault(0),
        )
    }

    /** 对话内容被改过，下次按新的文字记录重建。 */
    fun forget() {
        openChat = null
    }

    /** 立刻卸载模型，用于模型被删除时。 */
    fun unload() {
        scope.launch { lock.withLock { closeAll() } }
    }

    /** 与 [acquire] 成对调用，在主线程。没人用之后过几秒才卸载，连续划词时不用反复加载。 */
    fun release() {
        if (--users == 0) main.postDelayed(unloadIfUnused, KEEP_LOADED_MS)
    }

    private val unloadIfUnused = Runnable {
        scope.launch { lock.withLock { if (users == 0) closeAll() } }
    }

    private fun closeAll() {
        openChat = null
        runCatching { conversation?.close() }
        conversation = null
        runCatching { engine?.close() }
        engine = null
        loaded = null
    }

    private fun elapsedMs(start: Long) = (System.nanoTime() - start) / 1_000_000

    companion object {
        private const val TAG = "NpuChat"
        /** 不能太长：应用退到后台约 10 秒后会被系统冻结，那时定时器不再运行，内存就一直占着。 */
        private const val KEEP_LOADED_MS = 5_000L
        private val main by lazy { Handler(Looper.getMainLooper()) }
        private var instance: ChatEngine? = null

        @Volatile
        private var users = 0

        /** 在主线程调用。 */
        fun acquire(context: Context): ChatEngine {
            val engine = instance ?: ChatEngine(context.applicationContext).also { instance = it }
            users++
            main.removeCallbacks(engine.unloadIfUnused)
            return engine
        }

        /** 结尾 48 个字符是否由同一小段（最多 12 个字符）反复组成。不含文字的分隔线不算。 */
        private fun isLooping(text: CharSequence): Boolean {
            if (text.length < 48) return false
            val tail = text.subSequence(text.length - 48, text.length)
            if (tail.none { it.isLetterOrDigit() }) return false
            return (1..12).any { period -> (period until tail.length).all { tail[it] == tail[it - period] } }
        }

        /** 少于这么多位置就不回答。聊天时会按 [Compaction.replyRoom] 提前压缩，留得更多。 */
        private fun replyRoom(contextTokens: Int) = minOf(contextTokens / 4, 1024)

        /** 每条消息另加格式标记。 */
        fun estimateTokens(question: Question, audioTokensPerSecond: Double = 25.0) =
            Compaction.estimateTokens(question.text) + 8 +
                (if (question.image != null) IMAGE_TOKENS else 0) +
                (question.audio?.let { ceil(Recorder.durationMs(it) / 1000.0 * audioTokensPerSecond).toInt() + 8 } ?: 0)

        /** 每张图 Gemma 3n 固定 256 个 token，Gemma 4 最多 280 个，另加首尾标记。 */
        private const val IMAGE_TOKENS = 288
    }
}
