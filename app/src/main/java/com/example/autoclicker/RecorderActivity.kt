package com.example.autoclicker

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.Toast
import com.example.autoclicker.databinding.ActivityRecorderBinding
import com.example.autoclicker.databinding.ItemScriptBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 录制器页：脚本列表（播放/编辑步骤/改名设置/定时/删除/导出），
 * 右下加号新建脚本并打开录制悬浮窗；点脚本行或铅笔图标打开录制窗
 * 编辑步骤，齿轮图标单独改名/通用设置。
 * 录制器支持手动添加点击/滑动步骤，底部页签切回连点器。
 */
class RecorderActivity : Activity() {

    private lateinit var binding: ActivityRecorderBinding
    private val scripts = mutableListOf<RecordScript>()
    private lateinit var adapter: ScriptAdapter
    private var receiverRegistered = false
    private val uiSyncHandler = Handler(Looper.getMainLooper())
    private val uiSyncRunnable = object : Runnable {
        override fun run() {
            updateLaunchButton()
            ScriptOverlayController.syncState()
            uiSyncHandler.postDelayed(this, 1000L)
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val message = intent?.getStringExtra(
                AutoClickAccessibilityService.EXTRA_STATUS
            )
            if (!message.isNullOrBlank()) {
                AppLog.append(message)
                binding.statusText.text = message
            }
            // 播放/停止状态变化时刷新列表里的播放/暂停图标
            if (::adapter.isInitialized) {
                adapter.notifyDataSetChanged()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRecorderBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = ScriptAdapter()
        binding.scriptsList.adapter = adapter
        binding.scriptsList.setOnItemClickListener { _, _, position, _ ->
            if (position in scripts.indices) {
                openRecorderWindow(scripts[position])
            }
        }

        binding.newScriptButton.setOnClickListener { createScript() }
        binding.launchButton.setOnClickListener { toggleScriptOverlay() }
        ScriptOverlayController.onVisibilityChanged = { showing ->
            runOnUiThread { updateLaunchButton(showing) }
        }
        updateLaunchButton()
        binding.welcomePermissionButton.setOnClickListener {
            if (!RecorderController.isAccessibilityEnabled(this)) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } else {
                openOverlayPermissionSettings()
            }
        }
        binding.welcomeGuideButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("新手指南")
                .setMessage("1. 点权限按钮开启辅助功能，并按提示授予悬浮窗权限。\n\n2. 点右下角加号新建脚本，点脚本行打开录制窗。\n\n3. 可录制手势，也可在录制窗手动添加点击、滑动步骤。\n\n4. 点「启动」打开脚本浮窗，再点对应脚本小浮窗的播放按钮运行；同一时间只运行一个脚本。")
                .setPositiveButton("知道了", null)
                .show()
        }
        binding.menuButton.setOnClickListener { view ->
            MenuHelper.showMoreMenu(
                this,
                view,
                { openMainMenu(MainActivity.MENU_UPDATE) },
                { openMainMenu(MainActivity.MENU_LOG) }
            )
        }
        binding.tabClicker.setOnClickListener { finish() }
        binding.tabRecorder.setOnClickListener { /* 已在录制器页 */ }

        // 录制窗保存后立即刷新列表（悬浮层不触发 onResume，
        // 不刷新会显示旧动作数、看起来像没保存）
        RecorderController.onScriptSaved = { reloadScripts() }
        registerStatusReceiver()
        reloadScripts()
    }

    /** 复用主界面的更新、日志和常见问题面板，保证两端菜单内容一致。 */
    private fun openMainMenu(menu: String) {
        startActivity(Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_MENU, menu)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
    }

    override fun onResume() {
        super.onResume()
        // 录制窗里保存/改名后回来刷新列表
        reloadScripts()
        updateLaunchButton()
        uiSyncHandler.removeCallbacks(uiSyncRunnable)
        uiSyncHandler.postDelayed(uiSyncRunnable, 1000L)
    }

