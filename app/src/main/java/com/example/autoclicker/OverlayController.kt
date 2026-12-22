package com.example.autoclicker

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 悬浮层管理（1.2 起按常见点击器的交互结构）：
 * 1. 左侧竖排半透明工具条：开始/停止、+ 添加点位、− 删除点位、齿轮设置、
 *    显示/隐藏标记、移动（拖动工具条）、× 关闭（直接关闭浮窗并停止连点器）。
 * 2. 编号十字准星标记：每个步骤一个，可拖动到目标位置，松手保存坐标；
 *    任务运行期间标记变为不可触摸，避免挡住自动点击手势。
 *    长按准星弹出悬浮菜单，可隐藏/恢复/删除单个点位（1.7.5 新增），
 *    已隐藏点位显示为灰色虚线准星、执行时跳过，全部在悬浮窗操作。
 * 均用 TYPE_APPLICATION_OVERLAY（minSdk 26 起可用），需要悬浮窗权限。
 */
object OverlayController {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var appContext: Context? = null

    private val markerViews = mutableListOf<CrosshairView>()
    private val markerParams = mutableListOf<WindowManager.LayoutParams>()

    private var toolbarView: LinearLayout? = null
    private var toolbarParams: WindowManager.LayoutParams? = null
    private var playButton: ImageButton? = null
    private var hideButton: ImageButton? = null

    @Volatile
    private var toolbarVisible = false
    private var publishedRunning = false

    /**
     * 本控制器加到 WindowManager 的所有窗口（工具条/菜单/准星）。
     * 显示前无条件逐一移除，杜绝反复点「启动连点器」叠加多个浮窗（1.8.9）。
     */
    private val ownedWindows = mutableListOf<View>()

    /** 长按准星弹出的单点位菜单（隐藏/恢复/删除），同一时刻只显示一个。 */
    private var stepMenuView: LinearLayout? = null

    /** 工具条显示/隐藏变化时回调（主界面同步「启动/关闭」按钮）。 */
    var onToolbarVisibilityChanged: ((Boolean) -> Unit)? = null

    /** 连点器任务开始/停止变化时回调（主界面同步「停止」按钮）。 */
    var onTaskRunningChanged: ((Boolean) -> Unit)? = null

    /**
     * 工具条是否「真正挂在屏幕上」。不能用 toolbarView != null 判断：
     * 系统回收悬浮窗或权限被收回后，View 引用仍在但已脱离 WindowManager，
     * 看起来有浮窗实际点不到，任务却还在跑（1.8.6 修复）。
     */
    val isToolbarShowing: Boolean
        get() = toolbarVisible

    // 兼容旧调用名
    val isControlShowing: Boolean
        get() = isToolbarShowing

    private fun clearToolbarRefs() {
        toolbarView = null
        toolbarParams = null
        playButton = null
        hideButton = null
    }

    /** 登记由本控制器添加的每个悬浮窗口，重建/关闭时统一移除。 */
    private fun registerWindow(view: View) {
        ownedWindows.removeAll { it === view || !it.isAttachedToWindow }
        ownedWindows.add(view)
    }

    /**
     * 无条件移除本控制器所有已挂载悬浮窗口（工具条、单点位菜单、准星），
     * 并清空引用。只清窗口，不停止服务任务——供「显示前先清干净」使用，
     * 保证屏幕上连点器工具条永远只有一个（1.8.9）。
     */
    private fun removeAllWindows() {
        toolbarVisible = false
        val wm = windowManager
        // 工具条显式移除，不能只依赖 ownedWindows：旧窗口残留时也必须彻底关闭。
        toolbarView?.let { view ->
            try { wm?.removeView(view) } catch (_: Exception) {}
        }
        stepMenuView?.let { view ->
            stepMenuView = null
            try { wm?.removeView(view) } catch (_: Exception) {}
        }
        if (wm != null) {
            clearMarkers(wm)
        } else {
            markerViews.clear()
            markerParams.clear()
        }
        ownedWindows.forEach { view ->
            try { wm?.removeView(view) } catch (_: Exception) {}
        }
        ownedWindows.clear()
        clearToolbarRefs()
    }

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

