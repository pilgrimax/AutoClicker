package com.example.autoclicker

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Button
import android.widget.Toast
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 录制器悬浮层（1.3 起，交互结构参考常见录制器）：
 * 1. 录制悬浮窗：标题栏（脚本名、保存、拖动、关闭）+ 左侧竖排图标
 *    （录制圆点、播放、＋ 手动添加点击/滑动步骤、隐藏标记、
 *    齿轮通用设置、时钟定时执行精确到秒）+ 动作列表。
 *    点击步骤已集成到录制器，不用录制也能手动添加。
 * 2. 全屏透明录制层：点录制后铺满屏幕捕获触摸序列（按下/移动/抬起的
 *    坐标与时间间隔）。录制层会拦截触摸，目标应用收不到——这是同类
 *    录制器的通病；停止录制后回放时用 dispatchGesture 按轨迹重放。
 *    录制悬浮窗始终在录制层之上，可随时点圆点停止。
 * 3. 动作标记：每个动作一个编号圆点（滑动动作标在轨迹起点），可拖动
 *    整体平移该动作；回放执行时录制窗/捕获层/标记全部移除，
 *    只留底部中央「停止」按钮，避免悬浮层吃掉注入手势。
 * 改动即自动保存并通知脚本列表刷新，保存按钮可手动再存一次；
 * 关闭时若仍有未保存改动会弹窗确认。均用 TYPE_APPLICATION_OVERLAY，需要悬浮窗权限。
 */
object RecorderController {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var appContext: Context? = null

    private var panelView: LinearLayout? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var titleText: TextView? = null
    private var statusText: TextView? = null
    private var actionsList: LinearLayout? = null
    private var actionsScroll: ScrollView? = null
    private var recordButton: ImageButton? = null
    private var playButton: ImageButton? = null
    private var hideButton: ImageButton? = null

    private var captureView: CaptureView? = null
    private var captureParams: WindowManager.LayoutParams? = null

    private val markerViews = mutableListOf<TextView>()
    private val markerParams = mutableListOf<WindowManager.LayoutParams>()

    private var script: RecordScript? = null
    private var dirty = false
    private var recording = false
    /** 标记是否显示以 Prefs 为准（只由录制窗眼睛按钮切换）。 */
    private fun markersVisible(): Boolean =
        appContext?.let { Prefs.getShowRecorderMarkers(it) } ?: true

    // 回放执行模式：录制窗/捕获层/标记全部移除，只留底部停止按钮。
    // 可触摸的悬浮层会成为 dispatchGesture 注入手势的接收窗口，
    // 手势被自己的窗口吃掉、目标应用毫无反应（状态却显示在轮）。
    private var playbackActive = false
    private var panelHiddenForPlayback = false
    private var stopButtonView: Button? = null

    /**
     * 脚本落盘后回调（录制器列表页注册）：录制窗是悬浮层，
     * 列表页不会暂停/恢复、onResume 不触发，不通知的话列表一直
     * 显示旧数据，看起来像没保存，再从旧列表打开还会覆盖新动作。
     */
    var onScriptSaved: ((RecordScript) -> Unit)? = null

    val isPanelShowing: Boolean
        get() {
            val view = panelView
            if (view == null) return false
            if (!view.isAttachedToWindow) {
                panelView = null
                panelParams = null
                return false
            }
            return true
        }

    /** 回放「停止」按钮是否真正挂在屏幕上。 */
    val isStopButtonShowing: Boolean
        get() {
            val view = stopButtonView
            if (view == null) return false
            if (!view.isAttachedToWindow) {
                stopButtonView = null
                return false
            }
            return true
        }

    val isRecording: Boolean
        get() = recording

    val currentScriptId: Long
        get() = script?.id ?: 0L

    fun canDrawOverlays(context: Context): Boolean =
        Settings.canDrawOverlays(context)

