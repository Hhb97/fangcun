package com.example.npuchat

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.security.MessageDigest

enum class Accelerator { NPU, GPU, CPU, CLOUD }

/**
 * 已导入的模型。能在哪种硬件上运行由文件名决定，这是 LiteRT 社区模型的命名惯例。
 * [cloud] 不为空时是云端模型，[file] 只用来当标识，并不存在。
 */
data class Model(val file: File, private val chosenContextTokens: Int? = null, val cloud: CloudModel? = null) {
    val fileName: String get() = file.name
    val name: String
        get() = cloud?.name ?: known?.name ?: fileName.removeSuffix(ModelStore.EXTENSION).substringBefore('_').substringBefore(".mediatek")

    private val known: ModelStore.Known? get() = ModelStore.known.find { it.fileName == fileName }

    /** 带芯片型号的是 NPU 专用模型，其余是通用模型。第一个是默认选择。 */
    val accelerators: List<Accelerator>
        get() = when {
            cloud != null -> listOf(Accelerator.CLOUD)
            ModelStore.chipOf(fileName) != null -> listOf(Accelerator.NPU)
            known?.preferCpu == true -> listOf(Accelerator.CPU, Accelerator.GPU)
            else -> listOf(Accelerator.GPU, Accelerator.CPU)
        }

    /** 确切知道的上下文长度，加载时按它分配。 */
    val exactContextTokens: Int?
        get() = chosenContextTokens?.takeIf { it in contextChoices } ?: cloud?.let { contextChoices.first() } ?: known?.contextTokens ?: Regex("ekv(\\d+)").find(fileName)?.groupValues?.get(1)?.toInt()

    /** 用户可以选的上下文长度。编译时就固定的模型没有选择。 */
    val contextChoices: List<Int> get() = if (cloud != null) CloudModel.CONTEXT_CHOICES else known?.contextChoices.orEmpty()

    /** 不知道确切长度时按较小的值估计，只会早一点精简历史。 */
    val contextTokens: Int get() = exactContextTokens ?: 1280

    /** 为空表示不加重复惩罚。 */
    val repetitionPenalty: Float? get() = known.let { if (it == null) 1.1f else it.repetitionPenalty }
    val audioTokensPerSecond: Double get() = known?.audioTokensPerSecond ?: 25.0

    val supportsImages: Boolean get() = cloud != null || sections.contains("vision_encoder", ignoreCase = true)
    val supportsAudio: Boolean get() = cloud == null && sections.contains("audio_encoder", ignoreCase = true)

    /** 文件开头列出了包含的各个部分，有对应的编码器才能看图、听语音。 */
    private val sections: String by lazy {
        val head = ByteArray(HEAD_SIZE)
        val size = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0).coerceAtLeast(0)
        String(head, 0, size, Charsets.ISO_8859_1)
    }

    private companion object {
        const val HEAD_SIZE = 64 * 1024
    }
}

/** 模型库就是应用私有目录里的模型文件，不需要另外维护清单。 */
object ModelStore {
    const val EXTENSION = ".litertlm"
    private const val HEADER = "LITERTLM"
    private const val KEY_MODEL = "model"
    private const val KEY_ACCELERATOR = "accelerator"
    private const val KEY_CONTEXT = "context:"
    private const val KEY_CLOUD = "cloud"
    private const val ASSISTANT = "gemma-4-E2B-it.litertlm"

    /** 已知校验值的模型，导入时核对完整性。 */
    class Known(
        val name: String,
        val fileName: String,
        val sha256: String,
        val contextTokens: Int,
        val repetitionPenalty: Float? = 1.1f,
        val audioTokensPerSecond: Double = 6.25,
        val preferCpu: Boolean = false,
        val contextChoices: List<Int> = emptyList(),
    )

    /** 推荐的聊天模型。实测 1B 版写到数字时经常死循环，这个不会。 */
    val recommended = Known(
        "Gemma 3n E2B",
        "gemma-3n-E2B-it-int4.mediatek.mt6993.litertlm",
        "ba38d54766a3a51cb977499a852d9839843c496a4f2f16c8b472a2cd52b8ab94",
        // NPU 版编译时固定为 2048。填大了不会报错，只在日志里有一条警告，长文字会处理到一半中断
        2048,
    )
    val known = listOf(
        recommended,
        // 实测 CPU 和 GPU 写得一样快，CPU 加载快得多，还少用 1.2 GB 内存；GPU 的优势是读长文字快
        Known(
            "Gemma 4 E2B",
            "gemma-4-E2B-it.litertlm",
            "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415",
            4096,
            repetitionPenalty = null,
            audioTokensPerSecond = 25.0,
            preferCpu = true,
            contextChoices = listOf(4096, 8192, 16384, 32768),
        ),
        // 用 npu/gemma4-mt6993 分支的脚本编译和拼接，长度编译前就固定了
        Known(
            "Gemma 4 E2B",
            "gemma-4-E2B-it.mediatek.mt6993.litertlm",
            "c80cd8dc80503cf5dc500f3ffc685b46f8beaca29a6247c4bc4a60512ec7ba76",
            4096,
            repetitionPenalty = null,
            audioTokensPerSecond = 25.0,
        ),
        Known(
            "Gemma 3 1B",
            "Gemma3-1B-IT_q4_ekv1280_mt6993.litertlm",
            "adb161e25d7f3ad753d07f66992a8b88015b662e343c35edd16a0a2914cd8960",
            1280,
        ),
        Known(
            "Gemma 3 1B 通用版",
            "gemma3-1b-it-int4.litertlm",
            "1325ae366d31950f137c9c357b9fa89448b176d76998180c08ceaca78bba98be",
            4096,
        ),
    )

