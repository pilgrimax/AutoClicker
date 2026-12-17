package com.example.autoclicker

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * 当前时间悬浮窗（1.7.2 新增）：精确到秒的实时时钟小窗，可拖动，
 * 开关状态与位置持久化（Prefs）。主界面「显示当前时间浮窗」开关控制，
 * 缺悬浮窗权限时由主界面跳转授权页，授权回来后 sync() 自动显示。
 *
 * 任务（连点器/录制器回放）运行期间自动改为不可触摸，
 * 避免盖住点位时吃掉 dispatchGesture 注入的手势；停止后恢复可拖动。
 */
object ClockOverlayController {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var appContext: Context? = null
    private var clockView: TextView? = null
    private var clockParams: WindowManager.LayoutParams? = null

    val isShowing: Boolean
        get() = clockView != null

    // 对齐整秒刷新：每秒跳动一次，不用高频轮询
    private val tickRunnable = object : Runnable {
        override fun run() {
            val view = clockView ?: return
            val now = System.currentTimeMillis()
            view.text = ScheduleUi.formatClock(now)
            mainHandler.postDelayed(this, 1000L - (now % 1000L) + 10L)
        }
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    /**
     * 按持久化开关同步显示状态：开关开且有悬浮窗权限才显示，
     * 开关关则移除。开关开但无权限时不显示（也不反复跳授权页，
     * 跳转只发生在用户拨动开关时），授权后下次 sync 自动出现。
     */
    fun sync(context: Context) {
        if (Prefs.getShowClockOverlay(context) && Settings.canDrawOverlays(context)) {
            show(context)
        } else if (!Prefs.getShowClockOverlay(context)) {
            hide()
        }
    }

    /** 显示时钟浮窗。无权限或添加失败返回 false，调用方负责提示。 */
    fun show(context: Context): Boolean {
        if (clockView != null) return true
        if (!Settings.canDrawOverlays(context)) return false
        val app = context.applicationContext
        appContext = app
        val wm = windowManager
            ?: (app.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .also { windowManager = it }

        val view = TextView(app).apply {
            text = ScheduleUi.formatClock(System.currentTimeMillis())
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(UiStyle.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(dp(app, 14), dp(app, 8), dp(app, 14), dp(app, 8))
            setBackgroundResource(R.drawable.overlay_panel_bg)
            elevation = dp(app, 6).toFloat()
            contentDescription = "当前时间浮窗，可拖动"
        }

        val (screenWidth, screenHeight) = ScreenSize.realSize(app)
        val savedX = Prefs.getClockOverlayX(app)
        val savedY = Prefs.getClockOverlayY(app)
        val running = AutoClickAccessibilityService.instance?.isRunning == true
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags(touchable = !running),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 首次默认右上角；之后恢复上次拖动位置并钳制在屏幕内
            x = (if (savedX >= 0) savedX else screenWidth - dp(app, 130))
                .coerceIn(0, (screenWidth - dp(app, 60)).coerceAtLeast(0))
            y = (if (savedY >= 0) savedY else dp(app, 90))
                .coerceIn(0, (screenHeight - dp(app, 40)).coerceAtLeast(0))
        }
        view.setOnTouchListener(DragListener(wm, view, params))

        return try {
            wm.addView(view, params)
            clockView = view
            clockParams = params
            mainHandler.removeCallbacks(tickRunnable)
            mainHandler.post(tickRunnable)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 移除时钟浮窗并停止刷新（不改持久化开关）。 */
    fun hide() {
        mainHandler.removeCallbacks(tickRunnable)
        val view = clockView
        if (view != null) {
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
                // 已被系统移除时忽略
            }
        }
        clockView = null
        clockParams = null
    }

    /**
     * 任务运行状态变化时调用：运行时不可触摸（手势穿透），
     * 停止后恢复可拖动。以服务实际状态为准，忽略过期回调。
     */
    fun onTaskRunningChanged() {
        mainHandler.post {
            val view = clockView ?: return@post
            val params = clockParams ?: return@post
            val running = AutoClickAccessibilityService.instance?.isRunning == true
            val newFlags = flags(touchable = !running)
            if (params.flags != newFlags) {
                params.flags = newFlags
                try {
                    windowManager?.updateViewLayout(view, params)
                } catch (_: Exception) {
                    // 窗口已被移除时忽略
                }
            }
        }
    }

    private fun flags(touchable: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!touchable) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return flags
    }

    /** 拖动时钟浮窗，松手保存位置。 */
    private class DragListener(
        private val wm: WindowManager,
        private val view: View,
        private val params: WindowManager.LayoutParams
    ) : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val (screenWidth, screenHeight) =
                        ScreenSize.realSize(view.context)
                    params.x = (startX + (event.rawX - downRawX).roundToInt())
                        .coerceIn(0, (screenWidth - view.width).coerceAtLeast(0))
                    params.y = (startY + (event.rawY - downRawY).roundToInt())
                        .coerceIn(0, (screenHeight - view.height).coerceAtLeast(0))
                    try {
                        wm.updateViewLayout(view, params)
                    } catch (_: Exception) {
                        // 窗口已被移除时忽略
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    appContext?.let {
                        Prefs.saveClockOverlayPosition(it, params.x, params.y)
                    }
                    return true
                }
            }
            return false
        }
    }
}