    /** 无障碍服务是否已在系统设置中开启（不代表已连接，连接看 instance）。 */
    fun isAccessibilityEnabled(context: Context): Boolean {
        val expected = ComponentName(context, AutoClickAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabledServices.split(":").any {
            ComponentName.unflattenFromString(it) == expected
        }
    }

    /** 跳转系统悬浮窗授权页（本应用页，失败退回列表页）。 */
    fun openOverlaySettings(context: Context) {
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
                toast(context, "请在系统设置中手动允许悬浮窗权限")
            }
        }
    }

    /** 跳转系统无障碍设置页。 */
    fun openAccessibilitySettings(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            toast(context, "请在系统设置中手动开启辅助功能权限")
        }
    }

    /**
     * 录制器权限检查：缺悬浮窗或无障碍时提示并直接跳转对应授权界面，
     * 返回 false 阻止本次操作；两个都缺时先跳悬浮窗，授予后再操作
     * 会再跳无障碍。打开录制窗、点录制、点播放都走这里，
     * 不再只弹一句提示让用户自己找设置入口。
     */
    fun ensurePermissions(context: Context): Boolean {
        if (!canDrawOverlays(context)) {
            toast(context, "录制器需要悬浮窗权限，请在系统设置中允许")
            openOverlaySettings(context)
            return false
        }
        if (!isAccessibilityEnabled(context)) {
            toast(context, "录制器需要辅助功能权限，请在系统设置中开启「任务自动点击器」")
            openAccessibilitySettings(context)
            return false
        }
        return true
    }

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

    private fun overlayParams(
        width: Int,
        height: Int,
        touchable: Boolean = true
    ): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!touchable) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
    }

    // ---------- 录制悬浮窗 ----------

    /**
     * 显示录制悬浮窗并载入脚本。缺悬浮窗/无障碍权限时跳转对应授权
     * 界面并返回 false；脚本回放中不打开（回放只留停止按钮，
     * 录制窗盖回来会吃掉注入手势），先停止再打开。
     */
    fun showPanel(context: Context, target: RecordScript): Boolean {
        if (AutoClickAccessibilityService.instance?.isRunning == true) {
            toast(context, "脚本回放中，先点停止按钮停止再打开录制窗")
            return false
        }
        if (!ensurePermissions(context)) return false
        // 与点击器工具条、脚本小浮窗互斥，避免两套标记/窗口互相干扰（1.9.0）
        OverlayController.hideToolbar()
        ScriptOverlayController.hideAll()
        if (playbackActive) exitPlaybackMode()
        // 切换脚本前把未保存改动落盘，避免丢失
        if (panelView != null && dirty) {
            script?.let {
                ScriptStore.upsertScript(context, it)
                onScriptSaved?.invoke(it)
            }
        }
        // 单浮窗保证（1.8.9）：无条件移除所有旧录制窗口（面板/捕获层/标记/停止按钮）
        // 再创建唯一一个录制窗，避免重复打开叠加多个浮窗。
        hidePanel(stopPlayback = false)
        val wm = ensureWindowManager(context)
        val app = appContext ?: context.applicationContext
        script = target
        dirty = false
        recording = false

        fun iconButton(
            iconRes: Int,
            desc: String,
            tint: Int = UiStyle.ICON_TINT
        ): ImageButton {
            // 录制窗图标大小跟随自定义 UI 控件大小（小30/正常36/大44）
            val size = when (Prefs.getControlSize(app)) { 0 -> 30; 2 -> 44; else -> 36 }
            return UiStyle.iconButton(app, iconRes, desc, tint, sizeDp = size, iconPaddingDp = size / 4)
        }

        val title = TextView(app).apply {
            textSize = 14f
            setTextColor(UiStyle.TEXT_PRIMARY)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        val save = iconButton(R.drawable.ic_save, "保存脚本", UiStyle.PRIMARY_DARK)
        val move = iconButton(R.drawable.ic_drag, "拖动窗口")
        val close = iconButton(R.drawable.ic_close, "关闭录制窗")

        val titleBar = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(app, 8), dp(app, 0), dp(app, 0), dp(app, 0))
            addView(title)
            addView(save)
            addView(move)
            addView(close)
        }

        val record = iconButton(R.drawable.ic_record, "开始/停止录制", UiStyle.DANGER)
        val play = iconButton(R.drawable.ic_play, "播放/停止脚本", UiStyle.PRIMARY_DARK)
        val add = iconButton(R.drawable.ic_plus, "手动添加点击/滑动步骤（长按删除最后一个）")
        val hide = iconButton(R.drawable.ic_eye, "显示/隐藏动作标记")
        val gear = iconButton(R.drawable.ic_settings, "通用设置")
        val schedule = iconButton(R.drawable.ic_schedule, "定时执行（精确到秒）")

        val iconColumn = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(record)
            addView(play)
            addView(add)
            addView(hide)
            addView(gear)
            addView(schedule)
        }

        val status = TextView(app).apply {
            textSize = 12f
            setTextColor(UiStyle.TEXT_PRIMARY)
        }
        val actions = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
        }
        val actionsScroll = ScrollView(app).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(app, 120)
            )
            addView(actions)
        }
        val rightColumn = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(app, 4), dp(app, 4), dp(app, 8), dp(app, 4))
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
            addView(status)
            addView(actionsScroll)
        }

        val body = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(iconColumn)
            addView(rightColumn)
        }

        val panel = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.overlay_panel_bg)
            elevation = dp(app, 6).toFloat()
            addView(titleBar)
            addView(body)
        }

        val params = overlayParams(dp(app, 208), WindowManager.LayoutParams.WRAP_CONTENT)
            .apply {
                x = dp(app, 6)
                y = dp(app, 140)
            }

        save.setOnClickListener { saveScript(showToast = true) }
        close.setOnClickListener { requestClose() }
        record.setOnClickListener { toggleRecording() }
        play.setOnClickListener { togglePlayback() }
        add.setOnClickListener { addManualAction() }
        add.setOnLongClickListener {
            removeLastAction()
            true
        }
        hide.setOnClickListener { toggleMarkers() }
        gear.setOnClickListener { openSettings() }
        schedule.setOnClickListener { openSchedule() }
        val drag = PanelDragListener(wm, panel, params)
        move.setOnTouchListener(drag)
        titleBar.setOnTouchListener(drag)

        return try {
            wm.addView(panel, params)
            panelView = panel
            panelParams = params
            titleText = title
            statusText = status
            actionsList = actions
            this.actionsScroll = actionsScroll
            recordButton = record
            playButton = play
            hideButton = hide
            refreshPanel("点录制按钮开始录制，或点加号手动添加点击/滑动步骤")
            refreshMarkers()
            true
        } catch (_: Exception) {
            script = null
            false
        }
    }

    /** 关闭录制窗：停止录制；stopPlayback 时同时停止回放。 */
    fun hidePanel(stopPlayback: Boolean = true) {
        if (recording) {
            stopRecording(save = false)
        }
        if (stopPlayback) {
            AutoClickAccessibilityService.instance?.stopTask(notify = false)
        }
        val view = panelView
        if (view != null) {
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
                // 已被系统移除时忽略
            }
        }
        panelView = null
        panelParams = null
        titleText = null
        statusText = null
        actionsList = null
        actionsScroll = null
        recordButton = null
        playButton = null
        hideButton = null
        clearMarkers()
        removeStopButton()
        playbackActive = false
        panelHiddenForPlayback = false
        script = null
        dirty = false
    }

    private fun requestClose() {
        val context = appContext ?: return
        if (!dirty) {
            hidePanel()
            return
        }
        val name = script?.name ?: "脚本"
        val dialog = AlertDialog.Builder(context)
            .setTitle("未保存的改动")
            .setMessage("脚本「$name」有未保存的改动，关闭前保存吗？")
            .setPositiveButton("保存并关闭") { _, _ ->
                saveScript(showToast = false)
                hidePanel()
            }
            .setNegativeButton("不保存") { _, _ -> hidePanel() }
            .setNeutralButton("取消", null)
            .create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.show()
    }

    private fun saveScript(showToast: Boolean) {
        val context = appContext ?: return
        val current = script ?: return
        ScriptStore.upsertScript(context, current)
        dirty = false
        onScriptSaved?.invoke(current)
        refreshPanel(null)
        if (showToast) {
            toast(context, "已保存「${current.name}」，共 ${current.actions.size} 个动作")
        }
    }

    /**
     * 改动即自动保存：手动添加/录制/编辑/删除/拖动/改设置后立即
     * 落盘并通知列表页刷新，不再依赖用户记得点保存按钮
     * （此前保存后列表不刷新、看起来像没保存）。保存按钮保留，
     * 点了会再确认保存一次。落盘失败时保留 dirty，关闭时弹窗确认。
     */
    private fun markDirty(status: String?) {
        val context = appContext
        val current = script
        if (context != null && current != null) {
            ScriptStore.upsertScript(context, current)
            dirty = false
            onScriptSaved?.invoke(current)
            refreshPanel(status?.let { "$it（已自动保存）" })
        } else {
            dirty = true
            refreshPanel(status)
        }
    }

    private fun refreshPanel(status: String?) {
        val current = script ?: return
        titleText?.text = (if (dirty) "*" else "") + current.name
        if (status != null) {
            statusText?.text = status
        }
        refreshActionRows(current)
        recordButton?.setImageResource(
            if (recording) R.drawable.ic_stop else R.drawable.ic_record
        )
        val showMarkers = markersVisible()
        hideButton?.setColorFilter(
            if (showMarkers) UiStyle.ICON_TINT else UiStyle.TEXT_SECONDARY
        )
        hideButton?.alpha = if (showMarkers) 1f else 0.45f
        applyPlayState(AutoClickAccessibilityService.instance?.isRunning == true)
    }

    /** 动作列表逐行渲染：每行右侧 × 删除该动作（录制中/停止后均可）。 */
    private fun refreshActionRows(current: RecordScript) {
        val list = actionsList ?: return
        val context = appContext ?: return
        actionsScroll?.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(context, (current.actions.size.coerceIn(1, 4)) * 30)
        )
        list.removeAllViews()
        if (current.actions.isEmpty()) {
            list.addView(TextView(context).apply {
                text = "暂无动作"
                textSize = 12f
                setTextColor(UiStyle.TEXT_SECONDARY)
            })
            return
        }
        current.actions.forEachIndexed { index, action ->
            val first = action.points.first()
            val kind = if (action.isSwipe) "滑动" else "点击"
            val last = action.points.last()
            val coordText = if (action.isSwipe) {
                "(${first.x},${first.y})→(${last.x},${last.y})"
            } else {
                "(${first.x},${first.y})"
            }
            val label = TextView(context).apply {
                text = "${index + 1}. $kind $coordText ${action.durationMs}MS"
                textSize = 12f
                setTextColor(UiStyle.TEXT_SECONDARY)
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }
            val edit = UiStyle.iconButton(
                context,
                R.drawable.ic_edit,
                "编辑动作 ${index + 1}",
                sizeDp = 30,
                iconPaddingDp = 8
            ).apply {
                setOnClickListener { editActionAt(index) }
            }
            val delete = UiStyle.iconButton(
                context,
                R.drawable.ic_close,
                "删除动作 ${index + 1}",
                tint = UiStyle.DANGER,
                sizeDp = 30,
                iconPaddingDp = 8
            ).apply {
                setOnClickListener { removeActionAt(index) }
            }
            list.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label)
                addView(edit)
                addView(delete)
            })
        }
    }

    // ---------- 录制 ----------

    private fun toggleRecording() {
        if (recording) {
            stopRecording(save = true)
        } else {
            startRecording()
        }
    }

    private fun startRecording() {
        val context = appContext ?: return
        val wm = windowManager ?: return
        val panel = panelView ?: return
        val params = panelParams ?: return
        if (AutoClickAccessibilityService.instance?.isRunning == true) {
            toast(context, "脚本回放中，先停止再录制")
            return
        }
        // 录制窗打开后权限也可能被收回，点录制时再查一次并跳转授权
        if (!ensurePermissions(context)) return
        clearMarkers()
        val capture = CaptureView(
            context,
            completedActions = { script?.actions ?: emptyList() },
            showMarkers = { Prefs.getShowRecorderMarkers(context) },
            onActionRecorded = { action -> onActionRecorded(action) }
        )
        val captureLayout = overlayParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT
        )
        try {
            // 先铺录制层，再把录制窗重新加到最上层，保证能点停止
            wm.removeView(panel)
            wm.addView(capture, captureLayout)
            captureView = capture
            captureParams = captureLayout
            wm.addView(panel, params)
        } catch (_: Exception) {
            captureView = null
            captureParams = null
            try {
                wm.addView(panel, params)
            } catch (_: Exception) {
                // 面板恢复失败时只能关闭，脚本改动仍在内存中提示保存
            }
            toast(context, "录制层打开失败，请检查悬浮窗权限")
            refreshMarkers()
            return
        }
        recording = true
        refreshPanel("录制中：触摸将被记录（不会传到目标应用），点停止按钮结束")
    }

    private fun stopRecording(save: Boolean) {
        // 先把状态置停，避免 removeView 触发 onDetachedFromWindow 时误判为异常脱离
        recording = false
        val view = captureView
        if (view != null) {
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
                // 已被系统移除时忽略
            }
        }
        captureView = null
        captureParams = null
        if (save) {
            val count = script?.actions?.size ?: 0
            refreshPanel("录制结束，共 $count 个动作，已自动保存")
        }
        refreshMarkers()
    }

    private fun onActionRecorded(action: ScriptAction) {
        val current = script ?: return
        // 第一个动作不记录等待，之后按真实间隔；续录的第一个动作
        // 没有真实间隔时用点击周期兜底，避免与上一动作无缝连播
        val adjusted = when {
            current.actions.isEmpty() -> action.copy(delayBeforeMs = 0L)
            action.delayBeforeMs == 0L ->
                action.copy(delayBeforeMs = current.settings.intervalMs)
            else -> action
        }
        script = current.copy(actions = current.actions + adjusted)
        markDirty("录制中：已记录 ${script?.actions?.size ?: 0} 个动作，点停止按钮结束")
    }

    // ---------- 播放 / 添加 / 标记 / 设置 ----------

    private fun togglePlayback() {
        val context = appContext ?: return
        if (recording) {
            toast(context, "录制中，先停止录制再播放")
            return
        }
        val service = AutoClickAccessibilityService.instance
        if (service?.isRunning == true) {
            service.stopTask()
            return
        }
        if (!ensurePermissions(context)) return
        if (service == null) {
            // 设置里已开启但服务未连接（被系统杀掉等），跳无障碍页重开
            toast(context, "辅助功能服务未连接，请在系统设置中重新开启「任务自动点击器」")
            openAccessibilitySettings(context)
            return
        }
        val current = script ?: return
        if (current.actions.isEmpty()) {
            toast(context, "没有动作，先录制或点加号手动添加")
            return
        }
        service.startScript(current)
    }

    /**
     * 手动添加步骤（点击步骤集成到录制器，不用录制也能加）：
     * 点加号弹出选择，可加点击、上滑、下滑；新动作放在屏幕中央附近，
     * 拖动编号标记定位，编辑按钮改间隔/时长/坐标。
     */
    private fun addManualAction() {
        val context = appContext ?: return
        if (recording) {
            toast(context, "录制中不能手动添加，先停止录制")
            return
        }
        if (script == null) return
        val dialog = AlertDialog.Builder(context)
            .setTitle("手动添加步骤")
            .setItems(arrayOf("添加点击", "添加上滑", "添加下滑")) { _, which ->
                when (which) {
                    0 -> addManualClick()
                    1 -> addManualSwipe(up = true)
                    else -> addManualSwipe(up = false)
                }
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.show()
    }

    private fun manualDelay(current: RecordScript): Long =
        if (current.actions.isEmpty()) 0L else current.settings.intervalMs

    private fun addManualClick() {
        val context = appContext ?: return
        val current = script ?: return
        val (screenWidth, screenHeight) = ScreenSize.realSize(context)
        val offset = (current.actions.size % 6) * dp(context, 36)
        val action = ScriptAction(
            type = ScriptAction.TYPE_CLICK,
            points = listOf(
                ScriptPoint(
                    x = (screenWidth / 2 + offset)
                        .coerceIn(0, screenWidth - 1),
                    y = (screenHeight / 2 + offset)
                        .coerceIn(0, screenHeight - 1)
                )
            ),
            durationMs = current.settings.durationMs,
            delayBeforeMs = manualDelay(current)
        )
        script = current.copy(actions = current.actions + action)
        // 尊重用户的隐藏设置：不擅自打开标记
        markDirty(
            if (markersVisible()) {
                "已添加点击步骤 ${script?.actions?.size ?: 0}，拖动编号标记定位"
            } else {
                "已添加点击步骤 ${script?.actions?.size ?: 0}（标记已隐藏，点眼睛图标可显示）"
            }
        )
        refreshMarkers()
    }

    /** 手动添加滑动：屏幕中央竖直轨迹，拖标记整体平移，编辑改起止坐标。 */
    private fun addManualSwipe(up: Boolean) {
        val context = appContext ?: return
        val current = script ?: return
        val (screenWidth, screenHeight) = ScreenSize.realSize(context)
        val offset = (current.actions.size % 6) * dp(context, 36)
        val centerX = (screenWidth / 2 + offset).coerceIn(0, screenWidth - 1)
        val centerY = (screenHeight / 2 + offset).coerceIn(0, screenHeight - 1)
        val halfLength = dp(context, 140)
        val startY = if (up) centerY + halfLength else centerY - halfLength
        val endY = if (up) centerY - halfLength else centerY + halfLength
        val points = (0..8).map { i ->
            ScriptPoint(
                x = centerX,
                y = (startY + (endY - startY) * i / 8)
                    .coerceIn(0, screenHeight - 1)
            )
        }
        val action = ScriptAction(
            type = ScriptAction.TYPE_SWIPE,
            points = points,
            durationMs = current.settings.swipeDurationMs,
            delayBeforeMs = manualDelay(current)
        )
        script = current.copy(actions = current.actions + action)
        // 尊重用户的隐藏设置：不擅自打开标记
        markDirty(
            "已添加${if (up) "上滑" else "下滑"}步骤 " +
                "${script?.actions?.size ?: 0}" +
                if (markersVisible()) {
                    "，拖动编号标记定位，编辑可改起止坐标"
                } else {
                    "（标记已隐藏，点眼睛图标可显示），编辑可改起止坐标"
                }
        )
        refreshMarkers()
    }

    /**
     * 录制窗内定时执行（精确到秒，弹窗顶部实时显示当前时间）。
     * 定时到点按存储中的脚本执行，未保存改动先落盘再设置。
     */
    private fun openSchedule() {
        val context = appContext ?: return
        if (recording) {
            toast(context, "录制中，先停止录制再设定时")
            return
        }
        val current = script ?: return
        if (current.actions.isEmpty()) {
            toast(context, "没有动作，先录制或点加号手动添加再设定时")
            return
        }
        if (dirty) {
            saveScript(showToast = false)
        }
        val saved = script ?: current
        ScheduleUi.showScheduleDialog(context, saved, asOverlay = true) { time ->
            refreshPanel(
                if (time != null) {
                    "已设置定时：${ScheduleUi.formatDateTime(time)} 执行「${saved.name}」"
                } else {
                    "已取消定时任务"
                }
            )
        }
    }

    private fun removeLastAction() {
        val current = script ?: return
        if (current.actions.isEmpty()) {
            appContext?.let { toast(it, "没有可删除的动作") }
            return
        }
        removeActionAt(current.actions.lastIndex)
    }

    /**
     * 删除单个动作（录制中和停止后均可，录制窗在录制层之上可点）。
     * 间隔处理：被删动作的等待间隔 + 自身时长并入下一个动作的等待，
     * 保持其余动作的相对节奏不变；删的是第一个动作时，新的第一个
     * 动作等待清零（回放立即开始）；删最后一个则无并入对象。
     */
    private fun removeActionAt(index: Int) {
        val current = script ?: return
        if (index !in current.actions.indices) return
        if (!recording &&
            AutoClickAccessibilityService.instance?.isRunning == true
        ) {
            appContext?.let { toast(it, "回放中，先停止再删除动作") }
            return
        }
        val removed = current.actions[index]
        val actions = current.actions.toMutableList()
        actions.removeAt(index)
        if (actions.isNotEmpty() && index == 0) {
            actions[0] = actions[0].copy(delayBeforeMs = 0L)
        } else if (index in actions.indices) {
            val next = actions[index]
            actions[index] = next.copy(
                delayBeforeMs = (next.delayBeforeMs +
                    removed.delayBeforeMs + removed.durationMs)
                    .coerceAtMost(3_600_000L)
            )
        }
        script = current.copy(actions = actions)
        val prefix = if (recording) "录制中：" else ""
        markDirty(
            "${prefix}已删除动作 ${index + 1}，剩余 ${actions.size} 个" +
                if (recording) "，点停止按钮结束" else "，已自动保存"
        )
        // 录制中刷新捕获层上的编号/轨迹；停止后刷新编号标记
        captureView?.invalidate()
        refreshMarkers()
    }


    // ---------- 回放执行模式（只留停止按钮） ----------

    /**
     * 回放开始前由辅助功能服务同步调用（主线程）：移除全屏捕获层、
     * 编号标记和录制悬浮窗，只在底部中央留一个「停止」按钮。
     * 原因：dispatchGesture 注入的手势按落点找最上层可触摸窗口，
     * 录制窗/标记不移除时手势会被自己的悬浮层接收，目标应用
     * 收不到，表现为状态在轮、屏幕毫无滑动。停止按钮只占底部
     * 一小块，且回放动作一般不在该区域。
     */
    fun enterPlaybackMode(context: Context) {
        val wm = ensureWindowManager(context)
        val app = appContext ?: context.applicationContext
        // 只移除连点器窗口，不调 hideToolbar：此时服务可能刚把 running 置 true，
        // 若 hideToolbar 反向 stopTask 会把刚启动的脚本停掉
        OverlayController.hideToolbarWindowsOnly()
        // 安全兜底：正常流程录制中不能播放，但捕获层若残留必须先移除
        captureView?.let { view ->
            try { wm.removeView(view) } catch (_: Exception) {}
        }
        captureView = null
        captureParams = null
        recording = false
        clearMarkers()
        // 无条件移除录制窗：panelHiddenForPlayback 标记可能与实际窗口
        // 状态不一致（过期的状态回调把窗口恢复过），不能靠标记判断
        val panel = panelView
        if (panel != null) {
            try {
                wm.removeView(panel)
            } catch (_: Exception) {
                // 本就未挂载时忽略，结束时按标记恢复
            }
            panelHiddenForPlayback = true
        }
        playbackActive = true
        // 停止按钮每次重建，保证它确实挂在屏幕上（旧引用可能已被移除）。
        // 1.9.0：若由脚本小浮窗承载停止入口（列表点 ▶ 启动），不再额外
        // 显示底部停止按钮，屏幕上只保留叠在一起的脚本小浮窗。
        removeStopButton()
        if (!ScriptOverlayController.isShowing) {
            ensureStopButton(app)
        }
    }

    /**
     * 回放期间确保底部「停止」按钮真实挂在屏幕上（1.8.6）。
     * 若被系统回收或权限收回导致按钮消失，会重建；重建失败返回 false，
     * 由服务层守护直接停止回放，杜绝「没有停止按钮却一直在回放」。
     */
    fun ensureStopButton(context: Context): Boolean {
        if (!playbackActive) return false
        if (isStopButtonShowing) return true
        removeStopButton()
        val wm = ensureWindowManager(context)
        val app = appContext ?: context.applicationContext
        if (!canDrawOverlays(app)) return false
        val button = Button(app).apply {
            text = "停止"
            textSize = 16f
            setTextColor(UiStyle.WHITE)
            setBackgroundResource(R.drawable.btn_red)
            contentDescription = "停止脚本回放"
            setOnClickListener {
                AutoClickAccessibilityService.instance?.stopTask()
            }
        }
        val params = overlayParams(dp(app, 120), dp(app, 52)).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(app, 48)
        }
        return try {
            wm.addView(button, params)
            stopButtonView = button
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 回放结束（完成/停止/异常）后恢复录制窗与标记。
     * 任务仍在运行时直接忽略：startScript 里先调 stopTask() 停旧任务，
     * 它异步 post 的 updateTaskStatus(running=false) 会在
     * enterPlaybackMode() 关窗之后才执行，若照单恢复，录制窗和标记
     * 会在回放全程盖在屏幕上、停止按钮反被移除（1.6.6 实测问题）。
     */
    fun exitPlaybackMode() {
        if (AutoClickAccessibilityService.instance?.isRunning == true) return
        if (!playbackActive && !isStopButtonShowing) return
        playbackActive = false
        removeStopButton()
        val wm = windowManager
        val panel = panelView
        val params = panelParams
        if (panelHiddenForPlayback && wm != null && panel != null && params != null) {
            try {
                wm.addView(panel, params)
            } catch (_: Exception) {
                // 面板恢复失败时清掉引用，避免状态不一致
                panelView = null
                panelParams = null
            }
        }
        panelHiddenForPlayback = false
        if (panelView != null) {
            refreshPanel(null)
            refreshMarkers()
        }
    }

    private fun removeStopButton() {
        stopButtonView?.let { view ->
            try { windowManager?.removeView(view) } catch (_: Exception) {}
        }
        stopButtonView = null
    }

    // ---------- 单个动作编辑 ----------

    /**
     * 编辑单个动作：间隔（与上一动作之间等待）、时长、坐标。
     * 点击改坐标；滑动改起止坐标，整条轨迹按起止点做相似变换
     * （平移+缩放+旋转）跟随，形状保持。录制中/回放中不可编辑。
     */
    private fun editActionAt(index: Int) {
        val context = appContext ?: return
        val current = script ?: return
        if (index !in current.actions.indices) return
        if (recording) {
            toast(context, "录制中，先停止录制再编辑动作")
            return
        }
        if (AutoClickAccessibilityService.instance?.isRunning == true) {
            toast(context, "回放中，先停止再编辑动作")
            return
        }
        val action = current.actions[index]
        val first = action.points.first()
        val last = action.points.last()
        val padding = dp(context, 20)

        fun numberField(
            parent: LinearLayout, label: String, value: Long, unit: String
        ): EditText {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(context, 4), 0, dp(context, 4))
            }
            row.addView(TextView(context).apply {
                text = label
                textSize = 15f
                setTextColor(UiStyle.TEXT_PRIMARY)
                layoutParams = LinearLayout.LayoutParams(
                    dp(context, 96), LinearLayout.LayoutParams.WRAP_CONTENT
                )
            })
            val input = EditText(context).apply {
                setBackgroundResource(R.drawable.input_bg)
                setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8))
                setTextColor(UiStyle.TEXT_PRIMARY)
                setText(value.toString())
                inputType = InputType.TYPE_CLASS_NUMBER or
                    InputType.TYPE_NUMBER_FLAG_SIGNED
                textSize = 16f
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            row.addView(input)
            row.addView(TextView(context).apply {
                text = unit
                textSize = 13f
                setTextColor(UiStyle.TEXT_SECONDARY)
            })
            parent.addView(row)
            return input
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, dp(context, 8), padding, 0)
        }
        val delayInput = numberField(
            container, "间隔", action.delayBeforeMs, "MS"
        )
        if (index == 0) {
            container.addView(TextView(context).apply {
                text = "第一个动作的间隔固定为 0，回放立即开始"
                textSize = 12f
                setTextColor(UiStyle.TEXT_SECONDARY)
            })
        }
        val durationInput = numberField(
            container, "时长", action.durationMs, "MS"
        )
        val startXInput = numberField(
            container, if (action.isSwipe) "起点 X" else "坐标 X",
            first.x.toLong(), "PX"
        )
        val startYInput = numberField(
            container, if (action.isSwipe) "起点 Y" else "坐标 Y",
            first.y.toLong(), "PX"
        )
        val endXInput = if (action.isSwipe) {
            numberField(container, "终点 X", last.x.toLong(), "PX")
        } else null
        val endYInput = if (action.isSwipe) {
            numberField(container, "终点 Y", last.y.toLong(), "PX")
        } else null

        val scroll = ScrollView(context).apply { addView(container) }
        val dialog = AlertDialog.Builder(context)
            .setTitle("编辑动作 ${index + 1}（${if (action.isSwipe) "滑动" else "点击"}）")
            .setView(scroll)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val (screenWidth, screenHeight) = ScreenSize.realSize(context)
                val maxX = (screenWidth - 1).coerceAtLeast(0)
                val maxY = (screenHeight - 1).coerceAtLeast(0)
                fun parse(input: EditText?, fallback: Long): Long =
                    input?.text?.toString()?.toLongOrNull() ?: fallback
                val newStart = ScriptPoint(
                    parse(startXInput, first.x.toLong()).toInt().coerceIn(0, maxX),
                    parse(startYInput, first.y.toLong()).toInt().coerceIn(0, maxY)
                )
                val newPoints = if (action.isSwipe) {
                    val newEnd = ScriptPoint(
                        parse(endXInput, last.x.toLong()).toInt().coerceIn(0, maxX),
                        parse(endYInput, last.y.toLong()).toInt().coerceIn(0, maxY)
                    )
                    transformTrajectory(action.points, newStart, newEnd, maxX, maxY)
                } else {
                    listOf(newStart)
                }
                val updated = action.copy(
                    points = newPoints,
                    durationMs = parse(durationInput, action.durationMs)
                        .coerceIn(1L, 60_000L),
                    delayBeforeMs = if (index == 0) 0L else
                        parse(delayInput, action.delayBeforeMs)
                            .coerceIn(0L, 3_600_000L)
                )
                val actions = current.actions.toMutableList()
                actions[index] = updated
                script = current.copy(actions = actions)
                markDirty("动作 ${index + 1} 已更新")
                refreshMarkers()
            }
            .create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.show()
    }

    /**
     * 把滑动轨迹从旧起止点映射到新起止点（相似变换：平移+等比
     * 缩放+旋转），轨迹形状保持；旧起止重合时只平移。
     */
    private fun transformTrajectory(
        points: List<ScriptPoint>,
        newStart: ScriptPoint,
        newEnd: ScriptPoint,
        maxX: Int,
        maxY: Int
    ): List<ScriptPoint> {
        val oldStart = points.first()
        val oldEnd = points.last()
        val oldDx = (oldEnd.x - oldStart.x).toDouble()
        val oldDy = (oldEnd.y - oldStart.y).toDouble()
        val newDx = (newEnd.x - newStart.x).toDouble()
        val newDy = (newEnd.y - newStart.y).toDouble()
        val denom = oldDx * oldDx + oldDy * oldDy
        return points.map { point ->
            val relX = (point.x - oldStart.x).toDouble()
            val relY = (point.y - oldStart.y).toDouble()
            val mappedX: Double
            val mappedY: Double
            if (denom < 1.0) {
                mappedX = newStart.x + relX
                mappedY = newStart.y + relY
            } else {
                // 复数除法求相似变换系数，再乘相对坐标
                val a = (newDx * oldDx + newDy * oldDy) / denom
                val b = (newDy * oldDx - newDx * oldDy) / denom
                mappedX = newStart.x + a * relX - b * relY
                mappedY = newStart.y + b * relX + a * relY
            }
            ScriptPoint(
                mappedX.roundToInt().coerceIn(0, maxX),
                mappedY.roundToInt().coerceIn(0, maxY)
            )
        }
    }

    private fun toggleMarkers() {
        val context = appContext ?: return
        val show = !Prefs.getShowRecorderMarkers(context)
        Prefs.saveShowRecorderMarkers(context, show)
        refreshPanel(if (show) "已显示录制器点位" else "已隐藏录制器点位")
        refreshMarkers()
        // 录制中切换时同步刷新捕获层轨迹绘制
        captureView?.invalidate()
    }

    private fun openSettings() {
        val context = appContext ?: return
        val current = script ?: return
        showSettingsDialog(context, current, asOverlay = true) { updated ->
            script = updated
            markDirty("通用设置已更新")
        }
    }

    /** 任务状态变化时由辅助功能服务调用，同步播放图标和标记可触摸状态。 */
    fun updateTaskStatus(message: String?, running: Boolean) {
        mainHandler.post {
            // 过期的停止回调（新任务已启动）不能恢复录制窗，见 exitPlaybackMode
            val actuallyRunning =
                AutoClickAccessibilityService.instance?.isRunning == true
            if (!running && !actuallyRunning) exitPlaybackMode()
            if (running && playbackActive) {
                // 自愈：回放中若录制窗/标记被别的路径恢复回来，再移除，
                // 只留停止按钮，避免悬浮层吃掉注入手势
                val panel = panelView
                if (panel != null && panel.isAttachedToWindow) {
                    try {
                        windowManager?.removeView(panel)
                    } catch (_: Exception) {
                        // 已被系统移除时忽略
                    }
                    panelHiddenForPlayback = true
                }
                if (markerViews.isNotEmpty()) clearMarkers()
                captureView?.let { view ->
                    try {
                        windowManager?.removeView(view)
                    } catch (_: Exception) {
                        // 已被系统移除时忽略
                    }
                    captureView = null
                    captureParams = null
                }
            }
            if (panelView == null) return@post
            applyPlayState(running)
            if (!playbackActive) setMarkersTouchable(!running)
            if (message != null && !recording) {
                statusText?.text = message
            }
        }
    }

    private fun applyPlayState(running: Boolean) {
        playButton?.setImageResource(
            if (running) R.drawable.ic_pause else R.drawable.ic_play
        )
        playButton?.setColorFilter(
            if (running) UiStyle.DANGER else UiStyle.PRIMARY_DARK
        )
    }

    // ---------- 动作标记 ----------

    private fun refreshMarkers() {
        val wm = windowManager ?: return
        clearMarkers()
        val current = script ?: return
        val context = appContext ?: return
        if (panelView == null || recording || playbackActive || !markersVisible()) return
        if (!canDrawOverlays(context)) return

        // 标记缩小（40dp → 32dp），仍可拖动定位
        val size = dp(context, 32)
        val running = AutoClickAccessibilityService.instance?.isRunning == true
        current.actions.forEachIndexed { index, action ->
            val first = action.points.first()
            val marker = TextView(context).apply {
                text = (index + 1).toString()
                gravity = Gravity.CENTER
                setTextColor(UiStyle.WHITE)
                textSize = 12f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setBackgroundResource(R.drawable.step_number_bg)
                contentDescription = "动作 ${index + 1} 标记"
            }
            val params = overlayParams(size, size, touchable = !running).apply {
                x = first.x - size / 2
                y = first.y - size / 2
            }
            marker.setOnTouchListener(MarkerDragListener(wm, marker, params, index))
            try {
                wm.addView(marker, params)
                markerViews.add(marker)
                markerParams.add(params)
            } catch (_: Exception) {
                // 权限被收回时静默跳过
            }
        }
    }

    private fun clearMarkers() {
        val wm = windowManager ?: return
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

    private fun setMarkersTouchable(touchable: Boolean) {
        val wm = windowManager ?: return
        markerViews.forEachIndexed { i, view ->
            val params = markerParams.getOrNull(i) ?: return@forEachIndexed
            var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            if (!touchable) {
                flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }
            params.flags = flags
            try {
                wm.updateViewLayout(view, params)
            } catch (_: Exception) {
                // 窗口已被移除时忽略
            }
        }
    }

    /** 标记拖动：松手把整个动作轨迹平移到新位置。 */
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

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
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
                    val dx = params.x - startX
                    val dy = params.y - startY
                    if (dx != 0 || dy != 0) {
                        shiftAction(index, dx, dy)
                    }
                    return true
                }
            }
            return false
        }
    }

    private fun shiftAction(index: Int, dx: Int, dy: Int) {
        val current = script ?: return
        if (index !in current.actions.indices) return
        val (screenWidth, screenHeight) =
            ScreenSize.realSize(appContext ?: return)
        val actions = current.actions.toMutableList()
        val action = actions[index]
        actions[index] = action.copy(
            points = action.points.map { point ->
                ScriptPoint(
                    x = (point.x + dx).coerceIn(0, screenWidth - 1),
                    y = (point.y + dy).coerceIn(0, screenHeight - 1)
                )
            }
        )
        script = current.copy(actions = actions)
        markDirty("动作 ${index + 1} 已移动")
    }

    /** 录制窗拖动（标题栏/移动图标）。 */
    private class PanelDragListener(
        private val wm: WindowManager,
        private val view: View,
        private val params: WindowManager.LayoutParams
    ) : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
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

    // ---------- 全屏录制捕获层 ----------

    /**
     * 捕获触摸序列并画反馈（已录动作编号点 + 当前轨迹）。
     * 位移小判为点击/长按，位移大判为滑动并保存轨迹点。
     */
    private class CaptureView(
        context: Context,
        private val completedActions: () -> List<ScriptAction>,
        private val showMarkers: () -> Boolean,
        private val onActionRecorded: (ScriptAction) -> Unit
    ) : View(context) {

        private val density = context.resources.displayMetrics.density
        private val tintPaint = Paint().apply { color = 0x14000000 }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
            color = 0xCCE5484D.toInt()
        }
        private val bannerPaint = Paint().apply { color = 0xCC16211A.toInt() }
        private val bannerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textAlign = Paint.Align.CENTER
            textSize = 14f * density
        }
        private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = 0xE6E5484D.toInt()
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE6E5484D.toInt()
        }
        private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textAlign = Paint.Align.CENTER
            textSize = 11f * density
            isFakeBoldText = true
        }

        private var downTime = 0L
        private var lastEndTime = 0L
        private var downX = 0f
        private var downY = 0f
        private var maxDisplacement = 0f
        private val currentPoints = mutableListOf<ScriptPoint>()
        private var tracking = false

        /**
         * 捕获层被系统回收/权限收回而异常脱离时（1.8.6）：
         * 立刻结束录制并恢复录制窗，避免全屏层残留吞掉触摸、
         * 或录制状态仍在却找不到停止入口。正常 stopRecording 会先把
         * recording 置 false，故不会误触发。
         */
        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            if (!recording) return
            stopRecording(save = true)
            val ctx = appContext
            val current = script
            if (ctx != null && current != null && canDrawOverlays(ctx)) {
                showPanel(ctx, current)
                toast(ctx, "录制层被系统移除，已保存动作并恢复录制窗")
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), tintPaint)
            val inset = borderPaint.strokeWidth / 2f
            canvas.drawRect(inset, inset, width - inset, height - inset, borderPaint)

            val bannerHeight = 40f * density
            canvas.drawRect(0f, 0f, width.toFloat(), bannerHeight, bannerPaint)
            val baseline = bannerHeight / 2f -
                (bannerTextPaint.descent() + bannerTextPaint.ascent()) / 2f
            canvas.drawText(
                "录制中：触摸将被记录，不会传到目标应用",
                width / 2f,
                baseline,
                bannerTextPaint
            )

            // 标记隐藏时不画编号圆点/轨迹线（录制捕获照常，只是不显示）
            if (!showMarkers()) return
            // 已录动作：起点编号圆点，滑动动作连轨迹线。
            // 坐标存的是屏幕绝对坐标，绘制要减去捕获窗口在屏幕上的原点，
            // 否则窗口被状态栏等内缩时反馈轨迹会整体偏移、误导落点判断
            val origin = IntArray(2)
            getLocationOnScreen(origin)
            fun viewX(point: ScriptPoint) = point.x - origin[0].toFloat()
            fun viewY(point: ScriptPoint) = point.y - origin[1].toFloat()
            completedActions().forEachIndexed { index, action ->
                if (action.isSwipe && action.points.size > 1) {
                    val path = Path()
                    action.points.forEachIndexed { i, point ->
                        if (i == 0) {
                            path.moveTo(viewX(point), viewY(point))
                        } else {
                            path.lineTo(viewX(point), viewY(point))
                        }
                    }
                    canvas.drawPath(path, trailPaint)
                }
                val first = action.points.first()
                val radius = 10f * density
                canvas.drawCircle(viewX(first), viewY(first), radius, dotPaint)
                val textBaseline = viewY(first) -
                    (numberPaint.descent() + numberPaint.ascent()) / 2f
                canvas.drawText(
                    (index + 1).toString(),
                    viewX(first),
                    textBaseline,
                    numberPaint
                )
            }

            if (tracking && currentPoints.isNotEmpty()) {
                val path = Path()
                currentPoints.forEachIndexed { i, point ->
                    if (i == 0) {
                        path.moveTo(viewX(point), viewY(point))
                    } else {
                        path.lineTo(viewX(point), viewY(point))
                    }
                }
                canvas.drawPath(path, trailPaint)
                val last = currentPoints.last()
                canvas.drawCircle(
                    viewX(last),
                    viewY(last),
                    6f * density,
                    dotPaint
                )
            }
        }

        /**
         * 把一个屏幕坐标点并入当前轨迹：更新最大位移，按最小间距抽稀。
         * 坐标四舍五入（旧版截断有平均半个像素的系统性偏差）。
         */
        private fun addPoint(rawX: Float, rawY: Float) {
            maxDisplacement = maxOf(
                maxDisplacement,
                hypot(rawX - downX, rawY - downY)
            )
            val point = ScriptPoint(rawX.roundToInt(), rawY.roundToInt())
            val last = currentPoints.lastOrNull()
            if (last == null ||
                hypot(
                    (point.x - last.x).toFloat(),
                    (point.y - last.y).toFloat()
                ) >= MIN_POINT_DISTANCE_PX
            ) {
                if (currentPoints.size < MAX_RECORDED_POINTS) {
                    currentPoints.add(point)
                }
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tracking = true
                    downTime = event.eventTime
                    downX = event.rawX
                    downY = event.rawY
                    maxDisplacement = 0f
                    currentPoints.clear()
                    addPoint(event.rawX, event.rawY)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!tracking) return true
                    // 补齐系统批量投递的历史点：快速滑动时一个 MOVE
                    // 事件里藏着多个采样点，只取当前点会让轨迹变稀、
                    // 拐弯被拉直。历史点只有窗口坐标，用当前事件的
                    // raw 与窗口坐标之差（窗口原点）换算回屏幕坐标
                    val originX = event.rawX - event.x
                    val originY = event.rawY - event.y
                    for (i in 0 until event.historySize) {
                        addPoint(
                            event.getHistoricalX(i) + originX,
                            event.getHistoricalY(i) + originY
                        )
                    }
                    addPoint(event.rawX, event.rawY)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!tracking) return true
                    tracking = false
                    maxDisplacement = maxOf(
                        maxDisplacement,
                        hypot(event.rawX - downX, event.rawY - downY)
                    )
                    val upPoint = ScriptPoint(
                        event.rawX.roundToInt(), event.rawY.roundToInt()
                    )
                    if (currentPoints.lastOrNull() != upPoint &&
                        currentPoints.size < MAX_RECORDED_POINTS
                    ) {
                        currentPoints.add(upPoint)
                    }
                    val duration = (event.eventTime - downTime).coerceIn(1L, 60_000L)
                    val delayBefore = if (lastEndTime == 0L) {
                        0L
                    } else {
                        (downTime - lastEndTime).coerceIn(0L, 3_600_000L)
                    }
                    lastEndTime = event.eventTime
                    val action = if (maxDisplacement < CLICK_SLOP_DP * density) {
                        // 点击取整段触摸的质心：手指按下到抬起的微小漂移
                        // 取平均，比只用按下点更接近用户意图的落点
                        val centroid = if (currentPoints.isEmpty()) {
                            upPoint
                        } else {
                            ScriptPoint(
                                currentPoints.sumOf { it.x }.toFloat()
                                    .div(currentPoints.size).roundToInt(),
                                currentPoints.sumOf { it.y }.toFloat()
                                    .div(currentPoints.size).roundToInt()
                            )
                        }
                        ScriptAction(
                            type = ScriptAction.TYPE_CLICK,
                            points = listOf(centroid),
                            durationMs = duration,
                            delayBeforeMs = delayBefore
                        )
                    } else {
                        ScriptAction(
                            type = ScriptAction.TYPE_SWIPE,
                            points = currentPoints.toList(),
                            durationMs = duration,
                            delayBeforeMs = delayBefore
                        )
                    }
                    currentPoints.clear()
                    onActionRecorded(action)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    tracking = false
                    currentPoints.clear()
                    invalidate()
                    return true
                }
            }
            // 多指等其余事件一律吞掉，避免误录
            return true
        }

        companion object {
            private const val MIN_POINT_DISTANCE_PX = 4f
            private const val CLICK_SLOP_DP = 18f
            private const val MAX_RECORDED_POINTS = 500
        }
    }

    // ---------- 通用设置弹窗 ----------

    /**
     * 通用设置弹窗：点击周期/触摸时长/执行次数/随机距离/滑动持续时间，
     * 取消不保存、保存回调更新后的脚本。asOverlay 时以悬浮窗类型显示
     * （从录制悬浮窗打开时没有 Activity 上下文）。
     */
    fun showSettingsDialog(
        context: Context,
        target: RecordScript,
        asOverlay: Boolean,
        onSaved: (RecordScript) -> Unit
    ) {
        val settings = target.settings.clamped()
        val padding = dp(context, 20)

        fun field(
            parent: LinearLayout,
            label: String,
            description: String,
            value: String,
            unit: String
        ): EditText {
            parent.addView(TextView(context).apply {
                text = label
                textSize = 16f
                setTextColor(UiStyle.TEXT_PRIMARY)
            })
            parent.addView(TextView(context).apply {
                text = description
                textSize = 13f
                setTextColor(UiStyle.TEXT_SECONDARY)
            })
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val input = EditText(context).apply {
                setBackgroundResource(R.drawable.input_bg)
                setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
                setTextColor(UiStyle.TEXT_PRIMARY)
                setText(value)
                setSelection(text.length)
                inputType = InputType.TYPE_CLASS_NUMBER
                textSize = 18f
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }
            row.addView(input)
            row.addView(TextView(context).apply {
                text = unit
                textSize = 14f
                setTextColor(UiStyle.TEXT_SECONDARY)
            })
            parent.addView(row)
            parent.addView(View(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(context, 14)
                )
            })
            return input
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, dp(context, 8), padding, 0)
        }
        val intervalInput = field(
            container,
            "点击周期",
            "点击周期，即每 X 周期点击一次。手动添加动作的间隔和两轮循环之间的停顿；" +
                "录制动作之间按录制时的真实间隔回放。1000ms 为 1 秒",
            settings.intervalMs.toString(),
            "MS"
        )
        val durationInput = field(
            container,
            "触摸时长",
            "每次点击模拟触摸屏幕的最短时长（按下到抬起），太短会导致部分应用下点击无效",
            settings.durationMs.toString(),
            "MS"
        )
        val loopInput = field(
            container,
            "执行次数",
            "循环执行多少次，0 表示无限次",
            settings.loopCount.toString(),
            "次"
        )
        val radiusInput = field(
            container,
            "点击位置随机距离",
            "点击位置偏移随机距离，反检测。整个动作轨迹整体偏移，0 表示精确回放",
            settings.randomRadiusPx.toString(),
            "PX"
        )
        val swipeInput = field(
            container,
            "滑动持续时间",
            "模拟滑动时滑动运行时间，一般在 300～500ms 效果会好一些，太快会导致滑动不可用；" +
                "录制滑动按录制时长回放，此值为兜底",
            settings.swipeDurationMs.toString(),
            "MS"
        )

        val returnSwitch = Switch(context).apply {
            text = "执行后返回起始位置"
            textSize = 16f
            setTextColor(UiStyle.TEXT_PRIMARY)
            isChecked = settings.returnAfterLoop
        }
        container.addView(returnSwitch)
        container.addView(TextView(context).apply {
            text = "默认关闭：只执行录制的动作（如录一个下滑就只下滑）。" +
                "开启后每轮执行完反向重放滑动回到起始位置" +
                "（下滑后会再上滑返回），适合需要每轮从同一页面开始的循环脚本"
            textSize = 13f
            setTextColor(UiStyle.TEXT_SECONDARY)
        })

        val scroll = ScrollView(context).apply { addView(container) }
        val dialog = AlertDialog.Builder(context)
            .setTitle("通用设置")
            .setView(scroll)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val updated = target.copy(
                    settings = ScriptSettings(
                        intervalMs = intervalInput.text.toString().toLongOrNull()
                            ?: settings.intervalMs,
                        durationMs = durationInput.text.toString().toLongOrNull()
                            ?: settings.durationMs,
                        loopCount = loopInput.text.toString().toIntOrNull()
                            ?: settings.loopCount,
                        randomRadiusPx = radiusInput.text.toString().toIntOrNull()
                            ?: settings.randomRadiusPx,
                        swipeDurationMs = swipeInput.text.toString().toLongOrNull()
                            ?: settings.swipeDurationMs,
                        returnAfterLoop = returnSwitch.isChecked
                    ).clamped()
                )
                onSaved(updated)
            }
            .create()
        if (asOverlay) {
            dialog.window?.setType(
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            )
        }
        dialog.show()
    }

    private fun toast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}
