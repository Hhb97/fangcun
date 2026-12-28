package com.example.npuchat

import android.util.AtomicFile
import android.util.Log
import java.io.File
import org.json.JSONObject

/** 读取 1.2.0 及以前的存储格式：每个对话一个 JSON 文件。只用于导入。 */
object LegacyChats {
    fun load(directory: File): List<Chat> =
        directory.listFiles { file -> file.extension == "json" }.orEmpty().mapNotNull { file ->
            runCatching { parse(JSONObject(AtomicFile(file).readFully().decodeToString())) }
                // 异常信息里会带上一段内容，不写进日志
                .onFailure { Log.w("NpuChat", "Skipped unreadable chat ${file.name}: ${it.javaClass.simpleName}") }
                .getOrNull()
        }

    fun delete(directory: File, id: String) = AtomicFile(File(directory, "$id.json")).delete()

    /** 读不出来的也删。 */
    fun deleteAll(directory: File) = directory.listFiles().orEmpty().forEach { it.delete() }

    private fun parse(json: JSONObject): Chat {
        val messages = json.getJSONArray("messages")
        return Chat(
            id = json.getString("id"),
            messages = MutableList(messages.length()) { index ->
                val message = messages.getJSONObject(index)
                Message(
                    fromUser = message.getBoolean("fromUser"),
                    text = message.getString("text"),
                    note = if (message.getBoolean("done")) message.getString("note") else ChatStore.INTERRUPTED,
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
        message.optString(key).takeIf { it.isNotEmpty() }?.let(::File)
}
