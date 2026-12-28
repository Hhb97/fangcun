package com.example.npuchat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.exp

/** 一次重读从什么时候开始，预计要多久。时间用 [SystemClock.elapsedRealtime]。 */
class Reading(val startedAt: Long, val expectedMs: Long) {
    /** 框架不报告真实进度，按预计用时走。超时以后越走越慢，没读完就不会走到头。 */
    fun progress(now: Long): Float {
        val time = (now - startedAt).coerceAtLeast(0) / expectedMs.coerceAtLeast(1).toFloat()
        return if (time <= SLOW_FROM) time else SLOW_FROM + (0.98f - SLOW_FROM) * (1 - exp(-(time - SLOW_FROM) * 2))
    }

    companion object {
        private const val SLOW_FROM = 0.85f

        /** 没有校准过的估计，按天玑 9500 实测得出。 */
        fun estimateMs(accelerator: Accelerator, tokens: Int): Double {
            val perToken = when (accelerator) {
                Accelerator.NPU -> 1.5
                Accelerator.GPU -> 1.0
                Accelerator.CPU -> 3.0
                Accelerator.CLOUD -> return 0.0
            }
            return 200 + tokens * perToken
        }

        /** 用实际用时校准，[factor] 是实际与估计的比例。偶尔一次很慢时不会一下子带偏。 */
        fun calibrate(factor: Double?, estimatedMs: Double, actualMs: Long): Double {
            val latest = (actualMs / estimatedMs).coerceIn(0.1, 10.0)
            return if (factor == null) latest else (factor + latest) / 2
        }
    }
}

/** 标题栏下面的细进度条，只在重读时显示。 */
class ReadingBar(context: Context, attributes: AttributeSet?) : View(context, attributes) {
    private val paint = Paint().apply { color = context.getColor(R.color.context_medium) }

    var reading: Reading? = null
        set(value) {
            if (field === value) return
            field = value
            // 一直占着位置，出现和消失时内容不会跳动
            visibility = if (value != null) VISIBLE else INVISIBLE
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val reading = reading ?: return
        canvas.drawRect(0f, 0f, width * reading.progress(SystemClock.elapsedRealtime()), height.toFloat(), paint)
        postInvalidateOnAnimation()
    }
}
