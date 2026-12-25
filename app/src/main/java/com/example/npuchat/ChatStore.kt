package com.example.npuchat

import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

class Message(
    val fromUser: Boolean,
    var text: String = "",
    var note: String = "",
    var done: Boolean = fromUser,
    val image: File? = null,
    val audio: File? = null,
) {
    /** 没有正常说完：被停止、出错或达到上限。正常说完时 [note] 里是速度数据。 */
    val interrupted get() = done && !fromUser && (text.isBlank() || (note.isNotEmpty() && !note.startsWith(STATS_PREFIX)))

    companion object {
        const val STATS_PREFIX = "首字"
    }
}

class Chat(
    val id: String = UUID.randomUUID().toString(),
    val messages: MutableList<Message> = mutableListOf(),
    var updatedAt: Long = System.currentTimeMillis(),
    var customTitle: String = "",
    /** 前 [summarized] 条消息已经压缩成 [summary]，不再发给模型。 */
    var summary: String = "",
    var summarized: Int = 0,
    /** 上下文已用的长度，还没有回复过时为 0。 */
    var usedTokens: Int = 0,
) {
    /** 没有改过名时，用第一句话当标题。 */
    val title: String
        get() {
            if (customTitle.isNotEmpty()) return customTitle
            val first = messages.firstOrNull() ?: return ""
            return first.text.trim().lineSequence().first().take(60).ifEmpty { "语音对话" }
        }

    fun matches(query: String) = title.contains(query, ignoreCase = true) ||
        messages.any { it.text.contains(query, ignoreCase = true) }
}

/** 每个对话存成一个 JSON 文件。写入在后台按顺序进行，不会留下写了一半的文件。 */
class ChatStore(private val directory: File) {
    private val writer = Executors.newSingleThreadExecutor()

    /** 按最近使用排序。 */
    fun loadAll(): List<Chat> {
        directory.mkdirs()
        return directory.listFiles { file -> file.extension == "json" }.orEmpty().mapNotNull { file ->
            runCatching { parse(JSONObject(AtomicFile(file).readFully().decodeToString())) }
                .onFailure { Log.w(TAG, "Skipped unreadable chat ${file.name}", it) }
                .getOrNull()
        }.sortedByDescending { it.updatedAt }
    }

    fun save(chat: Chat) {
        val json = toJson(chat).toString().encodeToByteArray()
        writer.execute {
            val file = AtomicFile(file(chat))
            val stream = file.startWrite()
            try {
                stream.write(json)
                file.finishWrite(stream)
            } catch (e: Exception) {
                file.failWrite(stream)
                Log.e(TAG, "Could not save chat", e)
            }
        }
    }

    fun delete(chat: Chat) {
        val attachments = chat.messages.flatMap { listOfNotNull(it.image, it.audio) }
        writer.execute {
            AtomicFile(file(chat)).delete()
            attachments.forEach { it.delete() }
        }
    }

    private fun file(chat: Chat) = File(directory, "${chat.id}.json")

    private fun toJson(chat: Chat) = JSONObject()
        .put("id", chat.id)
        .put("updatedAt", chat.updatedAt)
        .put("title", chat.customTitle)
        .put("summary", chat.summary)
        .put("summarized", chat.summarized)
        .put("usedTokens", chat.usedTokens)
        .put("messages", JSONArray(chat.messages.map {
            JSONObject().put("fromUser", it.fromUser).put("text", it.text).put("note", it.note).put("done", it.done)
                .putOpt("image", it.image?.path)
                .putOpt("audio", it.audio?.path)
        }))

    private fun parse(json: JSONObject): Chat {
        val messages = json.getJSONArray("messages")
        return Chat(
            id = json.getString("id"),
            messages = MutableList(messages.length()) { index ->
                val message = messages.getJSONObject(index)
                val interrupted = !message.getBoolean("done")
                Message(
                    fromUser = message.getBoolean("fromUser"),
                    text = message.getString("text"),
                    note = if (interrupted) "应用关闭，回复中断" else message.getString("note"),
                    done = true,
                    image = attachment(message, "image"),
                    audio = attachment(message, "audio"),
                )
            },
            updatedAt = json.getLong("updatedAt"),
            customTitle = json.optString("title"),
            summary = json.optString("summary"),
            summarized = json.optInt("summarized").coerceIn(0, messages.length()),
            usedTokens = json.optInt("usedTokens"),
        )
    }

    private fun attachment(message: JSONObject, key: String): File? =
        message.optString(key).takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.exists() }

    private companion object {
        const val TAG = "NpuChat"
    }
}