    // ---------- 编号十字准星标记 ----------

    /**
     * 按当前保存的步骤刷新标记。开关关闭或无权限时只清除、不显示，不抛异常。
     * 标记可拖动；任务运行中改为不可触摸（手势穿透到目标应用）。
     */
    fun refreshMarkers(context: Context) {
        val wm = ensureWindowManager(context)
        dismissStepMenu()
        clearMarkers(wm)
        // 隐藏/无权限时也要同步眼睛按钮状态（主界面开关拨动后立即对齐）
        syncHideButton()
        if (!Prefs.getShowClickerMarkers(context)) return
        if (!canDrawOverlays(context)) return

        val app = appContext ?: context.applicationContext
        val steps = Prefs.loadConfig(context).steps
        // 准星大小按自定义 UI（小36/正常44/大54dp）
        val size = dp(app, when (Prefs.getMarkerSize(app)) { 0 -> 36; 2 -> 54; else -> 44 })
        val running = AutoClickAccessibilityService.instance?.isRunning == true
        steps.forEachIndexed { index, step ->
            val marker = CrosshairView(app, index + 1, step.enabled, step.type)
            val params = overlayParams(size, size, touchable = !running).apply {
                x = step.x - size / 2
                y = step.y - size / 2
            }
            marker.setOnTouchListener(MarkerDragListener(wm, marker, params, index))
            try {
                wm.addView(marker, params)
                registerWindow(marker)
                markerViews.add(marker)
                markerParams.add(params)
            } catch (_: Exception) {
                // 权限被收回等情况下静默跳过，标记不是关键路径
            }
        }
        syncHideButton()
    }

    fun hideMarkers() {
        dismissStepMenu()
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
        markerParams.clear()
    }

    /** 运行/停止切换标记可触摸状态：运行时不可触摸，暂停后可拖动。 */
    private fun setMarkersTouchable(touchable: Boolean) {
        val wm = windowManager ?: return
        markerViews.forEachIndexed { i, view ->
            val params = markerParams.getOrNull(i) ?: return@forEachIndexed
            params.flags = markerFlags(touchable)
            try {
                wm.updateViewLayout(view, params)
            } catch (_: Exception) {
                // 窗口已被移除时忽略
            }
        }
    }

    private fun markerFlags(touchable: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        if (!touchable) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return flags
    }

    private fun overlayParams(
        width: Int,
        height: Int,
        touchable: Boolean = true
    ): WindowManager.LayoutParams = WindowManager.LayoutParams(
        width,
        height,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        markerFlags(touchable),
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
    }

    // ---------- 竖排悬浮工具条 ----------

    /** 显示工具条并刷新标记。无权限或添加失败返回 false，调用方负责提示。 */
    fun showToolbar(context: Context): Boolean =
        showToolbar(context, stopRecorderPlayback = true)

    /**
     * 运行期守护用：只在工具条确实不在时重建，且不去停止录制器回放，
     * 避免自愈连点器浮窗时把当前连点器任务自己停掉。
     */
    fun ensureToolbar(context: Context): Boolean {
        // 已真实挂载时零开销返回，避免每秒重建准星打断拖动。
        // 不能用纯逻辑可见标志判断：窗口被系统回收时仍需自动重建。
        if (toolbarVisible && toolbarView?.isAttachedToWindow == true) return true
        return showToolbar(context, stopRecorderPlayback = false)
    }

