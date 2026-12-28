package com.example.npuchat

import com.example.npuchat.ChatEngine.End
import com.example.npuchat.ChatEngine.Question
import com.example.npuchat.ChatEngine.Turn
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.util.Base64
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** [message] 直接给用户看。 */
class CloudException(message: String) : IOException(message)

/** 百炼的 OpenAI 兼容接口，流式输出。不依赖 Android，可以在电脑上测试。 */
class CloudClient(private val address: String, private val key: String) {
    /** 一次请求。[cancel] 后立刻按停止结束，不等网络。 */
    class Call(private val onText: (String) -> Unit, private val onEnd: (End) -> Unit) : Generation {
        private val lock = Any()
        private var ended = false

        @Volatile
        var connection: HttpURLConnection? = null

        val isEnded get() = synchronized(lock) { ended }

        fun text(piece: String) = synchronized(lock) { if (!ended) onText(piece) }

        private fun end(end: End) {
            synchronized(lock) {
                if (ended) return
                ended = true
            }
            onEnd(end)
        }

        override fun cancel() {
            end(End.Stopped)
            // 断开连接也算网络操作，不能在主线程
            thread { connection?.disconnect() }
        }

        fun run(block: () -> End) = end(
            try {
                block()
            } catch (e: Throwable) {
                End.Failed(readable(e))
            }
        )

        private fun readable(e: Throwable): Throwable = when (e) {
            is CloudException -> e
            is UnknownHostException -> CloudException("连不上网络，请检查手机网络")
            is SocketTimeoutException -> CloudException("等太久没有回应，请重试")
            is IOException -> CloudException("网络中断，请重试")
            else -> e
        }
    }

    /** [onUsed] 得到这次用掉的 token。 */
    fun chat(model: String, messages: JSONArray, call: Call, onUsed: (Int) -> Unit): End {
        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("stream", true)
            .put("stream_options", JSONObject().put("include_usage", true))
            .put("max_tokens", MAX_TOKENS)
            // 默认会先想很久，想的内容也算进额度
            .put("enable_thinking", false)
        return try {
            post(body, call, onUsed)
        } catch (e: ThinkingRequired) {
            body.remove("enable_thinking")
            post(body, call, onUsed)
        }
    }

    /** 这个模型不接受关闭思考。 */
    private class ThinkingRequired : IOException()

    private fun post(body: JSONObject, call: Call, onUsed: (Int) -> Unit): End {
        val start = System.nanoTime()
        val connection = URL("$address/chat/completions").openConnection() as HttpURLConnection
        call.connection = connection
        try {
            if (call.isEnded) return End.Stopped
            connection.requestMethod = "POST"
            connection.connectTimeout = 15_000
            connection.readTimeout = 90_000
            // 不跟随跳转，API Key 只发给填写的地址
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $key")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "text/event-stream")
            connection.outputStream.use { it.write(body.toString().toByteArray()) }

            val status = connection.responseCode
            if (status != 200) {
                val text = connection.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                if (status == 400 && body.has("enable_thinking") && "enable_thinking" in text) throw ThinkingRequired()
                throw failure(status, text)
            }
            return read(connection, start, call, onUsed)
        } finally {
            connection.disconnect()
        }
    }

