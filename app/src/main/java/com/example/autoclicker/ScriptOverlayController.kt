package com.example.autoclicker

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.MotionEvent
import android.util.Log
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 录制器「脚本小浮窗」（1.9.5）：录制器主启动按钮打开浮窗组时，
 * 为当前全部脚本各生成一个紧凑小浮窗（▶/■ 工作按钮 + 脚本名 + ×），
 * 多个小浮窗垂直紧挨叠在一起，位于屏幕左侧；主按钮不直接启动脚本。
 *
 * - 每个小浮窗的 ▶/■ 控制该脚本启停；× 关闭该脚本小浮窗（正在工作则同时停止）。
 * - 永远只有一个脚本工作：启动任一脚本前会先停掉当前任务，按钮图标与
 *   辅助功能服务实时运行状态同步（工作中为醒目红色停止方块，其余为 ▶）。
 * - 与连点器工具条互斥，不叠加两套悬浮层。
 * - 回放期间本浮窗即为可停止的停止入口，守护每秒确认它真实挂在屏幕上。
 */
object ScriptOverlayController {

    private val mainHandler = Handler(Looper.getMainLooper())

    private class Chip(
        val scriptId: Long,
        val view: LinearLayout,
        val params: WindowManager.LayoutParams,
        val playButton: ImageButton,
        val nameText: TextView,
        val rowHeightPx: Int,
        var userPositioned: Boolean = false
    )

    private class OverlayCreateException(message: String, cause: Throwable) :
        RuntimeException(message, cause)

    @Volatile
    private var lastError: String? = null

    /** 按启动顺序保存每个已启动脚本的小浮窗，同时用于统一叠放排布。 */
    private val chips = LinkedHashMap<Long, Chip>()
    private var windowManager: WindowManager? = null
    private var appContext: Context? = null

    val isShowing: Boolean
        get() = chips.values.any { it.view.isAttachedToWindow }

    /** 脚本浮窗整组显示/关闭时通知录制器页面同步启动按钮。 */
    var onVisibilityChanged: ((Boolean) -> Unit)? = null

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

    @Suppress("UNUSED_PARAMETER")
    private fun overlayParams(context: Context): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

    /**
     * 录制器主启动按钮：只打开脚本浮窗，不启动任何脚本。
     * 每次打开都把当前全部脚本同步到浮窗组，删除的脚本同步移除。
     */
    fun showAll(context: Context): Boolean {
        if (!RecorderController.ensurePermissions(context)) return false
        if (!canDrawOverlays(context)) {
            lastError = "悬浮窗权限不可用"
            toast(context, "$lastError，请重新授权")
            RecorderController.openOverlaySettings(context)
            return false
        }
        OverlayController.hideToolbarWindowsOnly()
        val stored = ScriptStore.loadScripts(context)
        if (stored.isEmpty()) {
            toast(context, "还没有脚本，请先新建并添加动作")
            return false
        }
        val storedIds = stored.map { it.id }.toSet()
        chips.keys.filter { it !in storedIds }.toList().forEach { removeChip(it) }
        val errors = mutableListOf<String>()
        stored.forEach { script ->
            val before = isShowing
            try {
                ensureChip(context, script)
                if (!isShowing && !before) errors.add(script.name)
            } catch (e: Exception) {
                errors.add(script.name)
                lastError = e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName
                Log.e(TAG, "create script overlay failed", e)
                AppLog.append("脚本浮窗创建失败：$lastError")
            }
        }
        relayout()
        syncState()
        notifyVisibilityChanged()
        if (errors.isNotEmpty()) {
            val detail = lastError?.let { "（$it）" }.orEmpty()
            toast(context, "脚本浮窗打开失败$detail，请检查悬浮窗权限后重试")
            return false
        }
        lastError = null
        return true
    }

    /** 录制器主启动按钮：关闭整组脚本浮窗；运行中的脚本先停止，避免失去停止入口。 */
    fun hideAllAndStop() {
        val service = AutoClickAccessibilityService.instance
        if (service?.isRunning == true && service.activeScriptId != 0L) {
            service.stopTask(notify = true, returnToStart = false)
        }
        hideAll()
    }

