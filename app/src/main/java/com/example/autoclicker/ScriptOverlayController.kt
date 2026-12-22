package com.example.autoclicker

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 录制器脚本浮窗组（1.9.7）：所有脚本行放在同一个悬浮 Window 内。
 * App 启动按钮只显示/关闭整组；每个脚本在自己的行内启停或关闭。
 * 按住标题、空白或任意脚本行拖动时，整组一起移动。
 */
object ScriptOverlayController {

    private val mainHandler = Handler(Looper.getMainLooper())

    private class Chip(
        val scriptId: Long,
        val row: LinearLayout,
        val playButton: ImageButton,
        val nameText: TextView
    )

    private val chips = LinkedHashMap<Long, Chip>()
    private val dismissedIds = mutableSetOf<Long>()
    private var windowManager: WindowManager? = null
    private var appContext: Context? = null
    private var container: LinearLayout? = null

    val isShowing: Boolean
        get() = container != null

    var onVisibilityChanged: ((Boolean) -> Unit)? = null

    fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun ensureWindowManager(context: Context): WindowManager {
        val app = context.applicationContext
        appContext = app
        val existing = windowManager
        if (existing != null) return existing
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm
        return wm
    }

    private fun overlayParams(context: Context) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = dp(context, 6)
        y = dp(context, 140)
    }

    /** App 启动按钮：只打开脚本浮窗组，不运行脚本。每次打开重新显示全部脚本。 */
    fun showAll(context: Context): Boolean {
        if (!RecorderController.ensurePermissions(context)) return false
        if (!canDrawOverlays(context)) {
            toast(context, "悬浮窗权限不可用，请重新授权")
            RecorderController.openOverlaySettings(context)
            return false
        }
        val stored = ScriptStore.loadScripts(context)
        if (stored.isEmpty()) {
            toast(context, "还没有脚本，请先新建并添加动作")
            return false
        }
        OverlayController.hideToolbarWindowsOnly()
        dismissedIds.clear()
        return syncRowsAndEnsureContainer(context, stored)
    }

    /** 列表变化时只更新现有浮窗组；× 关闭过的脚本不会因此自动重新出现。 */
    fun syncScripts(context: Context) {
        if (!isShowing) return
        syncRows(context, ScriptStore.loadScripts(context))
    }

    private fun syncRows(context: Context, stored: List<RecordScript>) {
        val storedIds = stored.map { it.id }.toSet()
        chips.keys.filter { it !in storedIds }.toList().forEach { removeRow(it) }
        stored.forEach { script ->
            if (script.id in dismissedIds) return@forEach
            val old = chips[script.id]
            if (old != null) {
                old.nameText.text = script.name
            } else {
                addRow(context.applicationContext, script)
            }
        }
        syncState()
    }

    private fun addRow(context: Context, script: RecordScript): Chip? {
        val root = container ?: return null
        val iconSize = when (Prefs.getControlSize(context)) { 0 -> 30; 2 -> 44; else -> 36 }
        val play = UiStyle.iconButton(
            context, R.drawable.ic_play, "启动/停止脚本", UiStyle.PRIMARY_DARK,
            sizeDp = iconSize, iconPaddingDp = iconSize / 4
        )
        val name = TextView(context).apply {
            text = script.name
            textSize = 13f
            setTextColor(UiStyle.TEXT_PRIMARY)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                dp(context, 96), LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(context, 2), 0, dp(context, 4), 0)
        }
        val close = UiStyle.iconButton(
            context, R.drawable.ic_close, "关闭该脚本浮窗", UiStyle.ICON_TINT,
            sizeDp = iconSize, iconPaddingDp = iconSize / 4
        )
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 4), dp(context, 2), dp(context, 2), dp(context, 2))
            setBackgroundResource(R.drawable.overlay_panel_bg)
            contentDescription = "${script.name}脚本，按住可整组拖动"
            addView(play)
            addView(name)
            addView(close)
        }
        val chip = Chip(script.id, row, play, name)
        play.setOnClickListener { onChipPlayClicked(script.id) }
        close.setOnClickListener { onChipCloseClicked(script.id) }
        chips[script.id] = chip
        root.addView(row)
        return chip
    }

    /**
     * 整个浮窗组只创建一次。以 addView 是否抛异常作为创建结果，
     * 不再依赖部分 ROM 上可能延迟的 isAttachedToWindow 判断。
     */
    private fun ensureContainer(context: Context): Boolean {
        if (container != null) return true
        if (!canDrawOverlays(context)) return false
        val wm = ensureWindowManager(context)
        val app = context.applicationContext
        val root = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(app, 2), dp(app, 2), dp(app, 2), dp(app, 2))
            elevation = dp(app, 6).toFloat()
        }
        val params = overlayParams(app)
        val serviceWm = AutoClickAccessibilityService.instance
            ?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val managers = if (serviceWm != null && serviceWm !== wm) listOf(wm, serviceWm) else listOf(wm)
        var cause: Exception? = null
        for (manager in managers) {
            try {
                manager.addView(root, params)
                container = root
                makeDraggable(root, params, manager)
                notifyVisibilityChanged()
                return true
            } catch (e: Exception) {
                cause = e
            }
        }
        val error = cause
        Log.e(TAG, "script overlay container create failed", error)
        AppLog.append("脚本浮窗创建失败：${error?.javaClass?.simpleName ?: "未知错误"}")
        toast(context, "脚本浮窗打开失败（${error?.javaClass?.simpleName ?: "未知错误"}），请检查悬浮窗权限")
        return false
    }

    private fun syncRowsAndEnsureContainer(context: Context, stored: List<RecordScript>): Boolean {
        if (!ensureContainer(context)) return false
        syncRows(context, stored)
        return true
    }

    fun hideAllAndStop() {
        val service = AutoClickAccessibilityService.instance
        if (service?.isRunning == true && service.activeScriptId != 0L) {
            service.stopTask(notify = true, returnToStart = false)
        }
        hideAll()
    }

    fun launchScript(context: Context, script: RecordScript) {
        val service = AutoClickAccessibilityService.instance
        if (service?.isRunning == true && service.activeScriptId == script.id) {
            service.stopTask()
            syncState()
            return
        }
        if (!RecorderController.ensurePermissions(context)) return
        OverlayController.hideToolbar()
        if (!syncRowsAndEnsureContainer(context, ScriptStore.loadScripts(context))) return
        if (service == null) {
            toast(context, "辅助功能服务未连接，请在系统设置中重新开启")
            RecorderController.openAccessibilitySettings(context)
            return
        }
        dismissedIds.remove(script.id)
        syncRows(context, ScriptStore.loadScripts(context))
        service.startScript(script)
        syncState()
    }

    fun onChipPlayClicked(scriptId: Long) {
        val context = appContext ?: return
        val service = AutoClickAccessibilityService.instance
        if (service == null) {
            toast(context, "辅助功能服务未连接，请重新开启")
            RecorderController.openAccessibilitySettings(context)
            return
        }
        if (service.isRunning && service.activeScriptId == scriptId) {
            service.stopTask()
        } else {
            val fresh = ScriptStore.findScript(context, scriptId)
            if (fresh == null || fresh.actions.isEmpty()) {
                toast(context, "脚本没有动作，请先在录制窗中录制或添加")
                return
            }
            service.startScript(fresh)
        }
        syncState()
    }

    /** × 只关闭当前脚本行；若它正在运行则立即停止。其它行和整组位置不变。 */
    fun onChipCloseClicked(scriptId: Long) {
        val service = AutoClickAccessibilityService.instance
        if (service?.isRunning == true && service.activeScriptId == scriptId) {
            service.stopTask(notify = true, returnToStart = false)
        }
        dismissedIds.add(scriptId)
        removeRow(scriptId)
        if (chips.isEmpty()) hideAll() else syncState()
    }

    private fun removeRow(scriptId: Long) {
        val chip = chips.remove(scriptId) ?: return
        (chip.row.parent as? LinearLayout)?.removeView(chip.row)
    }

    /** 按住浮窗组任意非按钮区域拖动，所有脚本行作为整体移动。 */
    private fun makeDraggable(
        view: LinearLayout,
        params: WindowManager.LayoutParams,
        wm: WindowManager
    ) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && (kotlin.math.abs(dx) > dp(view.context, 4) ||
                            kotlin.math.abs(dy) > dp(view.context, 4))) dragging = true
                    if (dragging) {
                        val (screenW, screenH) = ScreenSize.realSize(view.context)
                        params.x = (startX + dx.toInt())
                            .coerceIn(0, (screenW - view.width).coerceAtLeast(0))
                        params.y = (startY + dy.toInt())
                            .coerceIn(0, (screenH - view.height).coerceAtLeast(0))
                        try { wm.updateViewLayout(view, params) }
                        catch (e: Exception) { Log.w(TAG, "drag update failed", e) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }

    fun syncState() {
        mainHandler.post {
            val context = appContext ?: return@post
            val service = AutoClickAccessibilityService.instance
            val running = service?.isRunning == true
            val activeId = service?.activeScriptId ?: 0L
            val theme = Prefs.getThemeColor(context)
            chips.values.forEach { chip ->
                val active = running && activeId == chip.scriptId
                chip.playButton.setImageResource(
                    if (active) R.drawable.ic_stop_bold else R.drawable.ic_play
                )
                chip.playButton.setBackgroundResource(
                    if (active) R.drawable.overlay_stop_bg else R.drawable.icon_btn_bg
                )
                chip.playButton.setColorFilter(if (active) UiStyle.WHITE else theme)
                chip.playButton.contentDescription = if (active) "停止脚本" else "启动脚本"
            }
        }
    }

    fun ensureRunningChip(context: Context): Boolean {
        if (!isShowing) return false
        val activeId = AutoClickAccessibilityService.instance?.activeScriptId ?: 0L
        if (activeId == 0L || chips.containsKey(activeId)) return true
        val script = ScriptStore.findScript(context, activeId) ?: return false
        dismissedIds.remove(activeId)
        return addRow(context.applicationContext, script) != null
    }

    fun hideAll() {
        val root = container
        val wm = windowManager
        if (root != null && wm != null) {
            try { wm.removeView(root) } catch (_: Exception) {}
        }
        container = null
        chips.clear()
        notifyVisibilityChanged()
    }

    private fun notifyVisibilityChanged() {
        mainHandler.post { onVisibilityChanged?.invoke(isShowing) }
    }

    private fun toast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    private const val TAG = "ScriptOverlay"
}
