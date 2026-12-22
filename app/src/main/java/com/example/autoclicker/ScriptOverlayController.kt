package com.example.autoclicker

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 录制器「脚本小浮窗」（1.9.0）：从脚本列表点 ▶ 启动某脚本时，
 * 为该脚本生成一个紧凑小浮窗（▶/■ 工作按钮 + 脚本名 + ×），
 * 已启动的多个脚本小浮窗垂直紧挨叠在一起，位于屏幕左侧。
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
        val nameText: TextView
    )

    /** 按启动顺序保存每个已启动脚本的小浮窗，同时用于统一叠放排布。 */
    private val chips = LinkedHashMap<Long, Chip>()
    private var windowManager: WindowManager? = null
    private var appContext: Context? = null

    val isShowing: Boolean
        get() = chips.values.any { it.view.isAttachedToWindow }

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
        ensureChip(context, script)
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
            service.stopTask()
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
            setPadding(dp(app, 4), dp(app, 2), dp(app, 2), dp(app, 2))
            setBackgroundResource(R.drawable.overlay_panel_bg)
            elevation = dp(app, 6).toFloat()
            addView(play)
            addView(name)
            addView(close)
        }
        val params = overlayParams(app)
        val chip = Chip(script.id, row, params, play, name)
        play.setOnClickListener { onChipPlayClicked(script.id) }
        close.setOnClickListener { onChipCloseClicked(script.id) }
        try {
            wm.addView(row, params)
            chips[script.id] = chip
            relayout()
        } catch (_: Exception) {
            // 权限被收回等情况下静默跳过
        }
        return chip
    }

    /** 把所有脚本小浮窗垂直紧挨叠放在屏幕左侧，保证「在一起」。 */
    private fun relayout() {
        val wm = windowManager ?: return
        val context = appContext ?: return
        var y = dp(context, 140)
        val gap = dp(context, 4)
        val rowHeight = dp(context, 46)
        chips.values.iterator().let { it ->
            while (it.hasNext()) {
                val chip = it.next()
                if (!chip.view.isAttachedToWindow) {
                    it.remove()
                    continue
                }
                chip.params.x = dp(context, 6)
                chip.params.y = y
                try { wm.updateViewLayout(chip.view, chip.params) } catch (_: Exception) {}
                y += rowHeight + gap
            }
        }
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
        if (chips.isEmpty()) return false
        if (chips.values.any { it.view.isAttachedToWindow }) return true
        // 全部脱离窗口：尝试用已知脚本重建
        val known = chips.keys.toList()
        hideAll()
        known.forEach { id ->
            ScriptStore.findScript(context, id)?.let { ensureChip(context, it) }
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
    }

    private fun toast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}
