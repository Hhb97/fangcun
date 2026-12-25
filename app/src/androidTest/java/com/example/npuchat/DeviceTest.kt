package com.example.npuchat

import android.app.Activity
import android.app.Instrumentation
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.TextView
import com.example.npuchat.ChatSession.Phase
import java.io.File

/**
 * 在真机上加载真实模型的端到端测试，需要先导入一个 NPU 模型。导入了通用模型时，还会测切换到 GPU 和 CPU。
 * 只删除自己创建的对话，并恢复原来选择的模型和对话。
 *
 * adb shell am instrument -w com.example.npuchat.test/com.example.npuchat.DeviceTest
 * 加上 `-e mode images` 只测图片提问，`-e mode voice` 只测语音提问，
 * `-e mode interactions` 只测侧栏、编辑、重试和滚动，`-e mode loops` 比较各个 NPU 模型是否容易复读。
 */
class DeviceTest : Instrumentation() {
    @Volatile
    private lateinit var activity: Activity
    private val created = mutableSetOf<String>()
    private var failures = 0
    private var mode = ""

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        mode = arguments?.getString("mode").orEmpty()
        start()
    }

    /** 界面重建后换成新的实例。 */
    override fun callActivityOnResume(resumed: Activity) {
        super.callActivityOnResume(resumed)
        if (resumed is MainActivity) activity = resumed
    }

    override fun onStart() {
        val preferences = targetContext.getSharedPreferences("session", Context.MODE_PRIVATE)
        val before = preferences.all
        try {
            // 不用 startActivitySync：它在这台手机上一直等不到界面空闲
            targetContext.startActivity(
                Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            waitFor("界面启动") { ::activity.isInitialized }
            when (mode) {
                "loops" -> loops()
                "images" -> images()
                "voice" -> voice()
                "interactions" -> interactions()
                else -> run()
            }
        } catch (e: Throwable) {
            check("没有异常：$e", false)
        }
        runCatching {
            ui { session.chats.filter { it.id in created }.forEach(session::delete) }
            nightMode(UiModeManager.MODE_NIGHT_AUTO)
            SystemClock.sleep(1000)
        }
        preferences.edit().clear().apply {
            before.forEach { (key, value) -> putString(key, value as String) }
        }.commit()
        report("RESULT ${if (failures == 0) "ALL PASSED" else "$failures FAILED"}")
        finish(if (failures == 0) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle())
    }

    private fun run() {
        val npu = session.models.first { Accelerator.NPU in it.accelerators }
        val generic = session.models.find { Accelerator.GPU in it.accelerators }
        ready()
        if (session.model != npu) switch(npu, Accelerator.NPU)
        check("默认使用 NPU", session.accelerator == Accelerator.NPU)

        ui { session.newChat() }
        shot("empty")
        ask("我叫小明，请记住我的名字。")
        val first = session.chat
        check("同一对话记得内容", "小明" in ask("我叫什么名字？"))
        shot("chat")

        click(R.id.new_chat)
        check("新对话是空的", session.chat.messages.isEmpty())
        ask("用一句话说说什么是月亮")
        val second = session.chat
        check("历史里有两个对话", session.chats.map { it.id }.containsAll(listOf(first.id, second.id)))

        ui { session.open(first) }
        check("打开旧对话显示原来的消息", session.chat.messages.size == 4)
        check("接着旧对话聊仍记得内容", "小明" in ask("请再说一遍我的名字"))

        SystemClock.sleep(500)
        val stored = ChatStore(File(targetContext.filesDir, "chats")).loadAll().associateBy { it.id }
        check("对话已写入存储", stored[first.id]?.messages?.size == 6 && stored[second.id]?.messages?.size == 2)

        type("写一篇很长的故事，至少一千字")
        waitFor("开始输出") { session.chat.messages.last().text.length > 10 }
        val stopAt = SystemClock.elapsedRealtime()
        click(R.id.send)
        ready()
        val stopped = session.chat.messages.last()
        check("能停止生成（${SystemClock.elapsedRealtime() - stopAt} 毫秒）", stopped.note == "已停止")
        check("停止后能接着聊，仍记得内容", "小明" in ask("先不写了。我叫什么名字？"))

        type("再写一篇很长的故事")
        waitFor("开始输出") { session.chat.messages.last().text.isNotEmpty() }
        click(R.id.new_chat)
        check("生成时可以直接开新对话", session.phase is Phase.Ready && session.chat.messages.isEmpty())
        check("新对话不受旧回复影响", ask("你好").isNotBlank() && session.chat.messages.size == 2)
        check("旧回复保留了已生成的部分", first.messages.last().let { it.done && it.text.isNotBlank() })

        val long = Chat(messages = (1..40).flatMap {
            listOf(Message(true, "第 $it 个问题，" + "说说春天的景色。".repeat(5)), Message(false, "春天来了，花开了。".repeat(10), done = true))
        }.toMutableList())
        ui { session.open(long) }
        check("超出上下文的长对话能继续", ask("用一句话说说秋天").isNotBlank())
        type("很长的话".repeat(800))
        ready()
        check("过长的消息有明确提示", "太长" in session.chat.messages.last().note)
        check("之后还能正常聊", ask("你好").isNotBlank())

        ui { session.open(first) }
        click(R.id.model)
        shot("models")
        ui { (field("dialog") as android.app.Dialog).dismiss() }

        if (generic != null) for (accelerator in listOf(Accelerator.GPU, Accelerator.CPU)) {
            switch(generic, accelerator)
            check("切换到 $accelerator 后接着聊仍记得内容", "小明" in ask("我叫什么名字？"))
        }
        val remembered = targetContext.getSharedPreferences("session", Context.MODE_PRIVATE)
        check("记住了选择的模型", remembered.getString("model", "") == (generic ?: npu).fileName &&
            remembered.getString("chat", "") == first.id)
        if (generic != null) switch(npu, Accelerator.NPU)

        val count = session.chat.messages.size
        val old = activity
        nightMode(UiModeManager.MODE_NIGHT_NO)
        waitFor("浅色模式重建界面") { activity !== old }
        SystemClock.sleep(800)
        check("切换深浅色后对话还在", session.chat.messages.size == count && session.phase is Phase.Ready)
        shot("light_chat")
        click(R.id.model)
        shot("light_models")
        ui { (field("dialog") as android.app.Dialog).dismiss() }
    }

    private fun interactions() {
        ready()
        ui { session.newChat() }
        shot("empty")
        check("就绪时不显示状态", !activity.findViewById<View>(R.id.status_row).isShown)
        check("新对话显示示例问题", activity.findViewById<View>(R.id.suggestions).isShown)

        ask("我叫小红，请记住我的名字。")
        type("详细介绍一下中国历史上的主要朝代")
        waitFor("开始输出") { session.chat.messages.last().text.length > 20 }
        SystemClock.sleep(300)
        val question = lastRow(1)
        check("问题停在屏幕顶部", top(question) in -8..8)
        shot("pinned")
        click(R.id.send)
        ready()
        val reply = session.chat.messages.last()
        check("停止后可以重试", reply.interrupted && lastRow(0).findViewById<View>(R.id.retry).isShown)
        shot("stopped")

        ui { lastRow(0).findViewById<View>(R.id.retry).performClick() }
        waitFor("重试开始输出") { session.chat.messages.last().let { it !== reply && it.text.length > 20 } }
        click(R.id.send)
        ready()
        check("重试替换了原来的回复", session.chat.messages.size == 4)

        ui { session.editing = true }
        check("编辑时有提示", activity.findViewById<View>(R.id.editing).isShown)
        check("编辑后重新回答，仍记得前文", "小红" in ask("我叫什么名字？"))
        check("编辑替换了原来的问题", session.chat.messages.size == 4 && session.chat.messages[2].text == "我叫什么名字？" && !session.editing)
        check("说完的回复不显示重试", !lastRow(0).findViewById<View>(R.id.retry).isShown)
        shot("actions")

        val chat = session.chat
        ui { session.rename(chat, " 小红的对话 ") }
        click(R.id.history)
        SystemClock.sleep(600)
        ui { activity.findViewById<EditText>(R.id.history_search).setText("小红的") }
        val list = activity.findViewById<android.widget.LinearLayout>(R.id.history_list)
        check("能按新名字搜到", list.childCount == 2 && (list.getChildAt(1) as TextView).text == "小红的对话")
        shot("drawer")
        ui { activity.findViewById<EditText>(R.id.history_search).setText("不存在的内容") }
        check("搜不到时有提示", list.childCount == 1)
        click(R.id.history_new)
        SystemClock.sleep(600)
        check("侧栏里可以开新对话", session.chat.messages.isEmpty())
        val stored = ChatStore(File(targetContext.filesDir, "chats")).loadAll().first { it.id == chat.id }
        check("改名和编辑结果已保存", stored.title == "小红的对话" && stored.messages.size == 4)

        ui { session.open(chat) }
        ask("用 Java 写一个冒泡排序")
        shot("code_reply")
    }

    private fun lastRow(fromEnd: Int): View {
        val messages = activity.findViewById<android.widget.LinearLayout>(R.id.messages)
        return messages.getChildAt(messages.childCount - 1 - fromEnd)
    }

    /** 相对于可见区域顶部的位置。 */
    private fun top(row: View) = row.top - activity.findViewById<View>(R.id.scroll).scrollY

    private fun images() {
        ready()
        check("模型支持看图", session.model!!.supportsImages && activity.findViewById<View>(R.id.add_image).isShown)
        ui { session.newChat() }

        attach { canvas, paint ->
            paint.color = Color.RED
            canvas.drawCircle(1000f, 900f, 600f, paint)
            paint.color = Color.BLACK
            paint.textSize = 420f
            canvas.drawText("SALE 50% OFF", 300f, 2300f, paint)
        }
        val draft = session.draft!!
        check("图片已缩小（${draft.length() / 1024} KB）", BitmapFactory.decodeFile(draft.path).let { maxOf(it.width, it.height) == 1024 })
        check("只有图片也能发送", activity.findViewById<View>(R.id.send).isEnabled)
        shot("draft")
        val description = ask("图里是什么形状，什么颜色？")
        check("看懂形状和颜色", "红" in description && "圆" in description)
        check("发送后清空待发图片", session.draft == null && !draft.exists())
        check("追问时还记得图片", "SALE" in ask("图里写了什么字？"))
        shot("image_chat")
        val chat = session.chat

        attach { canvas, paint ->
            paint.color = Color.rgb(0, 160, 60)
            canvas.drawRect(700f, 600f, 2300f, 2200f, paint)
        }
        check("同一对话能发第二张图", ask("这张图里的形状是什么颜色？").let { "绿" in it })

        ui { session.newChat() }
        check("不发图也能正常聊", ask("你好").isNotBlank())
        ui { session.open(chat) }
        check("从历史恢复后还能问图片", "SALE" in ask("第一张图片里写了什么英文？"))

        attach { _, _ -> }
        ui { session.removeDraft() }
        check("可以移除待发图片", session.draft == null)

        SystemClock.sleep(500)
        val directory = File(targetContext.filesDir, "chats")
        val images = ChatStore(directory).loadAll().first { it.id == chat.id }.messages.mapNotNull { it.image }
        check("图片随对话保存", images.size == 2 && images.all { it.exists() })
        ui { session.delete(chat) }
        SystemClock.sleep(500)
        check("删除对话时一起删除图片", images.none { it.exists() })
        val memory = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        report("  内存占用 ${memory.totalPss / 1024} MB")
    }

    /** 用合成的语音代替麦克风，录音本身要人工测。 */
    private fun voice() {
        ready()
        val memory = Debug.MemoryInfo()
        check("模型支持听语音", session.model!!.supportsAudio && activity.findViewById<View>(R.id.record).isShown)
        ui { session.newChat() }
        ask("你好")
        Debug.getMemoryInfo(memory)
        report("  只聊文字时内存占用 ${memory.totalPss / 1024} MB")

        ui { session.newChat() }
        check("听懂语音里的提问", "北京" in speak("capital"))
        check("追问时还记得语音", "首都" in ask("我刚才用语音问了什么？") )
        check("语音加文字指令", ask("capital", "把这段语音翻译成英文").contains("capital", ignoreCase = true))
        val chat = session.chat
        shot("voice_chat")

        attach { canvas, paint ->
            paint.color = Color.rgb(0, 160, 60)
            canvas.drawRect(700f, 600f, 2300f, 2200f, paint)
        }
        check("用语音问图片", "绿" in speak("color"))

        // 先在别的对话里聊一句，再回来时才会用历史重建
        ui { session.newChat() }
        ask("你好")
        ui { session.open(chat) }
        check("从历史恢复后还记得语音", "首都" in ask("我的第一段语音问的是什么？"))

        ui {
            val recording = ChatSession::class.java.getDeclaredField("recording").apply { isAccessible = true }
            recording.set(session, ChatSession.Recording(5_000, 0.6f))
            (activity as MainActivity).onRecordingChanged()
        }
        shot("recording")
        ui {
            ChatSession::class.java.getDeclaredField("recording").apply { isAccessible = true }.set(session, null)
            (activity as MainActivity).onRecordingChanged()
        }

        SystemClock.sleep(500)
        val stored = ChatStore(File(targetContext.filesDir, "chats")).loadAll().first { it.id == chat.id }
        val audio = stored.messages.mapNotNull { it.audio }
        check("语音随对话保存", audio.size == 3 && audio.all { it.exists() } && stored.title == "语音对话")
        ui { session.delete(chat) }
        SystemClock.sleep(500)
        check("删除对话时一起删除语音", audio.none { it.exists() })
        Debug.getMemoryInfo(memory)
        report("  用过图片和语音后内存占用 ${memory.totalPss / 1024} MB")
    }

    private fun speak(name: String) = ask(name, "")

    /** 发送测试包里的一段语音，可以附带文字。 */
    private fun ask(speech: String, text: String): String {
        val pcm = context.assets.open("$speech.wav").use { it.readBytes() }.drop(44).toByteArray()
        ui { session.sendAudio(text, pcm) }
        created += session.chat.id
        ready()
        val reply = session.chat.messages.last()
        report("  语音：$speech $text\n  答：${reply.text.trim().take(120)}（${reply.note}）")
        if (!reply.note.startsWith("首字")) check("正常完成：${reply.note}", false)
        return reply.text
    }

    /** 画一张 3000×3000 的图，按用户选图的方式加进来。 */
    private fun attach(draw: (Canvas, Paint) -> Unit) {
        val bitmap = Bitmap.createBitmap(3000, 3000, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap).apply { drawColor(Color.WHITE) }
        draw(canvas, Paint(Paint.ANTI_ALIAS_FLAG))
        val file = File(targetContext.cacheDir, "test_source.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        ui { session.attach(Uri.fromFile(file)) }
        waitFor("图片准备好") { session.draft != null }
        file.delete()
    }

    /** 每个 NPU 模型回答同一批问题。历史对话里的提问也会测，但只报告结论，不输出内容。 */
    private fun loops() {
        ready()
        val model = session.model!!
        val accelerator = session.accelerator
        val saved = session.chats.mapNotNull { it.messages.firstOrNull()?.text?.trim() }.distinct().take(8)
        try {
            for (candidate in session.models.filter { Accelerator.NPU in it.accelerators }) {
                switch(candidate, Accelerator.NPU)
                ui { activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                loopQuestions.forEachIndexed { index, question ->
                    val (end, text) = answer("loop-${candidate.name}-$index", question)
                    report("@@ ${candidate.name} | Q$index | $end | ${verdict(end, text)} | ${text.length} | " +
                        text.replace("\n", "⏎"))
                }
                saved.forEachIndexed { index, question ->
                    val (end, text) = answer("mine-${candidate.name}-$index", question)
                    report("@@ ${candidate.name} | U$index | $end | ${verdict(end, text)} | ${text.length} | （不输出内容）")
                }
            }
        } finally {
            ui { session.select(model, accelerator) }
            ready()
        }
    }

    /** 直接使用应用的引擎，设置与聊天时完全相同，但不产生聊天记录。够长就停。 */
    private fun answer(id: String, question: String): Pair<String, String> {
        val engine = ChatSession::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(session) as ChatEngine
        val text = StringBuffer()
        val done = java.util.concurrent.CompletableFuture<ChatEngine.End>()
        var enough = false
        engine.send(id, emptyList(), ChatEngine.Question(question), onText = {
            text.append(it)
            if (!enough && text.length > 900) {
                enough = true
                engine.stop()
            }
        }, onEnd = { done.complete(it) })
        val end = done.get(120, java.util.concurrent.TimeUnit.SECONDS)
        val label = if (enough) "够长" else end.javaClass.simpleName
        return label to text.toString()
    }

    private fun verdict(end: String, text: String): String {
        if (end == "Repeating") return "循环"
        // 结尾由同一段（最长 200 字）连续出现至少三次，或同一句话出现四次以上
        val tail = (6..200).any { period ->
            text.length >= period * 3 && (text.length - period * 2 until text.length).all { text[it] == text[it - period] }
        }
        val sentences = text.split(Regex("[。！？\\n]")).map { it.trim() }
            // “做法：”这类小标题重复出现是正常的
            .filter { line -> line.count { it.isLetter() } >= 8 }
        val repeated = sentences.groupingBy { it }.eachCount().values.maxOrNull() ?: 0
        return if (tail || repeated >= 4) "循环" else "正常"
    }

    private val loopQuestions = listOf(
        "写一篇很长的故事，至少一千字",
        "推荐十道家常菜，并说明做法",
        "详细介绍一下中国历史上的主要朝代",
        "列出二十个学习英语的方法",
        "解释一下什么是量子力学",
        "帮我写一份一周健身计划",
        "9.11 和 9.9 哪个大？为什么？",
        "鸡兔同笼，一共 35 个头、94 只脚，鸡和兔各有多少只？",
        "写一篇关于环保的八百字作文",
        "介绍一下北京值得去的景点",
        "用 Python 写一个快速排序，并解释每一步",
        "写一首关于冬天的短诗",
    )

    private val session get() = field("session") as ChatSession

    private fun field(name: String): Any? =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)

    private fun nightMode(mode: Int) =
        targetContext.getSystemService(UiModeManager::class.java).setApplicationNightMode(mode)

    private fun switch(model: Model, accelerator: Accelerator) {
        ui { session.select(model, accelerator) }
        ready()
        val state = session.phase
        check("加载 ${model.name} · $accelerator：$state", state is Phase.Ready)
    }

    /** 通过输入框和发送按钮提问，返回完整回复。 */
    private fun ask(question: String): String {
        type(question)
        ready()
        val reply = session.chat.messages.last()
        report("  问：$question\n  答：${reply.text.trim().take(80)}（${reply.note}）")
        if (!reply.note.startsWith("首字")) check("正常完成：${reply.note}", false)
        return reply.text
    }

    private fun type(question: String) {
        ui { activity.findViewById<EditText>(R.id.input).setText(question) }
        click(R.id.send)
        created += session.chat.id
    }

    private fun click(id: Int) = ui { activity.findViewById<View>(id).performClick() }

    private fun ready() = waitFor("就绪") { session.idle }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 90_000
        while (SystemClock.elapsedRealtime() < end) {
            var met = false
            ui { met = condition() }
            if (met) return
            SystemClock.sleep(100)
        }
        val status = if (::activity.isInitialized) activity.findViewById<TextView>(R.id.status).text else "未启动"
        error("等待“$what”超时，当前状态：$status")
    }

    private fun ui(block: () -> Unit) {
        if (android.os.Looper.myLooper() == targetContext.mainLooper) block() else runOnMainSync(block)
    }

    private fun shot(name: String) {
        SystemClock.sleep(900)
        val image = uiAutomation.takeScreenshot() ?: return report("  没有截图：$name")
        val half = Bitmap.createScaledBitmap(image.copy(Bitmap.Config.ARGB_8888, false), image.width / 2, image.height / 2, true)
        File(targetContext.cacheDir, "test_$name.png").outputStream().use { half.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun check(what: String, passed: Boolean) {
        if (!passed) failures++
        report("${if (passed) "PASS" else "FAIL"} $what")
    }

    private fun report(line: String) {
        Log.i("DeviceTest", line)
        sendStatus(0, Bundle().apply { putString(REPORT_KEY_STREAMRESULT, "$line\n") })
    }
}
