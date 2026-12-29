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
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message as ModelMessage
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.RepetitionPenaltyConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.tool
import java.io.File
import java.util.concurrent.ConcurrentHashMap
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

        /** 达到单次回复的长度上限，上下文还没有满。只有云端模型会这样。 */
        data class Truncated(val usedTokens: Int) : End
        data object Stopped : End

        /** 模型陷入循环，已主动停止。 */
        data object Repeating : End
        data class Failed(val error: Throwable) : End
    }

    /** 一次生成。取消只影响它自己，不会打断别处正在进行的生成。 */
    inner class Request internal constructor() : Generation {
        @Volatile
        internal var cancelled = false

        override fun cancel() {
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
    @Volatile
    private var loaded: Pair<Model, Accelerator>? = null
    private var contextTokens = 0
    private var supportsImages = false
    private var supportsAudio = false
    private var audioTokensPerSecond = 0.0
    private var repetitionPenalty: RepetitionPenaltyConfig? = null

    /**
     * 模型还记着的对话，最近用过的排在最后，切回来不用重读。每个要占几十到几百 MB 内存。
     * 只在持有 [lock] 时修改。状态不可靠的会立刻移除，下次用文字记录重建。
     */
    private val open = LinkedHashMap<String, Conversation>()

    /** [open] 的键，供其他线程查看。 */
    @Volatile
    private var openChats = emptySet<String>()

    /** 内容已经变了、不能再用的对话。立刻标记，不用等 [lock]，这样紧接着的提问也不会用到旧状态。 */
    private val outdated: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 正在生成的对话。 */
    @Volatile
    private var conversation: Conversation? = null

    @Volatile
    private var running: Request? = null

    /** 后台写摘要。用户要用模型时让路。 */
    @Volatile
    private var background: Request? = null

    /** 聊天和助手可能用不同的模型，回到自己的界面时要看一下是不是已经被换掉了。 */
    fun holds(model: Model, accelerator: Accelerator) = loaded == model to accelerator

    /**
     * 已经加载好同一个模型时直接返回。
     * 排队等到能加载时，如果 [wanted] 返回 false，说明用户已经离开，就不再加载，也不回调。
     */
    fun load(model: Model, accelerator: Accelerator, wanted: () -> Boolean = { true }, onResult: (Result<Long>) -> Unit) {
        scope.launch {
            lock.withLock {
                if (!wanted()) return@withLock
                if (loaded == model to accelerator) return@withLock onResult(Result.success(0))
                closeAll()
                val start = System.nanoTime()
                val result = runCatching {
                    val cpu = Backend.CPU(threadCount = CPU_THREADS)
                    // 只影响 NPU：挑下一个字时用更快的指令，结果不变。实测 Gemma 4 从每秒 12 个字段提到 17 个
                    @OptIn(ExperimentalApi::class)
                    ExperimentalFlags.enableNeonForNpuGreedySampling = true
                    val backend = when (accelerator) {
                        Accelerator.NPU -> Backend.NPU(nativeLibraryDir)
                        Accelerator.GPU -> Backend.GPU()
                        Accelerator.CPU -> cpu
                        Accelerator.CLOUD -> error("云端模型不在手机上加载")
                    }
                    // 实测图像和语音编码在 CPU 上比 NPU 快，也更省内存；GPU 不支持。生成仍用 backend
                    val vision = if (model.supportsImages) cpu else null
                    val audio = if (model.supportsAudio) cpu else null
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
        /** 划词、压缩这类只问一次的，用完就丢，不挤掉聊天的对话。 */
        once: Boolean = false,
    ): Request {
        val request = Request()
        background?.cancel()
        scope.launch {
            lock.withLock {
                val end = try {
                    if (request.cancelled) return@withLock onEnd(End.Stopped)
                    val chat = conversationFor(chatId, summary, history, question)
                    conversation = chat
                    running = request
                    if (request.cancelled) End.Stopped else generate(chat, question, onText)
                } catch (e: CancellationException) {
                    End.Stopped
                } catch (e: Throwable) {
                    Log.e(TAG, "Generation failed", e)
                    End.Failed(e)
                } finally {
                    running = null
                    conversation = null
                }
                if (end !is End.Done || once) close(chatId)
                onEnd(end)
            }
        }
        return request
    }

    /** 模型现在记着的是不是这个对话。不是的话，下次提问前要重读。 */
    fun isOpen(chatId: String) = chatId in openChats && chatId !in outdated

    /**
     * 提前把对话读进去，提问时就不用等。开始以后无法中途打断，后面的操作都要等它读完。
     * 读不成也没关系，提问时会再读一次。
     */
    fun prepare(chatId: String, summary: String, history: List<Turn>, onEnd: () -> Unit) {
        scope.launch {
            lock.withLock {
                try {
                    if (engine != null && !isOpen(chatId)) conversationFor(chatId, summary, history, Question(""), readNow = true)
                } catch (e: Throwable) {
                    Log.w(TAG, "Could not read the conversation ahead", e)
                } finally {
                    onEnd()
                }
            }
        }
    }

    private fun conversationFor(
        chatId: String, summary: String, history: List<Turn>, question: Question, readNow: Boolean = false,
    ): Conversation {
        val engine = checkNotNull(engine) { "模型未加载" }
        val needed = estimateTokens(question, audioTokensPerSecond) + replyRoom(contextTokens)
        require(needed < contextTokens) { "这条消息太长，请缩短后再发" }

        if (outdated.remove(chatId)) close(chatId)
        open.remove(chatId)?.let { chat ->
            val used = runCatching { chat.getTokenCount() }.getOrDefault(contextTokens)
            if (used + needed <= contextTokens) {
                open[chatId] = chat // 移到最后
                return chat
            }
            runCatching { chat.close() }
        }

        // 正常情况下已经压缩过，放得下。万一放不下，就只留最近的内容
        val hasMedia = history.any { it.question.image != null || it.question.audio != null }
        var budget = contextTokens - needed - Compaction.estimateTokens(summary) - (if (hasMedia) Compaction.estimateTokens(OMITTED) else 0)
        val recent = history.takeLastWhile { turn ->
            budget -= estimateTokens(Question(retold(turn.question))) + estimateTokens(Question(turn.answer))
            budget >= 0
        }
        Log.i(TAG, "Rebuilding conversation with ${recent.size} of ${history.size} turns")
        // 留着的对话还记得图片和语音，重读就没有了。GPU 上切换和重读一样慢，不多留
        // 会话很长时，每个要占 1 GB 以上，也只留 1 个
        val limit = if (loaded?.second != Accelerator.GPU && contextTokens <= 4096) KEEP_CHATS else 1
        while (open.size >= limit) close(open.keys.first())
        val opening = if (summary.isEmpty()) emptyList() else Compaction.opening(summary).let { (question, answer) ->
            listOf(ModelMessage.user(question), ModelMessage.model(answer))
        }
        val omitted = if (!hasMedia) emptyList() else listOf(ModelMessage.user(OMITTED), ModelMessage.model("好的。"))
        val initial = opening + omitted + recent.flatMap { listOf(ModelMessage.user(retold(it.question)), ModelMessage.model(it.answer)) }
        return engine.createConversation(ConversationConfig(initialMessages = initial, prefillPrefaceOnInit = readNow)).also {
            open[chatId] = it
            openChats = open.keys.toSet()
        }
    }

    private fun contents(question: Question): Contents {
        val parts = mutableListOf<Content>()
        // 换成了不能看图或听语音的模型时，至少让它知道这里有图片或语音
        question.image?.let { parts += if (supportsImages) Content.ImageFile(it.path) else Content.Text("（一张图片）") }
        question.audio?.let { parts += if (supportsAudio) Content.AudioFile(it.path) else Content.Text("（一段语音）") }
        parts += Content.Text(question.text.ifEmpty {
            // 说得含糊时，模型有时会只把语音转写一遍
            if (question.image != null) "请看图回答语音里的问题，不要复述问题。" else "请直接回答这段语音，不要复述。"
        })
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
    fun forget(chatId: String) {
        outdated += chatId
        scope.launch { lock.withLock { if (outdated.remove(chatId)) close(chatId) } }
    }

    /**
     * 趁模型还记着这个对话，请它写一份摘要。在副本上进行，CPU 上测过不影响原来的对话；
     * 别的硬件没有测过，所以写完就丢掉原来的状态。
     * 做不成时 [onEnd] 得到空字符串。
     */
    fun digest(chatId: String, instruction: String, onEnd: (String) -> Unit): Request {
        val request = Request()
        background = request
        scope.launch {
            lock.withLock {
                val text = StringBuilder()
                var end: End? = null
                try {
                    val chat = open[chatId]?.takeIf { chatId !in outdated }
                    if (chat != null && !request.cancelled) chat.clone().use { copy ->
                        conversation = copy
                        running = request
                        if (!request.cancelled) end = generate(copy, Question(instruction)) { text.append(it) }
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "Could not write the digest", e)
                } finally {
                    running = null
                    conversation = null
                    if (background === request) background = null
                    if (loaded?.second != Accelerator.CPU) close(chatId)
                }
                onEnd(if (end is End.Done && !request.cancelled) text.trim().toString() else "")
            }
        }
        return request
    }

    /** 模型要么调用工具，要么直接回答。 */
    data class Reply(val calls: List<AssistantTools.Call>, val text: String)

    /** 已经读完工具说明的对话和它的说明。每句指令都从它的副本开始，不用重读。 */
    private var toolBase: Pair<String, Conversation>? = null

    /** 只交给程序决定要不要执行，不会自动运行。 */
    private class Described(private val description: String) : OpenApiTool {
        override fun getToolDescriptionJsonString() = description
        override fun execute(paramsJsonString: String): String = error("工具不能自动执行")
    }

    private fun toolBase(system: String): Conversation {
        toolBase?.let { (key, base) -> if (key == system) return base else runCatching { base.close() } }
        toolBase = null
        val config = ConversationConfig(
            systemInstruction = Contents.of(system),
            tools = AssistantTools.descriptions.map { tool(Described(it)) },
            // 总是选概率最高的，同一句话每次结果一样
            samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 1.0),
            automaticToolCalling = false,
            prefillPrefaceOnInit = true,
        )
        return checkNotNull(engine) { "模型未加载" }.createConversation(config).also { toolBase = system to it }
    }

    /** 提前读工具说明，下达指令时就不用等。 */
    fun prepareTools(system: String) {
        scope.launch {
            lock.withLock { runCatching { if (engine != null) toolBase(system) }.onFailure { Log.w(TAG, "Could not read the tools ahead", it) } }
        }
    }

    /**
     * 让模型决定用哪些工具。每句指令互相独立。取消时 [onEnd] 得到空。
     * 可能不止一件事时，每得到一批调用就交给 [onCalls]，再问还有没有；[onEnd] 得到全部。
     */
    fun act(
        system: String, instruction: String, onText: (String) -> Unit, onCalls: (List<AssistantTools.Call>) -> Unit, onEnd: (Result<Reply>?) -> Unit,
    ): Request {
        val request = Request()
        background?.cancel()
        scope.launch {
            lock.withLock {
                val result = try {
                    if (request.cancelled) null else toolBase(system).clone().use { chat ->
                        conversation = chat
                        running = request
                        val calls = mutableListOf<AssistantTools.Call>()
                        val text = StringBuilder()
                        var next = ModelMessage.user(instruction)
                        for (step in 1..MAX_STEPS) {
                            if (request.cancelled) break
                            val found = mutableListOf<AssistantTools.Call>()
                            chat.sendMessageStream(next).collect { message ->
                                message.toolCalls.mapTo(found) { AssistantTools.Call(it.name, it.arguments) }
                                val piece = if (message.finishReason == null) message.contents.toString() else ""
                                // 调用过工具以后的话不要，以实际执行的为准
                                if (piece.isEmpty() || calls.isNotEmpty()) return@collect
                                text.append(piece)
                                onText(piece)
                                if (isLooping(text)) chat.cancelProcess()
                            }
                            val fresh = found.distinct() - calls.toSet()
                            if (fresh.isEmpty()) break
                            calls += fresh
                            if (!request.cancelled) onCalls(fresh)
                            if (!AssistantTools.mayHaveMore(instruction)) break
                            next = ModelMessage.tool(Contents.of(found.map { Content.ToolResponse(it.name, "已完成，结果已经显示给用户") }))
                        }
                        Result.success(Reply(calls, text.toString()))
                    }
                } catch (e: CancellationException) {
                    null
                } catch (e: Throwable) {
                    Log.e(TAG, "Could not choose tools", e)
                    Result.failure(e)
                } finally {
                    running = null
                    conversation = null
                }
                onEnd(result.takeUnless { request.cancelled })
            }
        }
        return request
    }

    private fun close(chatId: String) {
        runCatching { open.remove(chatId)?.close() }
        openChats = open.keys.toSet()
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
        open.keys.toList().forEach(::close)
        runCatching { toolBase?.second?.close() }
        toolBase = null
        runCatching { engine?.close() }
        engine = null
        loaded = null
    }

    private fun elapsedMs(start: Long) = (System.nanoTime() - start) / 1_000_000

    companion object {
        private const val TAG = "NpuChat"
        /** 不能太长：应用退到后台约 10 秒后会被系统冻结，那时定时器不再运行，内存就一直占着。 */
        private const val KEEP_LOADED_MS = 5_000L
        private const val KEEP_CHATS = 3

        /** 助手一句话最多分几步。 */
        private const val MAX_STEPS = 4

        /** 天玑 9500 是 1+3+4 个核心。实测 6 个线程比默认的 4 个快 16% 到 18%，再多提升很小，还会挤占界面。 */
        private val CPU_THREADS = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(4, 6)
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

        /** 重读时的提问。图片和语音重新编码很慢，所以不再加载，只做个标记，靠当时的文字回答接着聊。 */
        fun retold(question: Question): String =
            (if (question.image != null) "[图片] " else "") + (if (question.audio != null) "[语音] " else "") + question.text

        /**
         * 有标记时放在最前面的说明。实测过几种写法：不说明时，Gemma 3n 会编造没见过的图片内容；
         * 说明以后它会承认不记得，Gemma 4 则会请用户重新发图。
         */
        const val OMITTED = "接下来是我们之前的聊天记录，[图片] 和 [语音] 表示我当时发过图片或语音，你都看过、听过并回答了。" +
            "之后我再问到它们，请根据你说过的内容回答，没说过的就告诉我不记得了。"

        /** 每条消息另加格式标记。 */
        fun estimateTokens(question: Question, audioTokensPerSecond: Double = 25.0) =
            Compaction.estimateTokens(question.text) + 8 +
                (if (question.image != null) IMAGE_TOKENS else 0) +
                (question.audio?.let { ceil(Recorder.durationMs(it) / 1000.0 * audioTokensPerSecond).toInt() + 8 } ?: 0)

        /** 每张图 Gemma 3n 固定 256 个 token，Gemma 4 最多 280 个，另加首尾标记。 */
        const val IMAGE_TOKENS = 288
    }
}