    private val chip = Regex("(?<![a-z0-9])(mt\\d{4}|sm\\d{4}|qcs\\d{4}|tensor_g\\d)(?![0-9])", RegexOption.IGNORE_CASE)

    fun chipOf(fileName: String): String? = chip.find(fileName)?.value?.uppercase()

    fun list(context: Context): List<Model> =
        context.filesDir.listFiles { file -> file.name.endsWith(EXTENSION) }.orEmpty()
            .sortedBy { it.name.lowercase() }
            .map { Model(it, chosenContext(context, it.name)) }

    fun listCloud(context: Context): List<Model> = Cloud.models.map { Model(File(it.id), chosenContext(context, it.id), it) }

    private fun chosenContext(context: Context, name: String) = preferences(context).getString(KEY_CONTEXT + name, null)?.toIntOrNull()

    /** 之后要重新读取 [list] 才会生效。 */
    fun chooseContext(context: Context, model: Model, tokens: Int) =
        preferences(context).edit().putString(KEY_CONTEXT + model.fileName, tokens.toString()).apply()

    /** 聊天页上次选了云端模型时不为空。划词和悬浮球不看这个，一直用本地模型，免得把别的应用里的文字发出去。 */
    fun selectedCloud(context: Context): Model? = if (!Cloud.hasKey(context)) null
        else listCloud(context).find { it.fileName == preferences(context).getString(KEY_CLOUD, null) }

    /** 上次选择的本地模型和硬件；没选过时优先用 NPU 模型。一个模型都没有时为空。 */
    fun selected(context: Context): Pair<Model, Accelerator>? {
        val preferences = preferences(context)
        val models = list(context)
        val model = models.find { it.fileName == preferences.getString(KEY_MODEL, null) }
            ?: models.find { Accelerator.NPU in it.accelerators }
            ?: models.firstOrNull()
            ?: return null
        val last = model.accelerators.find { it.name == preferences.getString(KEY_ACCELERATOR, null) }
        return model to (last ?: model.accelerators.first())
    }

    /** 助手用的模型：只有 Gemma 4 测过工具调用。总用默认的上下文长度，与聊天页选的无关。没有导入时为空。 */
    fun assistant(context: Context): Model? = list(context).find { it.fileName == ASSISTANT }?.let { Model(it.file) }

    /** 选云端模型时，仍记着上次的本地模型。 */
    fun select(context: Context, model: Model, accelerator: Accelerator) = preferences(context).edit().apply {
        if (model.cloud != null) putString(KEY_CLOUD, model.fileName)
        else remove(KEY_CLOUD).putString(KEY_MODEL, model.fileName).putString(KEY_ACCELERATOR, accelerator.name)
    }.apply()

    private fun preferences(context: Context) = context.getSharedPreferences("session", Context.MODE_PRIVATE)

    fun file(context: Context, model: Known) = File(context.filesDir, model.fileName)

    /** 打开系统文件选择器，默认停在 Download。 */
    fun pickIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
        .addCategory(Intent.CATEGORY_OPENABLE)
        .setType("*/*")
        .putExtra(
            DocumentsContract.EXTRA_INITIAL_URI,
            DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"),
        )

    /** 把用户选的文件复制到应用私有目录，边复制边校验。耗时操作，要放在后台线程。 */
    fun import(context: Context, uri: Uri, onProgress: (Int) -> Unit): Model {
        val (name, size) = describe(context, uri)
        if (!name.endsWith(EXTENSION, ignoreCase = true)) throw IOException("请选择 $EXTENSION 格式的模型文件")
        val target = chipOf(name)
        if (target != null && !target.equals(Build.SOC_MODEL, ignoreCase = true)) {
            throw IOException("这个模型只能在 $target 上运行，本机芯片是 ${Build.SOC_MODEL}")
        }
        if (context.filesDir.usableSpace < size + 200_000_000L) throw IOException("手机存储空间不足")

        val file = File(context.filesDir, name)
        val temp = File(context.filesDir, "$name.part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("无法打开所选文件")
            input.use {
                temp.outputStream().use { output ->
                    val buffer = ByteArray(1 shl 20)
                    var lastPercent = -1
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        copied += n
                        val percent = if (size > 0) (copied * 100 / size).toInt().coerceAtMost(100) else 0
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent)
                        }
                    }
                }
            }
            val header = temp.inputStream().use { String(ByteArray(HEADER.length).also(it::read), Charsets.US_ASCII) }
            val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
            val expected = known.find { it.fileName == name }?.sha256
            if (header != HEADER || (size > 0 && copied != size) || (expected != null && sha256 != expected)) {
                throw IOException("文件损坏或下载不完整，请重新下载 $name")
            }
            if (!temp.renameTo(file)) throw IOException("保存模型失败")
            return Model(file)
        } finally {
            temp.delete()
        }
    }

    private fun describe(context: Context, uri: Uri): Pair<String, Long> {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                val size = if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) cursor.getLong(sizeColumn) else 0
                // 浏览器重复下载时会在文件名后加“ (1)”
                return File(name).name.replace(Regex("\\s*\\(\\d+\\)(?=\\.)"), "") to size
            }
        }
        throw IOException("无法读取所选文件")
    }
}