    private fun read(connection: HttpURLConnection, start: Long, call: Call, onUsed: (Int) -> Unit): End {
        var firstAt = 0L
        var lastAt = 0L
        var reason = ""
        var used = 0
        var answerTokens = 0
        var context = 0
        var done = false
        val lines = connection.inputStream.bufferedReader()
        while (!call.isEnded) {
            val line = lines.readLine() ?: break
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]") {
                done = true
                break
            }
            val chunk = try {
                JSONObject(data)
            } catch (e: JSONException) {
                throw CloudException("云端返回了看不懂的内容，请重试")
            }
            if (chunk.optJSONObject("error") != null) throw failure(200, data)
            chunk.optJSONObject("usage")?.let { usage ->
                val thinking = usage.optJSONObject("completion_tokens_details")?.optInt("reasoning_tokens") ?: 0
                answerTokens = usage.optInt("completion_tokens")
                used = usage.optInt("prompt_tokens") + answerTokens
                // 想的内容不会留在对话里
                context = used - thinking
            }
            // 最后一块只有用量，choices 是空的
            val choice = chunk.optJSONArray("choices")?.optJSONObject(0) ?: continue
            if (!choice.isNull("finish_reason")) reason = choice.optString("finish_reason")
            val delta = choice.optJSONObject("delta") ?: continue
            val piece = if (delta.isNull("content")) "" else delta.optString("content")
            if (piece.isEmpty()) continue
            lastAt = System.nanoTime()
            if (firstAt == 0L) firstAt = lastAt
            call.text(piece)
        }
        if (used > 0) onUsed(used)
        if (call.isEnded) return End.Stopped
        if (!done && reason.isEmpty()) throw IOException("stream ended early")
        if (reason == "length") return End.Truncated(context)
        val seconds = (lastAt - firstAt) / 1e9
        val stats = if (answerTokens > 1 && seconds > 0) ChatEngine.Stats((firstAt - start) / 1_000_000, answerTokens / seconds) else null
        return End.Done(stats, context)
    }

    companion object {
        const val DEFAULT_ADDRESS = "https://dashscope.aliyuncs.com/compatible-mode/v1"

        /** 一次回复最多这么长，免得一次用掉太多额度。 */
        private const val MAX_TOKENS = 8192

        private val hosts = Regex("dashscope(-[a-z]+)?\\.aliyuncs\\.com|([a-z0-9-]+\\.)+maas\\.aliyuncs\\.com")

        /** 补全并检查接口地址，不是百炼的地址时为空。[allowLocal] 只在测试时用。 */
        fun normalizeAddress(text: String, allowLocal: Boolean = false): String? {
            val typed = text.trim().removeSuffix("/").removeSuffix("/chat/completions").removeSuffix("/")
            if (typed.isEmpty()) return DEFAULT_ADDRESS
            val uri = runCatching { URI(if ("://" in typed) typed else "https://$typed") }.getOrNull() ?: return null
            val host = uri.host?.lowercase() ?: return null
            if (uri.userInfo != null || uri.query != null || uri.fragment != null) return null
            val local = allowLocal && uri.scheme == "http" && host == "127.0.0.1"
            if (!local && (uri.scheme != "https" || uri.port != -1 || !hosts.matches(host))) return null
            val port = if (uri.port == -1) "" else ":${uri.port}"
            return "${uri.scheme}://$host$port${uri.path.orEmpty().ifEmpty { "/compatible-mode/v1" }}"
        }

        /** 以前的图片和语音不重发，与本地模型重读时一样。太长时只留最近的内容。 */
        fun messages(summary: String, history: List<Turn>, question: Question, contextTokens: Int): JSONArray {
            val messages = JSONArray()
            fun add(role: String, content: Any) = messages.put(JSONObject().put("role", role).put("content", content))
            fun addTurn(user: String, assistant: String) {
                add("user", user)
                add("assistant", assistant)
            }

            val hasMedia = history.any { it.question.image != null || it.question.audio != null }
            var budget = contextTokens - Compaction.replyRoom(contextTokens) - Compaction.estimateTokens(summary) -
                Compaction.estimateTokens(question.text) - ChatEngine.IMAGE_TOKENS
            val recent = history.takeLastWhile { turn ->
                budget -= Compaction.estimateTokens(ChatEngine.retold(turn.question) + turn.answer) + 16
                budget >= 0
            }
            if (summary.isNotEmpty()) Compaction.opening(summary).let { (user, assistant) -> addTurn(user, assistant) }
            if (hasMedia) addTurn(ChatEngine.OMITTED, "好的。")
            recent.forEach { addTurn(ChatEngine.retold(it.question), it.answer) }

            val text = (if (question.audio != null) "（我发了一段语音，但你听不到）" else "") + question.text
            val image = question.image
            if (image == null) add("user", text)
            else add(
                "user",
                JSONArray()
                    .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", dataUrl(image))))
                    .put(JSONObject().put("type", "text").put("text", text)),
            )
            return messages
        }

        /** 应用保存的图片都是 JPEG。 */
        private fun dataUrl(image: File) = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(image.readBytes())

        /** 把常见的错误说清楚。不认识的带上原来的错误码，方便去查。 */
        fun failure(status: Int, body: String): CloudException {
            val root = runCatching { JSONObject(body) }.getOrNull()
            val error = root?.optJSONObject("error") ?: root
            val code = error?.optString("code").orEmpty()
            val detail = error?.optString("message").orEmpty()
            return CloudException(
                when {
                    "FreeTierOnly" in code || "free tier" in detail.lowercase() -> "这个模型的免费额度用完了，请换一个模型。没有产生费用"
                    status == 401 || code.equals("InvalidApiKey", true) || code == "invalid_api_key" -> "API Key 不对，请在云端设置里重新填写"
                    "Arrearage" in code -> "阿里云账号欠费，请到控制台查看"
                    "AllocationQuota" in code || "insufficient_quota" in code -> "额度用完了，请换一个模型，或到百炼控制台查看"
                    status == 429 -> "提问太频繁，请过一会儿再试"
                    status == 404 || "model_not_found" in code || "ModelNotFound" in code -> "找不到这个模型，可能已经下线，或者接口地址不对"
                    status == 403 -> "这个 API Key 不能使用这个模型，请到百炼控制台检查权限（$code）"
                    "inspection" in code.lowercase() -> "内容没有通过阿里云的安全检查"
                    "context_length" in code || "input length" in detail -> "内容太长，请压缩对话或缩短问题"
                    status >= 500 -> "阿里云服务出错，请稍后再试（$status）"
                    else -> "云端返回错误：${code.ifEmpty { status.toString() }}" + if (detail.isEmpty()) "" else "，${detail.take(120)}"
                }
            )
        }
    }
}