    override fun onPause() {
        uiSyncHandler.removeCallbacks(uiSyncRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        uiSyncHandler.removeCallbacks(uiSyncRunnable)
        ScriptOverlayController.onVisibilityChanged = null
        RecorderController.onScriptSaved = null
        if (receiverRegistered) {
            unregisterReceiver(statusReceiver)
            receiverRegistered = false
        }
        super.onDestroy()
    }

    private fun openOverlayPermissionSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName")
                )
            )
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
    }

    private fun updatePermissionGating() {
        val overlay = RecorderController.canDrawOverlays(this)
        val accessibility = RecorderController.isAccessibilityEnabled(this)
        val ready = overlay && accessibility
        binding.welcomePanel.visibility = if (ready) View.GONE else View.VISIBLE
        binding.recorderContent.visibility = if (ready) View.VISIBLE else View.GONE
        binding.welcomePermissionButton.text = if (accessibility) {
            "授予悬浮窗权限"
        } else {
            "设置辅助功能权限"
        }
        binding.newScriptButton.visibility = if (ready) View.VISIBLE else View.GONE
        binding.launchButton.visibility = if (ready) View.VISIBLE else View.GONE
        updateLaunchButton()
        adapter.notifyDataSetChanged()
    }

    /** 主启动按钮只开/关脚本浮窗组，脚本运行一律在各自小浮窗内控制。 */
    private fun toggleScriptOverlay() {
        if (!RecorderController.ensurePermissions(this)) return
        if (ScriptOverlayController.isShowing) {
            ScriptOverlayController.hideAllAndStop()
            appendRecorderStatus("脚本浮窗已关闭")
        } else {
            if (ScriptOverlayController.showAll(this)) {
                appendRecorderStatus("脚本浮窗已打开：点各脚本的播放按钮启动或停止")
            }
        }
        updateLaunchButton()
    }

    private fun updateLaunchButton(showing: Boolean = ScriptOverlayController.isShowing) {
        binding.launchButton.text = if (showing) "关闭" else "启动"
        binding.launchButton.setBackgroundResource(
            if (showing) R.drawable.btn_red else R.drawable.btn_green
        )
        binding.launchButton.contentDescription =
            if (showing) "关闭脚本浮窗" else "打开脚本浮窗"
    }

    private fun appendRecorderStatus(message: String) {
        AppLog.append(message)
        binding.statusText.text = message
    }

    private fun reloadScripts() {
        updatePermissionGating()
        scripts.clear()
        scripts.addAll(ScriptStore.loadScripts(this))
        if (::adapter.isInitialized) {
            adapter.notifyDataSetChanged()
        }
        binding.emptyText.visibility = if (scripts.isEmpty()) View.VISIBLE else View.GONE
        // 新建/删除/改名后，已打开的脚本浮窗同步到最新脚本列表。
        if (ScriptOverlayController.isShowing) {
            ScriptOverlayController.showAll(this)
        }
        updateScheduleHint()
    }

    private fun updateScheduleHint() {
        val scheduledAt = Prefs.getScheduledAt(this)
        val scriptId = Prefs.getScheduledScriptId(this)
        if (scheduledAt > System.currentTimeMillis() && scriptId != 0L) {
            val name = scripts.firstOrNull { it.id == scriptId }?.name ?: "脚本"
            binding.statusText.text =
                "已设置定时：${formatTime(scheduledAt)} 执行「$name」" +
                    "（点该脚本的时钟图标可改时间或取消定时）"
        }
    }

    private fun createScript() {
        if (!RecorderController.ensurePermissions(this)) return
        val suffix = SimpleDateFormat("HHmm", Locale.getDefault()).format(Date())
        val script = RecordScript(
            id = System.currentTimeMillis(),
            name = "未命名脚本$suffix"
        )
        ScriptStore.upsertScript(this, script)
        reloadScripts()
        openRecorderWindow(script)
    }

    private fun openRecorderWindow(script: RecordScript) {
        if (!RecorderController.ensurePermissions(this)) return
        // 永远载入存储中的最新版本，避免列表旧数据覆盖已保存动作
        val fresh = ScriptStore.findScript(this, script.id) ?: script
        if (RecorderController.showPanel(this, fresh)) {
            toast("录制窗已打开：可录制、手动添加或编辑步骤，改动自动保存")
        }
        // 打开失败的原因（回放中/权限）已由 showPanel 提示或跳转授权
    }

    private fun togglePlay(script: RecordScript) {
        // 列表按钮只负责打开脚本浮窗；启动/停止统一在对应脚本的小浮窗内操作。
        if (ScriptOverlayController.showAll(this)) {
            toast("请在「${script.name}」小浮窗内启动或停止")
        }
        updateLaunchButton()
    }

    /** 改名/通用设置（与编辑步骤分开，齿轮图标）。 */
    private fun renameOrSettings(script: RecordScript) {
        val input = EditText(this).apply {
            hint = "脚本名称"
            setText(script.name)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("改名 / 通用设置")
            .setView(input)
            .setPositiveButton("保存名称") { _, _ ->
                val name = input.text.toString().trim().ifBlank { script.name }
                ScriptStore.upsertScript(this, script.copy(name = name))
                reloadScripts()
                toast("已改名为「$name」")
            }
            .setNeutralButton("通用设置") { _, _ ->
                RecorderController.showSettingsDialog(
                    this,
                    script,
                    asOverlay = false
                ) { updated ->
                    ScriptStore.upsertScript(this, updated)
                    reloadScripts()
                    toast("通用设置已保存")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 脚本定时（精确到秒，弹窗顶部实时显示当前时间）。 */
    private fun scheduleScript(script: RecordScript) {
        ScheduleUi.showScheduleDialog(this, script, asOverlay = false) { time ->
            binding.statusText.text = if (time != null) {
                "已设置定时：${formatTime(time)} 执行「${script.name}」"
            } else {
                "已取消定时任务"
            }
            reloadScripts()
        }
    }

    private fun deleteScript(script: RecordScript) {
        AlertDialog.Builder(this)
            .setTitle("删除脚本")
            .setMessage("确定删除脚本「${script.name}」吗？")
            .setPositiveButton("删除") { _, _ ->
                if (RecorderController.currentScriptId == script.id) {
                    RecorderController.hidePanel()
                }
                // 若定时任务指向该脚本，一并取消，避免到点找不到脚本
                if (Prefs.getScheduledScriptId(this) == script.id) {
                    AlarmScheduler.cancel(this)
                }
                ScriptStore.deleteScript(this, script.id)
                reloadScripts()
                toast("已删除「${script.name}」")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun exportScript(script: RecordScript) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, script.name)
            putExtra(Intent.EXTRA_TEXT, ScriptStore.exportJson(script))
        }
        try {
            startActivity(Intent.createChooser(intent, "导出脚本「${script.name}」"))
        } catch (_: Exception) {
            toast("没有可用的分享应用")
        }
    }

    private fun registerStatusReceiver() {
        val filter = IntentFilter(AutoClickAccessibilityService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun formatTime(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(time))

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private inner class ScriptAdapter : BaseAdapter() {
        override fun getCount(): Int = scripts.size
        override fun getItem(position: Int): RecordScript = scripts[position]
        override fun getItemId(position: Int): Long = scripts[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val itemBinding = if (convertView == null) {
                ItemScriptBinding.inflate(
                    LayoutInflater.from(parent!!.context),
                    parent,
                    false
                )
            } else {
                ItemScriptBinding.bind(convertView)
            }
            if (position in scripts.indices) {
                val script = scripts[position]
                val s = script.settings
                itemBinding.scriptName.text = script.name
                val seconds = script.estimatedDurationMs / 1000.0
                itemBinding.scriptSummary.text =
                    "${script.actions.size} 个动作 · 约 ${"%.1f".format(seconds)} 秒/轮 · " +
                        "执行 ${if (s.loopCount == 0) "无限" else s.loopCount.toString()} 次 · " +
                        "周期 ${s.intervalMs}MS"
                // 只有当前正在工作的那个脚本显示停止图标（1.9.0：永远只有一个脚本工作）
                val service = AutoClickAccessibilityService.instance
                val running = service?.isRunning == true && service.activeScriptId == script.id
                itemBinding.playScriptButton.setImageResource(
                    if (running) R.drawable.ic_stop_bold else R.drawable.ic_play
                )
                itemBinding.playScriptButton.setColorFilter(
                    if (running) UiStyle.DANGER else UiStyle.PRIMARY_DARK
                )
                val overlay = RecorderController.canDrawOverlays(this@RecorderActivity)
                val accessibility = RecorderController.isAccessibilityEnabled(this@RecorderActivity)
                itemBinding.playScriptButton.visibility =
                    if (overlay && accessibility) View.VISIBLE else View.GONE
                itemBinding.editScriptButton.visibility =
                    if (overlay) View.VISIBLE else View.GONE
                itemBinding.scheduleScriptButton.visibility =
                    if (accessibility) View.VISIBLE else View.GONE
                itemBinding.playScriptButton.setOnClickListener { togglePlay(script) }
                itemBinding.editScriptButton.setOnClickListener { openRecorderWindow(script) }
                itemBinding.renameSettingsButton.setOnClickListener {
                    renameOrSettings(script)
                }
                itemBinding.scheduleScriptButton.setOnClickListener {
                    scheduleScript(script)
                }
                itemBinding.deleteScriptButton.setOnClickListener {
                    deleteScript(script)
                }
                itemBinding.exportScriptButton.setOnClickListener {
                    exportScript(script)
                }
            }
            return itemBinding.root
        }
    }
}
