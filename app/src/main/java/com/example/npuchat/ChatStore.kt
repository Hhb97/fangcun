package com.example.npuchat

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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

/** 从数据库读出来的对话先只有标题等信息，第一次用到 [messages] 时才读内容。 */
class Chat private constructor(
    val id: String,
    private val content: Lazy<MutableList<Message>>,
    private val heading: String,
    var updatedAt: Long,
    var customTitle: String,
    /** 前 [summarized] 条消息已经压缩成 [summary]，不再发给模型。 */
    var summary: String,
    var summarized: Int,
    /** 上下文已用的长度，还没有回复过时为 0。 */
    var usedTokens: Int,
    /** 离开时预先写好的摘要，概括了到那时为止的全部内容。隔很久再打开时用它代替全文，接着聊就作废。 */
    var digest: String,
) {
    constructor(
        id: String = UUID.randomUUID().toString(),
        messages: MutableList<Message> = mutableListOf(),
        updatedAt: Long = System.currentTimeMillis(),
        customTitle: String = "",
        summary: String = "",
        summarized: Int = 0,
        usedTokens: Int = 0,
        digest: String = "",
    ) : this(id, lazyOf(messages), "", updatedAt, customTitle, summary, summarized, usedTokens, digest)

    val messages: MutableList<Message> get() = content.value
    val loaded: Boolean get() = content.isInitialized()

    /** 开头有多少条消息已经写进数据库，而且不会再变。只由 [ChatStore] 和 [truncate] 修改。 */
    @Volatile
    internal var stored = 0

    /** 没有改过名时，用第一句话当标题。 */
    val title: String
        get() {
            if (customTitle.isNotEmpty()) return customTitle
            if (!loaded) return heading
            val first = messages.firstOrNull() ?: return ""
            return first.text.trim().lineSequence().first().take(60).ifEmpty { "语音对话" }
        }

    /** 去掉第 [size] 条以后的消息。 */
    fun truncate(size: Int) {
        messages.subList(size, messages.size).clear()
        stored = minOf(stored, size)
    }

    internal companion object {
        fun stored(
            id: String, heading: String, updatedAt: Long, customTitle: String, summary: String, summarized: Int, usedTokens: Int,
            digest: String, load: (Chat) -> MutableList<Message>,
        ): Chat {
            lateinit var chat: Chat
            chat = Chat(id, lazy { load(chat) }, heading, updatedAt, customTitle, summary, summarized, usedTokens, digest)
            return chat
        }
    }
}

/**
 * 对话存在 SQLite 里，图片和语音仍是文件，数据库只记路径。写入在后台按顺序进行。
 * 1.2.0 及以前每个对话存成一个 JSON 文件，第一次打开时从 [legacy] 目录导入，原文件保留。
 */