    private fun showToolbar(context: Context, stopRecorderPlayback: Boolean): Boolean {
        // 与录制悬浮窗、脚本小浮窗互斥，避免两套标记/窗口互相干扰（1.9.0）
        if (stopRecorderPlayback && RecorderController.isPanelShowing) {
            RecorderController.hidePanel()
        }
        ScriptOverlayController.hideAll()
        // 单浮窗保证（1.8.9）：显示前无条件移除本控制器所有旧窗口/陈旧引用，
        // 再创建唯一一个工具条。这样无论点击多少次「启动连点器」，屏幕上
        // 都只会有一个连点器工具条，不会出现多个浮窗叠加。
        removeAllWindows()
        if (!canDrawOverlays(context)) return false
        val wm = ensureWindowManager(context)
        val app = appContext ?: context.applicationContext

        val bar = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(app, 4), dp(app, 8), dp(app, 4), dp(app, 8))
            setBackgroundResource(R.drawable.overlay_panel_bg)
            elevation = dp(app, 6).toFloat()
        }

        val params = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ).apply {
            x = dp(app, 6)
            y = dp(app, 180)
        }

        val btnSize = when (Prefs.getControlSize(app)) { 0 -> 36; 2 -> 52; else -> 44 }
        fun toolButton(iconRes: Int, desc: String): ImageButton =
            UiStyle.iconButton(app, iconRes, desc, sizeDp = btnSize,
                iconPaddingDp = btnSize / 4)

        val play = toolButton(R.drawable.ic_play, "开始连点器")
        val add = toolButton(R.drawable.ic_plus, "添加功能（点击/滑动/双击/长按/按键）")
        // 皮肤主题色同时作用于加号按钮，切换皮肤一眼可见
        add.setColorFilter(Prefs.getThemeColor(app))
        val remove = toolButton(R.drawable.ic_minus, "删除点位")
        val gear = toolButton(R.drawable.ic_settings, "设置")
        val hide = toolButton(R.drawable.ic_eye, "显示/隐藏标记")
        val move = toolButton(R.drawable.ic_drag, "移动工具条")
        val close = toolButton(R.drawable.ic_close, "关闭悬浮窗")

        play.setOnClickListener { playFromButton() }
        add.setOnClickListener { showAddMenu() }
        remove.setOnClickListener { onRemovePointClicked() }
        gear.setOnClickListener { onGearClicked() }
        hide.setOnClickListener { onHideClicked() }
        close.setOnClickListener { closeFromButton() }
        move.setOnTouchListener(DragListener(wm, bar, params))

        bar.addView(play)
        bar.addView(add)
        bar.addView(remove)
        bar.addView(gear)
        bar.addView(hide)
        bar.addView(move)
        bar.addView(close)

        return try {
            wm.addView(bar, params)
            registerWindow(bar)
            toolbarView = bar
            toolbarParams = params
            toolbarVisible = true
            playButton = play
            hideButton = hide
            // 工具条刚挂载就按服务真实运行状态对齐首按钮：
            // 任务在跑时立即显示红色停止按钮，避免新窗口落成播放图标（1.8.9）
            syncPlayButton()
            // 首次启动且还没有点位时，自动在屏幕中部放一个默认标，
            // 保证浮窗出现后默认有一个准星（1.9.0，与视频一致）
            ensureDefaultStep(app)
            refreshMarkers(app)
            onToolbarVisibilityChanged?.invoke(true)
            true
        } catch (_: Exception) {
            toolbarVisible = false
            clearToolbarRefs()
            false
        }
    }

    /**
     * 自定义 UI 改动即时生效（1.7.7）：工具条已显示时原地重建
     * （保留拖动位置），控件大小/准星大小/皮肤立刻可见，不用重启连点器。
     */
    fun applyCustomUi(context: Context) {
        val wasRunning = AutoClickAccessibilityService.instance?.isRunning == true
        if (!isToolbarShowing) {
            refreshMarkers(context)
            return
        }
        val oldX = toolbarParams?.x
        val oldY = toolbarParams?.y
        try {
            windowManager?.removeView(toolbarView)
        } catch (_: Exception) {
        }
        clearToolbarRefs()
        val rebuilt = showToolbar(context)
        if (rebuilt && oldX != null && oldY != null) {
            toolbarParams?.let { params ->
                params.x = oldX
                params.y = oldY
                try {
                    windowManager?.updateViewLayout(toolbarView, params)
                } catch (_: Exception) {
                }
            }
        }
        // 原地重建失败时不能留下「浮窗没了、连点器还在跑」，直接停任务
        if (!rebuilt && wasRunning) {
            AutoClickAccessibilityService.instance?.stopTask(notify = true)
            toast(context, "悬浮窗重建失败，已停止连点器")
        }
    }

    /**
     * 工具条 × 关闭（1.9.0）：× 始终是「关闭悬浮窗」，不会变成删除点位按钮
     * （删除点位是工具条第 3 个「−」按钮）。点 × 直接关闭浮窗并停止连点器，
     * 主界面按钮随之从「关闭」变回「启动」（与演示视频一致）。
     */
    private fun requestHideToolbar() {
        hideToolbar()
    }

    /** 关闭工具条并一并隐藏标记；若连点器仍在运行则同时停止，绝不留「浮窗没了、任务还在跑」。 */
    fun hideToolbar() {
        AutoClickAccessibilityService.instance?.let { service ->
            if (service.isRunning) service.stopTask(notify = true)
        }
        hideToolbarWindowsOnly()
    }

    /**
     * 仅移除连点器工具条窗口，不停止任何服务任务。
     * 供「切换到脚本回放」等场景清理工具条使用：此时服务可能刚把 running
     * 置 true 再切换浮窗，若走 hideToolbar 会反向停掉刚启动的任务。
     */
    fun hideToolbarWindowsOnly() {
        removeAllWindows()
        onToolbarVisibilityChanged?.invoke(false)
    }

    /** 首次启动且当前没有点位时，放一个默认点击标（1.9.0）。 */
    private fun ensureDefaultStep(context: Context) {
        val config = Prefs.loadConfig(context)
        if (config.steps.isNotEmpty()) return
        val (screenWidth, screenHeight) = ScreenSize.realSize(context)
        val step = ClickStep(x = screenWidth / 2, y = screenHeight / 2)
        Prefs.saveSteps(context, listOf(step))
    }

    // 兼容旧调用名
    fun showControl(context: Context): Boolean = showToolbar(context)
    fun hideControl() = hideToolbar()

    private fun onPlayClicked() {
        val context = appContext ?: return
        val service = AutoClickAccessibilityService.instance
        if (service == null) {
            toast(context, "辅助功能服务未运行，请在系统设置中开启「任务自动点击器」")
            RecorderController.openAccessibilitySettings(context)
            return
        }
        if (service.isRunning) {
            service.stopTask()
            return
        }
        val config = Prefs.loadConfig(context)
        if (config.steps.isEmpty()) {
            toast(context, "没有点位，先点加号添加一个")
            return
        }
        if (config.steps.none { it.enabled }) {
            toast(context, "所有点位都已隐藏，长按准星可恢复显示")
            return
        }
        dismissStepMenu()
        service.startTask(config)
    }

    /** ＋加功能菜单（1.7.6）：选类型后在屏幕中央生成对应准星。 */
    private fun showAddMenu() {
        val context = appContext ?: return
        val wm = ensureWindowManager(context)
        dismissStepMenu()
        val menu = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 6), dp(context, 6), dp(context, 6), dp(context, 6))
            setBackgroundResource(R.drawable.overlay_panel_bg)
            elevation = dp(context, 6).toFloat()
        }
        StepType.values().forEach { type ->
            menu.addView(TextView(context).apply {
                text = type.label
                textSize = 15f
                setTextColor(UiStyle.TEXT_PRIMARY)
                gravity = Gravity.CENTER
                setPadding(dp(context, 22), dp(context, 9), dp(context, 22), dp(context, 9))
                isClickable = true
                setOnClickListener { onAddPointClicked(type) }
            })
        }
        menu.addView(TextView(context).apply {
            text = "取消"; textSize = 15f; setTextColor(UiStyle.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(dp(context, 22), dp(context, 9), dp(context, 22), dp(context, 9))
            isClickable = true
            setOnClickListener { dismissStepMenu() }
        })
        val params = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ).apply { x = dp(context, 58); y = dp(context, 160) }
        try {
            wm.addView(menu, params)
            registerWindow(menu)
            stepMenuView = menu
        } catch (_: Exception) {}
    }

    private fun onAddPointClicked(type: StepType = StepType.CLICK) {
        val context = appContext ?: return
        dismissStepMenu()
        val config = Prefs.loadConfig(context)
        val (screenWidth, screenHeight) = ScreenSize.realSize(context)
        val offset = (config.steps.size % 6) * dp(context, 36)
        val cx = (screenWidth / 2 + offset).coerceIn(0, screenWidth - 1)
        val cy = (screenHeight / 2 + offset).coerceIn(0, screenHeight - 1)
        val step = ClickStep(
            x = cx, y = cy, type = type,
            x2 = if (type == StepType.SWIPE) cx else -1,
            y2 = if (type == StepType.SWIPE) (cy - screenHeight / 4).coerceAtLeast(0) else -1
        )
        val steps = config.steps + step
        Prefs.saveSteps(context, steps)
        refreshMarkers(context)
        toast(context, "已添加${type.label} ${steps.size}，拖动准星到目标位置" +
            if (type == StepType.SWIPE) "（默认向上滑，终点随准星一起移动）" else "")
    }

    private fun onRemovePointClicked() {
        val context = appContext ?: return
        val config = Prefs.loadConfig(context)
        if (config.steps.isEmpty()) {
            toast(context, "没有可删除的点位")
            return
        }
        val steps = config.steps.dropLast(1)
        Prefs.saveSteps(context, steps)
        refreshMarkers(context)
        toast(context, "已删除最后一个点位，剩余 ${steps.size} 个")
    }

    private fun onGearClicked() {
        val context = appContext ?: return
        try {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            toast(context, "无法打开主界面，请回应用内点「设置」")
        }
    }

    private fun onHideClicked() {
        val context = appContext ?: return
        val show = !Prefs.getShowClickerMarkers(context)
        Prefs.saveShowClickerMarkers(context, show)
        refreshMarkers(context)
        toast(context, if (show) "已显示连点器点位" else "已隐藏连点器点位")
    }

    // ---------- 单点位悬浮菜单（长按准星） ----------

    /**
     * 长按准星弹出菜单：隐藏/恢复、删除单个点位，全部在悬浮窗操作。
     * 菜单贴在准星旁并钳制在屏幕内；点任一按钮或刷新标记时关闭。
     */
    private fun showStepMenu(index: Int, anchorX: Int, anchorY: Int) {
        val context = appContext ?: return
        if (AutoClickAccessibilityService.instance?.isRunning == true) return
        val config = Prefs.loadConfig(context)
        val step = config.steps.getOrNull(index) ?: return
        val wm = ensureWindowManager(context)
        dismissStepMenu()

        val menu = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 6), dp(context, 6), dp(context, 6), dp(context, 6))
            setBackgroundResource(R.drawable.overlay_panel_bg)
            elevation = dp(context, 6).toFloat()
        }
        fun menuItem(text: String, color: Int, action: () -> Unit): TextView =
            TextView(context).apply {
                this.text = text
                textSize = 15f
                setTextColor(color)
                gravity = Gravity.CENTER
                setPadding(dp(context, 18), dp(context, 10), dp(context, 18), dp(context, 10))
                isClickable = true
                setOnClickListener { action() }
            }

        menu.addView(
            menuItem("点位 ${index + 1}${if (step.enabled) "" else "（已隐藏）"}",
                UiStyle.TEXT_SECONDARY) { }
        )
        menu.addView(
            menuItem(
                if (step.enabled) "隐藏此点位" else "恢复显示",
                UiStyle.TEXT_PRIMARY
            ) { onToggleStepClicked(index) }
        )
        menu.addView(
            menuItem("类型：${step.type.label}（点按切换）", UiStyle.TEXT_PRIMARY) {
                onCycleStepTypeClicked(index)
            }
        )
        menu.addView(
            menuItem("删除此点位", UiStyle.DANGER) { onDeleteStepClicked(index) }
        )
        menu.addView(
            menuItem("取消", UiStyle.TEXT_SECONDARY) { dismissStepMenu() }
        )

        val (screenWidth, screenHeight) = ScreenSize.realSize(context)
        val params = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ).apply {
            // 菜单约 150×190dp，贴准星右下并钳制在屏幕内
            x = anchorX.coerceIn(0, (screenWidth - dp(context, 160)).coerceAtLeast(0))
            y = anchorY.coerceIn(0, (screenHeight - dp(context, 200)).coerceAtLeast(0))
        }
        try {
            wm.addView(menu, params)
            registerWindow(menu)
            stepMenuView = menu
        } catch (_: Exception) {
            // 权限被收回等情况下静默跳过
        }
    }

    private fun dismissStepMenu() {
        val view = stepMenuView ?: return
        stepMenuView = null
        try {
            windowManager?.removeView(view)
        } catch (_: Exception) {
            // 已被系统移除时忽略
        }
    }

    /** 隐藏/恢复单个点位：隐藏后保留点位、执行时跳过，状态持久化。 */
    private fun onToggleStepClicked(index: Int) {
        val context = appContext ?: return
        val config = Prefs.loadConfig(context)
        val step = config.steps.getOrNull(index) ?: return
        val steps = config.steps.toMutableList()
        steps[index] = step.copy(enabled = !step.enabled)
        Prefs.saveSteps(context, steps)
        refreshMarkers(context)
        toast(
            context,
            if (step.enabled) {
                "点位 ${index + 1} 已隐藏，执行时跳过（长按准星可恢复）"
            } else {
                "点位 ${index + 1} 已恢复显示"
            }
        )
    }

    /** 长按菜单里循环切换点位类型。 */
    private fun onCycleStepTypeClicked(index: Int) {
        val context = appContext ?: return
        val config = Prefs.loadConfig(context)
        val step = config.steps.getOrNull(index) ?: return
        val next = StepType.values()[(step.type.ordinal + 1) % StepType.values().size]
        val (_, screenHeight) = ScreenSize.realSize(context)
        val steps = config.steps.toMutableList()
        steps[index] = step.copy(
            type = next,
            x2 = if (next == StepType.SWIPE && step.x2 < 0) step.x else step.x2,
            y2 = if (next == StepType.SWIPE && step.y2 < 0)
                (step.y - screenHeight / 4).coerceAtLeast(0) else step.y2
        )
        Prefs.saveSteps(context, steps)
        refreshMarkers(context)
        toast(context, "点位 ${index + 1} 已切换为${next.label}")
    }

    /** 删除单个点位，其余点位编号自动顺延。 */
    private fun onDeleteStepClicked(index: Int) {
        val context = appContext ?: return
        val config = Prefs.loadConfig(context)
        if (index !in config.steps.indices) return
        val steps = config.steps.toMutableList().apply { removeAt(index) }
        Prefs.saveSteps(context, steps)
        refreshMarkers(context)
        toast(context, "已删除点位 ${index + 1}，剩余 ${steps.size} 个")
    }

    /** 任务状态变化时由辅助功能服务调用，同步播放/停止按钮和标记可触摸状态。 */
    @Suppress("UNUSED_PARAMETER")
    fun updateTaskStatus(message: String?, running: Boolean) {
        mainHandler.post {
            // 一律以服务实时运行状态为准，避免过期/乱序回调把首按钮改回播放图标（1.8.9）
            val actual = AutoClickAccessibilityService.instance?.isRunning == true
            if (actual) dismissStepMenu()
            applyPlayState(actual)
            setMarkersTouchable(!actual)
        }
        // 时钟浮窗运行时同样不可触摸，避免吃掉注入手势
        ClockOverlayController.onTaskRunningChanged()
    }

    /**
     * 运行期守护每秒调用（1.8.8）：强制按服务实时运行状态对齐首按钮样式，
     * 避免异步 post 丢失/顺序错乱导致「任务在跑但图标还是开始」。
     */
    fun syncPlayState() {
        applyPlayState(AutoClickAccessibilityService.instance?.isRunning == true)
    }

    private fun syncPlayButton() {
        applyPlayState(AutoClickAccessibilityService.instance?.isRunning == true)
        syncHideButton()
    }

    /**
     * 连点器运行时把工具条首个按钮变成醒目的红色「停止」按钮
     * （红色实心圆底 + 白色方块），停止时恢复为「开始」按钮（主题色播放三角）；
     * 点击行为见 onPlayClicked。
     */
    private fun applyPlayState(running: Boolean) {
        val play = playButton ?: return
        val theme = appContext?.let { Prefs.getThemeColor(it) } ?: UiStyle.PRIMARY_DARK
        // 真机验证 ImageButton 可点击；图标、背景、着色三项一起切换并强制重绘。
        play.setImageResource(if (running) R.drawable.ic_stop_bold else R.drawable.ic_play)
        play.setBackgroundResource(
            if (running) R.drawable.overlay_stop_bg else R.drawable.icon_btn_bg
        )
        play.setColorFilter(if (running) UiStyle.WHITE else theme)
        play.contentDescription = if (running) "停止连点器" else "开始连点器"
        play.isSelected = running
        play.refreshDrawableState()
        play.invalidate()
        if (publishedRunning != running) {
            publishedRunning = running
            onTaskRunningChanged?.invoke(running)
        }
    }

    /** 普通 ImageButton 的直接动作入口，与眼睛按钮使用同一套系统点击路径。 */
    fun playFromButton() {
        AppLog.append("浮窗动作：服务运行状态=${AutoClickAccessibilityService.instance?.isRunning}")
        onPlayClicked()
    }

    fun closeFromButton() {
        AppLog.append("浮窗动作：关闭前服务运行状态=${AutoClickAccessibilityService.instance?.isRunning}")
        requestHideToolbar()
        AppLog.append("浮窗动作：关闭完成，工具条显示=${isToolbarShowing}")
    }

    private fun syncHideButton() {
        val context = appContext ?: return
        val showing = Prefs.getShowClickerMarkers(context)
        // 不只改透明度：直接换成带斜线的“隐藏眼睛”，状态一眼可辨。
        hideButton?.setImageResource(
            if (showing) R.drawable.ic_eye else R.drawable.ic_eye_off
        )
        hideButton?.setColorFilter(
            if (showing) UiStyle.ICON_TINT else UiStyle.DANGER
        )
        hideButton?.alpha = 1f
        hideButton?.contentDescription =
            if (showing) "隐藏连点器点位" else "显示连点器点位"
        hideButton?.invalidate()
    }

    private fun toast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    /**
     * 编号十字准星：圆圈 + 十字线 + 中央编号，中心即点击坐标。
     * 已隐藏点位（enabled = false）画成灰色虚线 + 斜线，执行时跳过，
     * 但标记保留以便长按恢复/删除。
     */
    private class CrosshairView(
        context: Context,
        private val number: Int,
        private val enabled: Boolean = true,
        private val type: StepType = StepType.CLICK
    ) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
            color = if (enabled) Prefs.getThemeColor(context) else UiStyle.TEXT_SECONDARY
            if (!enabled) {
                pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
            }
        }
        private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE6FFFFFF.toInt()
        }
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f * context.resources.displayMetrics.density
            color = 0xCCFFFFFF.toInt()
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (enabled) UiStyle.TEXT_PRIMARY else UiStyle.TEXT_SECONDARY
            textAlign = Paint.Align.CENTER
            textSize = 12f * context.resources.displayMetrics.density
            isFakeBoldText = true
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            // 编号字号随准星大小缩放，小/大档区别更明显
            textPaint.textSize = minOf(w, h) * 0.27f
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            // 绘制内缩一圈：视觉准星更小，窗口触摸区保持可拖动
            val radius = minOf(width, height) / 2f - ringPaint.strokeWidth -
                5f * resources.displayMetrics.density
            // 白色描边垫底 + 白色中心盘，绿圈十字在亮/暗背景上都看得清
            canvas.drawCircle(cx, cy, radius, haloPaint)
            canvas.drawCircle(cx, cy, tickRadius(radius), centerPaint)
            canvas.drawCircle(cx, cy, radius, ringPaint)
            val tick = tickRadius(radius)
            canvas.drawLine(cx - radius, cy, cx - tick, cy, ringPaint)
            canvas.drawLine(cx + tick, cy, cx + radius, cy, ringPaint)
            canvas.drawLine(cx, cy - radius, cx, cy - tick, ringPaint)
            canvas.drawLine(cx, cy + tick, cx, cy + radius, ringPaint)
            val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
            val label = when (type) {
                StepType.CLICK -> number.toString()
                StepType.SWIPE -> "${number}↗"
                StepType.DOUBLE -> "${number}×2"
                StepType.LONG -> "${number}长"
                StepType.LONG10 -> "${number}10"
                StepType.HOME -> "${number}⌂"
                StepType.BACK -> "${number}←"
                StepType.NOTIFICATIONS -> "${number}↓"
            }
            canvas.drawText(label, cx, baseline, textPaint)
            if (!enabled) {
                // 已隐藏：加一条斜线，与正常点位一眼区分
                val offset = radius * 0.72f
                canvas.drawLine(cx - offset, cy + offset, cx + offset, cy - offset, ringPaint)
            }
        }

        private fun tickRadius(radius: Float): Float = radius * 0.45f
    }

    /**
     * 准星拖动：移动窗口，松手把中心坐标写回步骤并保存（保留隐藏状态）。
     * 原地长按（约 0.5 秒、移动不超过阈值）弹出单点位菜单隐藏/删除；
     * 一旦拖动就取消长按，拖动与长按互不干扰。
     */
    private class MarkerDragListener(
        private val wm: WindowManager,
        private val view: View,
        private val params: WindowManager.LayoutParams,
        private val index: Int
    ) : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var longPressed = false

        private val longPressRunnable = Runnable {
            longPressed = true
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            showStepMenu(index, params.x + view.width / 2, params.y + view.height / 2)
        }

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    longPressed = false
                    mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val slop = LONG_PRESS_SLOP_DP * view.resources.displayMetrics.density
                    if (abs(event.rawX - downRawX) > slop ||
                        abs(event.rawY - downRawY) > slop
                    ) {
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (longPressed) return true
                    val (screenWidth, screenHeight) =
                        ScreenSize.realSize(view.context)
                    params.x = (startX + (event.rawX - downRawX).roundToInt())
                        .coerceIn(-view.width / 2, screenWidth - view.width / 2)
                    params.y = (startY + (event.rawY - downRawY).roundToInt())
                        .coerceIn(-view.height / 2, screenHeight - view.height / 2)
                    try {
                        wm.updateViewLayout(view, params)
                    } catch (_: Exception) {
                        // 窗口已被移除时忽略
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!longPressed &&
                        (abs(event.rawX - downRawX) > 2 || abs(event.rawY - downRawY) > 2)
                    ) {
                        savePosition()
                    }
                    return true
                }
            }
            return false
        }

        private fun savePosition() {
            val context = appContext ?: return
            val config = Prefs.loadConfig(context)
            if (index !in config.steps.indices) return
            val steps = config.steps.toMutableList()
            val old = steps[index]
            val newX = params.x + view.width / 2
            val newY = params.y + view.height / 2
            steps[index] = old.copy(
                x = newX, y = newY,
                x2 = if (old.x2 >= 0) old.x2 + (newX - old.x) else old.x2,
                y2 = if (old.y2 >= 0) old.y2 + (newY - old.y) else old.y2
            )
            Prefs.saveSteps(context, steps)
        }
    }

    private const val LONG_PRESS_MS = 500L
    private const val LONG_PRESS_SLOP_DP = 12f

    /** 工具条拖动（按住移动图标）。 */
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
            }
            return false
        }
    }
}