    /** 从脚本列表点 ▶：确保该脚本有小浮窗，然后启动它（自动停掉其它脚本）。 */
    fun launchScript(context: Context, script: RecordScript) {
        val service = AutoClickAccessibilityService.instance
        // 当前正在运行的正是该脚本：点一下直接停止（保留小浮窗，图标恢复 ▶），
        // 必须在 hideToolbar 之前判断——hideToolbar 会停掉正在跑的任务
        if (service?.isRunning == true && service.activeScriptId == script.id) {
            service.stopTask()
            syncState()
            return
        }
        if (!RecorderController.ensurePermissions(context)) return
        // 与连点器工具条互斥（连点器在跑时这里会一并停止）
        OverlayController.hideToolbar()
        try {
            ensureChip(context, script)
        } catch (e: Exception) {
            lastError = e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName
            Log.e(TAG, "launch script overlay failed", e)
            toast(context, "脚本浮窗打开失败（$lastError），请检查悬浮窗权限")
            return
        }
        if (service == null) {
            toast(context, "辅助功能服务未连接，请在系统设置中重新开启「任务自动点击器」")
            RecorderController.openAccessibilitySettings(context)
            return
        }
        service.startScript(script)
        syncState()
    }

    /** 小浮窗 ▶/■ 点击：当前脚本正在工作则停止，否则启动它。 */
    fun onChipPlayClicked(scriptId: Long) {
        val context = appContext ?: return
        val service = AutoClickAccessibilityService.instance
        if (service == null) {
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

    /** 小浮窗 × 点击：关闭该脚本小浮窗；若它正在工作则同时停止。 */
    fun onChipCloseClicked(scriptId: Long) {
        val service = AutoClickAccessibilityService.instance
        if (service?.isRunning == true && service.activeScriptId == scriptId) {
            // 关闭单个脚本窗必须立即停，不能进入“返回起始位置”阶段后仍保留运行态。
            service.stopTask(notify = true, returnToStart = false)
        }
        removeChip(scriptId)
        syncState()
    }

    private fun ensureChip(context: Context, script: RecordScript): Chip {
        val existing = chips[script.id]
        if (existing != null && existing.view.isAttachedToWindow) {
            existing.nameText.text = script.name
            return existing
        }
        if (existing != null) {
            try { windowManager?.removeView(existing.view) } catch (_: Exception) {}
            chips.remove(script.id)
        }
        val wm = ensureWindowManager(context)
        val app = appContext ?: context.applicationContext
        val iconSize = when (Prefs.getControlSize(app)) { 0 -> 30; 2 -> 44; else -> 36 }

        val play = UiStyle.iconButton(
            app, R.drawable.ic_play, "启动/停止脚本", UiStyle.PRIMARY_DARK,
            sizeDp = iconSize, iconPaddingDp = iconSize / 4
        )
        val name = TextView(app).apply {
            text = script.name
            textSize = 13f
            setTextColor(UiStyle.TEXT_PRIMARY)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                dp(app, 96), LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(app, 2), 0, dp(app, 4), 0)
        }
        val close = UiStyle.iconButton(
            app, R.drawable.ic_close, "关闭该脚本浮窗", UiStyle.ICON_TINT,
            sizeDp = iconSize, iconPaddingDp = iconSize / 4
        )
        val row = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(dp(app, 4), dp(app, 2), dp(app, 2), dp(app, 2))
            setBackgroundResource(R.drawable.overlay_panel_bg)
            contentDescription = "${script.name}脚本浮窗，按住标题可拖动"
            elevation = dp(app, 6).toFloat()
            addView(play)
            addView(name)
            addView(close)
        }
        val params = overlayParams(app)
        val chip = Chip(script.id, row, params, play, name, dp(app, iconSize + 6))
        play.setOnClickListener { onChipPlayClicked(script.id) }
        close.setOnClickListener { onChipCloseClicked(script.id) }
        makeDraggable(chip, wm)
        val serviceContext = AutoClickAccessibilityService.instance
        val attempts = listOf(wm) + listOfNotNull(
            serviceContext?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        ).distinctBy { it === wm }
        var failure: Throwable? = null
        for (manager in attempts) {
            try {
                manager.addView(row, params)
                chips[script.id] = chip
                relayout()
                notifyVisibilityChanged()
                return chip
            } catch (e: Exception) {
                failure = e
                // 某些厂商只允许由辅助功能服务创建应用悬浮窗，
                // 第一次失败后用服务上下文再试一次，不静默吞掉最终异常。
                if (manager === attempts.last()) break
            }
        }
        val cause = failure ?: IllegalStateException("没有可用的 WindowManager")
        throw OverlayCreateException("添加脚本浮窗失败", cause)
    }

