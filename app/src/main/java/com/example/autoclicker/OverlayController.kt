package com.example.autoclicker

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 管理两个悬浮窗：
 * 1. 点位标记窗：每个预设步骤一个编号圆点，FLAG_NOT_TOUCHABLE，不拦截点击。
 * 2. 控制窗：可拖动小窗，含开始/停止按钮和当前状态。
 * 两者都用 TYPE_APPLICATION_OVERLAY（minSdk 26 起可用），需要悬浮窗权限。
 */
object OverlayController {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var appContext: Context? = null

    private val markerViews = mutableListOf<View>()

    private var controlView: LinearLayout? = null
    private var controlParams: WindowManager.LayoutParams? = null
    private var toggleButton: Button? = null
    private var statusText: TextView? = null

    val isControlShowing: Boolean
        get() = controlView != null

    fun canDrawOverlays(context: Context): Boolean =
        Settings.canDrawOverlays(context)

    private fun ensureWindowManager(context: Context): WindowManager {
        val app = context.applicationContext
        appContext = app
        val existing = windowManager
        if (existing != null) return existing
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm
        return wm
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    // ---------- 点位标记 ----------

    /**
     * 按当前保存的步骤刷新标记。无悬浮窗权限或开关关闭时只清除、不显示，
     * 不抛异常（权限被中途收回时 addView 会失败，捕获后清掉即可）。
     */
    fun refreshMarkers(context: Context) {
        val wm = ensureWindowManager(context)
        clearMarkers(wm)
        if (!Prefs.getShowMarkers(context)) return
        if (!canDrawOverlays(context)) return

        val steps = Prefs.loadConfig(context).steps
        val size = dp(context, 28)
        steps.forEachIndexed { index, step ->
            val marker = TextView(context).apply {
                text = (index + 1).toString()
                setTextColor(Color.WHITE)
                textSize = 13f
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xCC1565C0.toInt())
                    setStroke(dp(context, 2), Color.WHITE)
                }
            }
            val params = WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = step.x - size / 2
                y = step.y - size / 2
            }
            try {
                wm.addView(marker, params)
                markerViews.add(marker)
            } catch (_: Exception) {
                // 权限被收回等情况下静默跳过，标记不是关键路径
            }
        }
    }

    fun hideMarkers(context: Context) {
        val wm = windowManager ?: return
        clearMarkers(wm)
    }

    private fun clearMarkers(wm: WindowManager) {
        markerViews.forEach { view ->
            try {
                wm.removeView(view)
            } catch (_: Exception) {
                // 已被系统移除时忽略
            }
        }
        markerViews.clear()
    }

    // ---------- 悬浮控制窗 ----------

    /** 显示控制窗。无权限或添加失败返回 false，调用方负责提示用户。 */
    fun showControl(context: Context): Boolean {
        if (controlView != null) {
            syncControlState()
            return true
        }
        if (!canDrawOverlays(context)) return false
        val wm = ensureWindowManager(context)
        val app = appContext ?: context.applicationContext

        val panel = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(app, 10), dp(app, 6), dp(app, 10), dp(app, 10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(app, 12).toFloat()
                setColor(0xE6FFFFFF.toInt())
                setStroke(dp(app, 1), 0xFFB0BEC5.toInt())
            }
        }

        val header = TextView(app).apply {
            text = "≡ 自动点击（拖动）"
            setTextColor(0xFF374151.toInt())
            textSize = 12f
            gravity = Gravity.CENTER
        }
        val status = TextView(app).apply {
            text = "状态：未运行"
            setTextColor(0xFF374151.toInt())
            textSize = 11f
            maxLines = 2
            setPadding(0, dp(app, 4), 0, dp(app, 4))
        }
        val toggle = Button(app).apply {
            text = "开始"
            setTextColor(Color.WHITE)
            textSize = 15f
            minHeight = dp(app, 44)
        }
        val close = Button(app).apply {
            text = "关闭悬浮窗"
            textSize = 11f
            minHeight = dp(app, 32)
        }

        panel.addView(header)
        panel.addView(status)
        panel.addView(toggle)
        panel.addView(close)

        val params = WindowManager.LayoutParams(
            dp(app, 150),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(app, 16)
            y = dp(app, 140)
        }

        toggle.setOnClickListener { onToggleClicked() }
        close.setOnClickListener { hideControl() }
        val dragListener = DragListener(wm, panel, params)
        header.setOnTouchListener(dragListener)
        status.setOnTouchListener(dragListener)

        return try {
            wm.addView(panel, params)
            controlView = panel
            controlParams = params
            toggleButton = toggle
            statusText = status
            syncControlState()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun hideControl() {
        val view = controlView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Exception) {
            // 已被系统移除时忽略
        }
        controlView = null
        controlParams = null
        toggleButton = null
        statusText = null
    }

    private fun onToggleClicked() {
        val context = appContext ?: return
        val service = AutoClickAccessibilityService.instance
        if (service == null) {
            toast(context, "辅助功能服务未运行，请先在应用内开启")
            return
        }
        if (service.isRunning) {
            service.stopTask()
            return
        }
        val config = Prefs.loadConfig(context)
        if (config.steps.isEmpty()) {
            toast(context, "没有预设步骤，请先在应用内添加")
            return
        }
        service.startTask(config)
    }

    /** 任务状态变化时由辅助功能服务调用，同步按钮文案和状态行。 */
    fun updateTaskStatus(message: String?, running: Boolean) {
        mainHandler.post {
            if (message != null) {
                statusText?.text = message
            }
            applyToggleState(running)
        }
    }

    private fun syncControlState() {
        val running = AutoClickAccessibilityService.instance?.isRunning == true
        applyToggleState(running)
        if (!running && statusText?.text.isNullOrBlank()) {
            statusText?.text = "状态：未运行"
        }
    }

    private fun applyToggleState(running: Boolean) {
        val button = toggleButton ?: return
        val context = appContext ?: return
        button.text = if (running) "停止" else "开始"
        button.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, 8).toFloat()
            setColor(if (running) 0xFFC62828.toInt() else 0xFF2E7D32.toInt())
        }
    }

    private fun toast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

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
                    val metrics = view.resources.displayMetrics
                    params.x = (startX + (event.rawX - downRawX).toInt())
                        .coerceIn(0, (metrics.widthPixels - view.width).coerceAtLeast(0))
                    params.y = (startY + (event.rawY - downRawY).toInt())
                        .coerceIn(0, (metrics.heightPixels - view.height).coerceAtLeast(0))
                    try {
                        wm.updateViewLayout(view, params)
                    } catch (_: Exception) {
                        // 窗口已被移除时忽略
                    }
                    return true
                }
            }
            return false
        }
    }
}