class ChatStore(
    context: Context,
    name: String = "chats.db",
    private val legacy: File = File(context.filesDir, "chats"),
) {
    private val writer = Executors.newSingleThreadExecutor()
    private val database = Helper(context, name)

    init {
        runCatching { importLegacy() }.onFailure { Log.e(TAG, "Could not import old chats, will retry next time", it) }
    }

    private class Helper(context: Context, name: String) : SQLiteOpenHelper(context, name, null, 2) {
        init {
            setWriteAheadLoggingEnabled(true)
        }

        override fun onConfigure(db: SQLiteDatabase) {
            db.setForeignKeyConstraintsEnabled(true)
            // 删除时用零覆盖，不在数据库文件里留下残余内容
            db.pragma("secure_delete = ON")
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE chats (
                    id TEXT PRIMARY KEY, heading TEXT NOT NULL, title TEXT NOT NULL, updated_at INTEGER NOT NULL,
                    summary TEXT NOT NULL, summarized INTEGER NOT NULL, used_tokens INTEGER NOT NULL,
                    digest TEXT NOT NULL DEFAULT ''
                )"""
            )
            db.execSQL(
                """CREATE TABLE messages (
                    chat_id TEXT NOT NULL REFERENCES chats(id) ON DELETE CASCADE, position INTEGER NOT NULL,
                    from_user INTEGER NOT NULL, text TEXT NOT NULL, note TEXT NOT NULL, done INTEGER NOT NULL,
                    image TEXT, audio TEXT, PRIMARY KEY (chat_id, position)
                )"""
            )
            db.execSQL("CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) db.execSQL("ALTER TABLE chats ADD COLUMN digest TEXT NOT NULL DEFAULT ''")
        }
    }

    /** 按最近使用排序，只读标题等信息。 */
    fun loadAll(): List<Chat> = database.readableDatabase
        .rawQuery("SELECT id, heading, updated_at, title, summary, summarized, used_tokens, digest FROM chats ORDER BY updated_at DESC", null).use { row ->
            List(row.count) {
                row.moveToNext()
                Chat.stored(
                    row.getString(0), row.getString(1), row.getLong(2), row.getString(3),
                    row.getString(4), row.getInt(5), row.getInt(6), row.getString(7), ::loadMessages,
                )
            }
        }

    private fun loadMessages(chat: Chat): MutableList<Message> {
        val messages = database.readableDatabase.rawQuery(
            "SELECT from_user, text, note, done, image, audio FROM messages WHERE chat_id = ? ORDER BY position", arrayOf(chat.id),
        ).use { row ->
            MutableList(row.count) {
                row.moveToNext()
                Message(
                    fromUser = row.getInt(0) == 1,
                    text = row.getString(1),
                    note = if (row.getInt(3) == 1) row.getString(2) else INTERRUPTED,
                    done = true,
                    image = row.getString(4)?.let(::File)?.takeIf { it.exists() },
                    audio = row.getString(5)?.let(::File)?.takeIf { it.exists() },
                )
            }
        }
        chat.stored = messages.size
        return messages
    }

    /** 标题或内容里包含 [query] 的对话的 id。 */
    fun search(query: String): Set<String> {
        val pattern = "%" + query.replace(Regex("[\\\\%_]")) { "\\" + it.value } + "%"
        return database.readableDatabase.rawQuery(
            """SELECT id FROM chats WHERE CASE title WHEN '' THEN heading ELSE title END LIKE ?1 ESCAPE '\'
                UNION SELECT chat_id FROM messages WHERE text LIKE ?1 ESCAPE '\'""",
            arrayOf(pattern),
        ).use { row -> generateSequence { if (row.moveToNext()) row.getString(0) else null }.toSet() }
    }

    /** 只写标题等信息，以及上次保存之后新增或改动的消息。 */
    fun save(chat: Chat) {
        val info = info(chat)
        // 在调用的线程上复制一份，之后消息可能还会变
        val from = chat.stored
        val changed = if (chat.loaded) chat.messages.drop(from).map(::values) else emptyList()
        val size = if (chat.loaded) chat.messages.size else null
        if (chat.loaded) chat.stored = chat.messages.indexOfFirst { !it.done }.let { if (it < 0) chat.messages.size else it }
        // 没写成功时，下次整个重写
        write("save chat", onFailure = { chat.stored = 0 }) { db ->
            put(db, chat.id, info)
            if (size != null) db.delete("messages", "chat_id = ? AND position >= ?", arrayOf(chat.id, from.toString()))
            changed.forEachIndexed { index, message -> insert(db, chat.id, from + index, message) }
        }
    }

    /** 连同图片和语音一起删除，保留的旧文件里的那份也删。 */
    fun delete(chat: Chat) = write("delete chat") { db ->
        val files = attachments(db, "WHERE chat_id = ?", arrayOf(chat.id))
        db.delete("chats", "id = ?", arrayOf(chat.id))
        files.forEach { it.delete() }
        LegacyChats.delete(legacy, chat.id)
    }.also { clearLog() }

    /** 删除全部对话、图片、语音和保留的旧文件。 */
    fun deleteAll() = write("delete all chats") { db ->
        val files = attachments(db, "", emptyArray())
        db.delete("chats", null, null)
        files.forEach { it.delete() }
        LegacyChats.deleteAll(legacy)
    }.also { clearLog() }

    /** 日志文件里还有删除之前的内容，合并后清空。 */
    private fun clearLog() = writer.execute {
        runCatching { database.writableDatabase.pragma("wal_checkpoint(TRUNCATE)") }.onFailure { Log.w(TAG, "Could not clear the log", it) }
    }

    private fun attachments(db: SQLiteDatabase, where: String, arguments: Array<String>): List<File> =
        db.rawQuery("SELECT image, audio FROM messages $where", arguments).use { row ->
            generateSequence { if (row.moveToNext()) listOfNotNull(row.getString(0), row.getString(1)) else null }.flatten().map(::File).toList()
        }

    /** 等写完再关闭，供测试使用。 */
    fun close() {
        writer.execute { database.close() }
        writer.shutdown()
    }

    /** 等前面的写入都完成，供测试使用。 */
    fun flush() {
        writer.submit {}.get(10, TimeUnit.SECONDS)
    }

    private fun write(what: String, onFailure: () -> Unit = {}, block: (SQLiteDatabase) -> Unit) = writer.execute {
        try {
            transaction(block)
        } catch (e: Exception) {
            Log.e(TAG, "Could not $what", e)
            onFailure()
        }
    }

    private fun <T> transaction(block: (SQLiteDatabase) -> T): T {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            return block(db).also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    /** 全部成功才算数，数量对不上就撤销，下次再试。 */
    private fun importLegacy() {
        if (setting(database.readableDatabase, IMPORTED) != null) return
        val chats = LegacyChats.load(legacy)
        transaction { db ->
            for (chat in chats) {
                put(db, chat.id, info(chat))
                db.delete("messages", "chat_id = ?", arrayOf(chat.id))
                chat.messages.forEachIndexed { index, message -> insert(db, chat.id, index, values(message)) }
                val count = db.rawQuery("SELECT COUNT(*) FROM messages WHERE chat_id = ?", arrayOf(chat.id)).use { it.moveToFirst(); it.getInt(0) }
                check(count == chat.messages.size) { "Expected ${chat.messages.size} messages, found $count" }
            }
            db.insertOrThrow("settings", null, ContentValues().apply {
                put("key", IMPORTED)
                put("value", "${chats.size}")
            })
        }
        if (chats.isNotEmpty()) Log.i(TAG, "Imported ${chats.size} chats, ${chats.sumOf { it.messages.size }} messages")
    }

    private fun setting(db: SQLiteDatabase, key: String): String? =
        db.rawQuery("SELECT value FROM settings WHERE key = ?", arrayOf(key)).use { if (it.moveToFirst()) it.getString(0) else null }

    /** 用更新而不是替换，否则外键会把消息一起删掉。 */
    private fun put(db: SQLiteDatabase, id: String, info: ContentValues) {
        if (db.update("chats", info, "id = ?", arrayOf(id)) == 0) {
            db.insertOrThrow("chats", null, ContentValues(info).apply { put("id", id) })
        }
    }

    private fun insert(db: SQLiteDatabase, chatId: String, position: Int, message: ContentValues) {
        db.insertOrThrow("messages", null, ContentValues(message).apply {
            put("chat_id", chatId)
            put("position", position)
        })
    }

    private fun info(chat: Chat) = ContentValues().apply {
        // 改过名的对话，恢复原名时还要用到第一句话，所以没读内容时不动它
        if (chat.loaded) put("heading", Chat(messages = chat.messages).title)
        put("title", chat.customTitle)
        put("updated_at", chat.updatedAt)
        put("summary", chat.summary)
        put("summarized", chat.summarized)
        put("used_tokens", chat.usedTokens)
        put("digest", chat.digest)
    }

    private fun values(message: Message) = ContentValues().apply {
        put("from_user", message.fromUser)
        put("text", message.text)
        put("note", message.note)
        put("done", message.done)
        put("image", message.image?.path)
        put("audio", message.audio?.path)
    }

    companion object {
        private const val TAG = "NpuChat"
        private const val IMPORTED = "imported_json"
        const val INTERRUPTED = "应用关闭，回复中断"

        /** 这些语句会返回结果，不能用 execSQL。 */
        private fun SQLiteDatabase.pragma(statement: String) = rawQuery("PRAGMA $statement", null).use { it.moveToFirst() }
        private var instance: ChatStore? = null

        /** 整个应用共用一个，不关闭：界面退出后可能还有回复要保存。在主线程调用。 */
        fun shared(context: Context) = instance ?: ChatStore(context.applicationContext).also { instance = it }
    }
}