    /** 按住浮窗的空白/标题区域拖动；子按钮消费自己的触摸，不会误触拖动。 */
    private fun makeDraggable(chip: Chip, wm: WindowManager) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        chip.view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = chip.params.x
                    startY = chip.params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && (kotlin.math.abs(dx) > dp(chip.view.context, 4) ||
                            kotlin.math.abs(dy) > dp(chip.view.context, 4))) {
                        dragging = true
                    }
                    if (dragging) {
                        val (screenW, screenH) = ScreenSize.realSize(chip.view.context)
                        val maxX = (screenW - chip.view.width).coerceAtLeast(0)
                        val maxY = (screenH - chip.view.height).coerceAtLeast(0)
                        chip.params.x = (startX + dx.toInt()).coerceIn(0, maxX)
                        chip.params.y = (startY + dy.toInt()).coerceIn(0, maxY)
                        chip.userPositioned = true
                        try { wm.updateViewLayout(chip.view, chip.params) }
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

    /** 把所有脚本小浮窗垂直紧挨叠放在屏幕左侧，保证「在一起」。 */
    private fun relayout() {
        val wm = windowManager ?: return
        val context = appContext ?: return
        var y = dp(context, 140)
        val gap = dp(context, 4)
        chips.keys.filter { id -> chips[id]?.view?.isAttachedToWindow != true }.toList()
            .forEach { chips.remove(it) }
        chips.values.forEach { chip ->
            if (!chip.userPositioned) {
                chip.params.x = dp(context, 6)
                chip.params.y = y
                try { wm.updateViewLayout(chip.view, chip.params) } catch (_: Exception) {}
            }
            y += chip.rowHeightPx + gap
        }
        notifyVisibilityChanged()
    }

    private fun removeChip(scriptId: Long) {
        val chip = chips.remove(scriptId) ?: return
        try { windowManager?.removeView(chip.view) } catch (_: Exception) {}
        relayout()
    }

    /** 按服务实时运行状态同步每个小浮窗的 ▶/■ 图标，只让当前脚本显示停止样式。 */
    fun syncState() {
        mainHandler.post {
            val context = appContext ?: return@post
            val service = AutoClickAccessibilityService.instance
            val running = service?.isRunning == true
            val activeId = service?.activeScriptId ?: 0L
            val theme = Prefs.getThemeColor(context)
            chips.values.forEach { chip ->
                val isActive = running && activeId == chip.scriptId
                chip.playButton.setImageResource(
                    if (isActive) R.drawable.ic_stop_bold else R.drawable.ic_play
                )
                chip.playButton.setBackgroundResource(
                    if (isActive) R.drawable.overlay_stop_bg else R.drawable.icon_btn_bg
                )
                chip.playButton.setColorFilter(if (isActive) UiStyle.WHITE else theme)
                chip.playButton.contentDescription = if (isActive) "停止脚本" else "启动脚本"
            }
        }
    }

    /** 运行期守护：确认当前正在工作的脚本小浮窗真实挂着，必要时重建整组。 */
    fun ensureRunningChip(context: Context): Boolean {
        val activeId = AutoClickAccessibilityService.instance?.activeScriptId ?: 0L
        if (activeId == 0L) return isShowing
        if (chips[activeId]?.view?.isAttachedToWindow == true) return true
        // 正在工作的窗口丢失时优先重建它；其它窗口正常不能代替停止入口。
        try {
            ScriptStore.findScript(context, activeId)?.let { ensureChip(context, it) }
        } catch (e: Exception) {
            lastError = e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName
            Log.e(TAG, "restore active script overlay failed", e)
        }
        if (chips[activeId]?.view?.isAttachedToWindow == true) return true
        val known = chips.keys.toList()
        hideAll()
        known.forEach { id ->
            try {
                ScriptStore.findScript(context, id)?.let { ensureChip(context, it) }
            } catch (e: Exception) {
                lastError = e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName
                Log.e(TAG, "restore script overlay failed", e)
            }
        }
        val ok = chips.values.any { it.view.isAttachedToWindow }
        if (ok) syncState()
        return ok
    }

    /** 移除所有脚本小浮窗（显示连点器工具条时调用），不停止任务。 */
    fun hideAll() {
        val wm = windowManager
        chips.values.forEach { chip ->
            try { wm?.removeView(chip.view) } catch (_: Exception) {}
        }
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
