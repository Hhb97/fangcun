package com.example.npuchat

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Process
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import com.example.npuchat.BenchmarkRunner.Result
import com.example.npuchat.BenchmarkRunner.Target

class BenchmarkActivity : Activity() {
    private class Metric(val name: String, val unit: String, val higherIsBetter: Boolean, val value: (Result) -> Double)

    private lateinit var runner: BenchmarkRunner

    private val metrics = listOf(
        Metric("生成速度", "token/秒", true) { it.decode },
        Metric("读入速度", "token/秒", true) { it.prefill },
        Metric("首字耗时", "毫秒", false) { it.firstTokenMs },
        Metric("加载耗时", "毫秒", false) { it.loadMs },
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.benchmark)
        @Suppress("DEPRECATION")
        runner = lastNonConfigurationInstance as BenchmarkRunner? ?: BenchmarkRunner(applicationContext)
        runner.listener = ::render
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        render()
    }

    @Deprecated("Deprecated in Java")
    override fun onRetainNonConfigurationInstance(): Any = runner

    override fun onDestroy() {
        runner.listener = null
        super.onDestroy()
        // 测速函数无法中途取消，直接结束这个独立进程
        if (isFinishing && runner.running) Process.killProcess(Process.myPid())
    }

    private fun render() {
        val intro = findViewById<TextView>(R.id.intro)
        val action = findViewById<TextView>(R.id.action)
        val progress = findViewById<ProgressBar>(R.id.progress)
        val status = findViewById<TextView>(R.id.status)
        val failures = findViewById<TextView>(R.id.failures)

        if (runner.needsModel) {
            intro.text = "GPU 和 CPU 不能运行 NPU 专用模型，需要再导入通用版，约 584 MB：\n${ModelStore.genericModel.fileName}"
            action.setText(R.string.choose_file)
            action.setOnClickListener {
                @Suppress("DEPRECATION")
                startActivityForResult(ModelStore.pickIntent(), PICK_MODEL)
            }
        } else {
            intro.text = "每种后端读入 ${BenchmarkRunner.PREFILL_TOKENS}、生成 ${BenchmarkRunner.DECODE_TOKENS} 个 token。" +
                "先预热一次，再测 ${BenchmarkRunner.RUNS} 次取中位数。测试时请停留在此页面。"
            action.setText(R.string.start_benchmark)
            action.setOnClickListener { runner.start() }
        }
        action.visibility = if (runner.running) View.GONE else View.VISIBLE
        progress.visibility = if (runner.running) View.VISIBLE else View.GONE
        progress.progress = runner.percent
        status.text = runner.status
        failures.text = runner.failures.entries.joinToString("\n\n") { (target, error) -> "$target 测试失败：$error" }
        renderTable()

        if (runner.running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun renderTable() {
        val table = findViewById<TableLayout>(R.id.table)
        table.removeAllViews()
        if (runner.results.isEmpty()) return
        table.addView(TableRow(this).apply {
            addView(cell("", R.color.muted))
            Target.entries.forEach { addView(cell(it.name, R.color.muted, Gravity.END)) }
        })
        metrics.forEach { metric ->
            val values = runner.results.mapValues { metric.value(it.value) }
            val best = if (metric.higherIsBetter) values.values.max() else values.values.min()
            table.addView(TableRow(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(cell("${metric.name}\n${metric.unit}", R.color.text))
                Target.entries.forEach { target ->
                    val value = values[target]
                    val isBest = value == best && values.size > 1
                    val text = when {
                        value == null -> "–"
                        value < 100 -> "%.1f".format(value)
                        else -> "%.0f".format(value)
                    }
                    addView(cell(text, if (isBest) R.color.accent else R.color.text, Gravity.END).apply {
                        textSize = 17f
                        if (isBest) typeface = Typeface.DEFAULT_BOLD
                    })
                }
            })
        }
    }

    private fun cell(content: String, color: Int, align: Int = Gravity.START) = TextView(this).apply {
        text = content
        textSize = 14f
        gravity = align
        setTextColor(getColor(color))
        val vertical = (10 * resources.displayMetrics.density).toInt()
        setPadding(0, vertical, 0, vertical)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data
        if (requestCode == PICK_MODEL && resultCode == RESULT_OK && uri != null) runner.importModel(uri)
    }

    private companion object {
        const val PICK_MODEL = 1
    }
}
