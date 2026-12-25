package com.example.npuchat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** 输入框右边的小圆环：上下文用了多少。过半变橙色，到七成变红色。 */
class ContextRing(context: Context, attributes: AttributeSet?) : View(context, attributes) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        strokeCap = Paint.Cap.ROUND
    }

    /** 0 到 1。 */
    var usage = 0.0
        set(value) {
            field = value
            contentDescription = "上下文已用 ${(value * 100).toInt()}%"
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val radius = 8 * density
        val x = width / 2f
        val y = height / 2f
        paint.color = context.getColor(R.color.outline)
        canvas.drawCircle(x, y, radius, paint)
        if (usage <= 0) return
        paint.color = context.getColor(
            when {
                usage >= 0.7 -> R.color.context_high
                usage >= 0.5 -> R.color.context_medium
                else -> R.color.muted
            }
        )
        canvas.drawArc(x - radius, y - radius, x + radius, y + radius, -90f, (360 * usage).toFloat(), false, paint)
    }
}
