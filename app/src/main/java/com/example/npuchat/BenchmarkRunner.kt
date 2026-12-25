package com.example.npuchat

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.BenchmarkInfo
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.benchmark
import kotlin.concurrent.thread

/**
 * 用 LiteRT-LM 自带的测速函数依次测三种后端，读入和生成的 token 数、上下文长度都相同。
 * 每种后端先预热一次（不计入），再测 [RUNS] 次取中位数。属性只在主线程读写。
 */
class BenchmarkRunner(private val context: Context) {
    enum class Target(val model: ModelStore.Known) {
        NPU(ModelStore.npuModel), GPU(ModelStore.genericModel), CPU(ModelStore.genericModel)
    }

    data class Result(val decode: Double, val prefill: Double, val firstTokenMs: Double, val loadMs: Double)

    val results = mutableMapOf<Target, Result>()
    val failures = mutableMapOf<Target, String>()
    var listener: (() -> Unit)? = null
    var running = false
        private set
    var percent = 0
        private set
    var status = ""
        private set

    private val main = Handler(Looper.getMainLooper())

    val needsModel get() = !ModelStore.file(context, ModelStore.genericModel).exists()

    fun importModel(uri: Uri) = work {
        try {
            ModelStore.import(context, uri) { update(it, "正在导入 $it%") }
            if (needsModel) "这不是测试用的通用版模型" else "导入完成，可以开始测试"
        } catch (e: Exception) {
            "导入失败：${e.message}"
        }
    }

    fun start() {
        results.clear()
        failures.clear()
        work {
            var step = 0
            val steps = Target.entries.size * (RUNS + 1)
            for (target in Target.entries) {
                if (target != Target.entries.first()) {
                    update(step * 100 / steps, "休息 ${REST_MS / 1000} 秒，让手机降温")
                    Thread.sleep(REST_MS)
                }
                try {
                    val runs = (0..RUNS).mapNotNull { run ->
                        val label = if (run == 0) "预热" else "第 $run 次，共 $RUNS 次"
                        update(step++ * 100 / steps, "正在测 $target：$label")
                        val info = measure(target)
                        Log.i(TAG, "$target run=$run thermal=${thermalStatus()} $info")
                        info.takeIf { run > 0 }
                    }
                    val result = Result(
                        decode = runs.median { it.lastDecodeTokensPerSecond },
                        prefill = runs.median { it.lastPrefillTokensPerSecond },
                        firstTokenMs = runs.median { it.timeToFirstTokenInSecond * 1000 },
                        loadMs = runs.median { it.initTimeInSecond * 1000 },
                    )
                    Log.i(TAG, "$target MEDIAN $result")
                    main.post { results[target] = result }
                } catch (e: Throwable) {
                    Log.e(TAG, "$target FAILED", e)
                    step = (target.ordinal + 1) * (RUNS + 1)
                    main.post { failures[target] = e.message ?: e.toString() }
                }
            }
            Log.i(TAG, "ALL DONE")
            "测试完成"
        }
    }

    @OptIn(ExperimentalApi::class)
    private fun measure(target: Target): BenchmarkInfo = benchmark(
        modelPath = ModelStore.file(context, target.model).path,
        backend = when (target) {
            Target.NPU -> Backend.NPU(context.applicationInfo.nativeLibraryDir)
            Target.GPU -> Backend.GPU()
            Target.CPU -> Backend.CPU()
        },
        prefillTokens = PREFILL_TOKENS,
        decodeTokens = DECODE_TOKENS,
        cacheDir = context.cacheDir.path,
        // NPU 模型编译时已固定为 1280；通用版默认 4096，要改成一样才公平
        maxNumTokens = if (target == Target.NPU) null else CONTEXT_TOKENS,
    )

    private fun thermalStatus() = context.getSystemService(PowerManager::class.java).currentThermalStatus

    private fun work(block: () -> String) {
        running = true
        update(0, "")
        thread {
            val finalStatus = block()
            main.post { running = false }
            update(100, finalStatus)
        }
    }

    private fun update(percent: Int, status: String) = main.post {
        this.percent = percent
        this.status = status
        listener?.invoke()
    }

    private fun List<BenchmarkInfo>.median(value: (BenchmarkInfo) -> Double) = map(value).sorted()[size / 2]

    companion object {
        const val RUNS = 3
        const val PREFILL_TOKENS = 256
        const val DECODE_TOKENS = 128
        private const val CONTEXT_TOKENS = 1280
        private const val REST_MS = 10_000L
        private const val TAG = "NpuBench"
    }
}
