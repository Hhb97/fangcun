package com.example.npuchat

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import androidx.core.app.ServiceCompat
import kotlin.math.hypot

/**
 * 悬浮在其他应用上面的半透明圆球：点一下处理刚复制的文字，可以拖动，松手后贴到屏幕边上，
 * 几秒不碰就折叠，只露出半个。折叠时也可以直接点。
 * 用前台服务是为了不被系统冻结或关掉。
 */
class FloatingBall : Service() {
    private lateinit var windows: WindowManager
    private var ball: View? = null
    private val size by lazy { resources.getDimensionPixelSize(R.dimen.floating_ball) }
    private val foldedSize by lazy { resources.getDimensionPixelSize(R.dimen.floating_ball_folded) }
    private val position = WindowManager.LayoutParams(
        0,
        0,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.LEFT }

    /** 移动、折叠或展开的动画。 */
    private var moving: ValueAnimator? = null
    private var onLeft = false

    /** 0 是完整的圆球，1 是完全折叠。 */
    private var folded = 0f
    private val foldLater = Runnable { animate(folded, 1f, ::fold) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(this, 1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            if (ball == null) addBall()
        } catch (e: Exception) {
            // 权限被收回，或系统不允许在后台恢复；下次打开应用时再试
            Log.w(TAG, "Could not show the ball", e)
            stopSelf()
        }
        return START_STICKY
    }

    @SuppressLint("InflateParams") // 悬浮窗没有上级视图
    private fun addBall() {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val context = createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        windows = context.getSystemService(WindowManager::class.java)
        val view = LayoutInflater.from(context).inflate(R.layout.floating_ball, null)
        view.setOnTouchListener(Dragging())
        // 从屏幕边上往外拖时，不要触发系统的返回手势
        view.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            view.systemGestureExclusionRects = listOf(Rect(0, 0, right - left, bottom - top))
        }
        view.setOnClickListener {
            startActivity(
                Intent(this, TextActivity::class.java)
                    .setAction(TextActivity.ACTION_CLIPBOARD)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        view.alpha = IDLE_ALPHA
        position.width = size
        position.height = size
        place()
        windows.addView(view, position)
        ball = view
        instance = this
        updateVisibility()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 转屏后仍贴着原来那一边，高度按比例换算
        if (ball == null) return
        moving?.cancel()
        place()
        fold(folded)
    }

    override fun onDestroy() {
        instance = null
        moving?.cancel()
        ball?.removeCallbacks(foldLater)
        ball?.let { windows.removeView(it) }
        ball = null
        super.onDestroy()
    }

    /** 可以停放的范围：屏幕去掉状态栏和导航栏，再减去球的大小。 */
    private fun range(): Pair<Int, Int> {
        val metrics = windows.currentWindowMetrics
        val bars = metrics.windowInsets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        return (metrics.bounds.width() - bars.left - bars.right - size).coerceAtLeast(1) to
            (metrics.bounds.height() - bars.top - bars.bottom - size).coerceAtLeast(1)
    }

    private fun place() {
        val (width, height) = range()
        val preferences = preferences(this)
        onLeft = preferences.getBoolean(KEY_LEFT, false)
        position.x = if (onLeft) 0 else width
        position.y = (preferences.getFloat(KEY_HEIGHT, 0.6f) * height).toInt()
    }

    /** 重新出现时先完整显示，再折叠。 */
    private fun updateVisibility() {
        val ball = ball ?: return
        ball.removeCallbacks(foldLater)
        moving?.cancel()
        ball.visibility = if (visibleActivities > 0) View.GONE else View.VISIBLE
        fold(0f)
        if (ball.visibility == View.VISIBLE) ball.postDelayed(foldLater, FOLD_AFTER_MS)
    }

    /** 折叠就是把窗口收窄，球的另一半留在窗口外面。只在贴边时调用。 */
    private fun fold(fraction: Float) {
        folded = fraction
        val hidden = ((size - foldedSize) * fraction).toInt()
        position.width = size - hidden
        position.x = if (onLeft) 0 else range().first + hidden
        ball?.findViewById<View>(R.id.ball)?.translationX = if (onLeft) -hidden.toFloat() else 0f
        update()
    }

    private fun update() {
        ball?.let { if (it.isAttachedToWindow) windows.updateViewLayout(it, position) }
    }

    private fun animate(from: Float, to: Float, onUpdate: (Float) -> Unit) {
        moving?.cancel()
        moving = ValueAnimator.ofFloat(from, to).apply {
            duration = 180
            addUpdateListener { onUpdate(it.animatedValue as Float) }
            start()
        }
    }

    private inner class Dragging : View.OnTouchListener {
        private val slop = ViewConfiguration.get(this@FloatingBall).scaledTouchSlop
        private var startX = 0
        private var startY = 0
        private var downX = 0f
        private var downY = 0f
        private var dragging = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    moving?.cancel()
                    view.removeCallbacks(foldLater)
                    if (folded > 0) fold(0f)
                    startX = position.x
                    startY = position.y
                    downX = event.rawX
                    downY = event.rawY
                    dragging = false
                    view.animate().alpha(1f).setDuration(100)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && hypot(dx, dy) < slop) return true
                    dragging = true
                    val (width, height) = range()
                    position.x = (startX + dx).toInt().coerceIn(0, width)
                    position.y = (startY + dy).toInt().coerceIn(0, height)
                    update()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.animate().alpha(IDLE_ALPHA).setDuration(400)
                    if (dragging) snap() else if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                    view.postDelayed(foldLater, FOLD_AFTER_MS)
                }
            }
            return true
        }
    }

    private fun snap() {
        val (width, height) = range()
        onLeft = position.x < width / 2
        preferences(this).edit().putBoolean(KEY_LEFT, onLeft).putFloat(KEY_HEIGHT, position.y / height.toFloat()).apply()
        animate(position.x.toFloat(), if (onLeft) 0f else width.toFloat()) {
            position.x = it.toInt()
            update()
        }
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.floating_ball), NotificationManager.IMPORTANCE_MIN)
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mark)
            .setContentTitle(getString(R.string.floating_ball_on))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "NpuChat"
        private const val CHANNEL = "ball"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_LEFT = "left"
        private const val KEY_HEIGHT = "height"
        private const val IDLE_ALPHA = 0.45f
        private const val FOLD_AFTER_MS = 3_000L

        @SuppressLint("StaticFieldLeak") // 服务结束时清空
        private var instance: FloatingBall? = null
        private var visibleActivities = 0

        private fun preferences(context: Context) = context.getSharedPreferences("ball", Context.MODE_PRIVATE)

        fun isAllowed(context: Context) = Settings.canDrawOverlays(context)

        fun isEnabled(context: Context) = preferences(context).getBoolean(KEY_ENABLED, false) && isAllowed(context)

        fun setEnabled(context: Context, enabled: Boolean) {
            preferences(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
            sync(context)
        }

        /** 按设置打开或关闭，只在应用位于前台时调用。手机重启或服务被系统关掉后，再次打开应用时靠它恢复。 */
        fun sync(context: Context) {
            val intent = Intent(context, FloatingBall::class.java)
            if (isEnabled(context)) context.startService(intent) else context.stopService(intent)
        }

        /** 自己的界面显示时隐藏，免得挡住内容。在 onStart 和 onStop 里成对调用。 */
        fun onActivityVisible(visible: Boolean) {
            visibleActivities += if (visible) 1 else -1
            instance?.updateVisibility()
        }
    }
}
