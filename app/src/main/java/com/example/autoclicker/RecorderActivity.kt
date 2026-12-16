package com.example.autoclicker

import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 录制器页：脚本列表（播放/编辑/定时/删除/导出），右下加号新建脚本并
 * 打开录制悬浮窗；点脚本行打开录制窗继续录制/调整。底部页签切回点击器。
 */
class RecorderActivity : Activity() {

    private lateinit var binding: ActivityRecorderBinding
    private val scripts = mutableListOf<RecordScript>()
    private lateinit var adapter: ScriptAdapter
    private var receiverRegistered = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val message = intent?.getStringExtra(
                AutoClickAccessibilityService.EXTRA_STATUS
            )
            if (!message.isNullOrBlank()) {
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
        binding.menuButton.setOnClickListener {
            toast("点脚本行打开录制窗；铅笔图标改名/通用设置；时钟图标定时执行；导出图标导出 JSON")
        }
        binding.tabClicker.setOnClickListener { finish() }
        binding.tabRecorder.setOnClickListener { /* 已在录制器页 */ }

        registerStatusReceiver()
        reloadScripts()
    }

    override fun onResume() {
        super.onResume()
        // 录制窗里保存/改名后回来刷新列表
        reloadScripts()
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            unregisterReceiver(statusReceiver)
            receiverRegistered = false
        }
        super.onDestroy()
    }

    private fun reloadScripts() {
        scripts.clear()
        scripts.addAll(ScriptStore.loadScripts(this))
        if (::adapter.isInitialized) {
            adapter.notifyDataSetChanged()
        }
        binding.emptyText.visibility = if (scripts.isEmpty()) View.VISIBLE else View.GONE
        updateScheduleHint()
    }

    private fun updateScheduleHint() {
        val scheduledAt = Prefs.getScheduledAt(this)
        val scriptId = Prefs.getScheduledScriptId(this)
        if (scheduledAt > System.currentTimeMillis() && scriptId != 0L) {
            val name = scripts.firstOrNull { it.id == scriptId }?.name ?: "脚本"
            binding.statusText.text =
                "已设置定时：${formatTime(scheduledAt)} 执行「$name」" +
                    "（点该脚本的时钟图标可改时间；点击器页可取消定时）"
        }
    }

    private fun createScript() {
        if (!ensureOverlayPermission()) return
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
        if (!ensureOverlayPermission()) return
        if (RecorderController.showPanel(this, script)) {
            toast("录制窗已打开：切到目标应用，点录制按钮开始录制")
        } else {
            toast("录制窗打开失败，请检查悬浮窗权限")
        }
    }

    private fun ensureOverlayPermission(): Boolean {
        if (RecorderController.canDrawOverlays(this)) return true
        toast("录制器需要先授予悬浮窗权限")
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (_: Exception) {
                toast("请在系统设置中手动允许悬浮窗权限")
            }
        }
        return false
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = ComponentName(this, AutoClickAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabledServices.split(":").any {
            ComponentName.unflattenFromString(it) == expected
        }
    }

    private fun togglePlay(script: RecordScript) {
        val service = AutoClickAccessibilityService.instance
        if (service?.isRunning == true) {
            service.stopTask()
            return
        }
        if (!isAccessibilityEnabled()) {
            toast("请先开启辅助功能权限")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        if (script.actions.isEmpty()) {
            toast("脚本还没有动作，点脚本行打开录制窗先录制")
            return
        }
        if (service == null) {
            toast("辅助功能服务尚未连接，请稍后重试")
            return
        }
        // 有悬浮窗权限时顺带打开录制窗，方便在目标应用里停止
        if (RecorderController.canDrawOverlays(this) &&
            !RecorderController.isPanelShowing
        ) {
            RecorderController.showPanel(this, script)
        }
        service.startScript(script)
    }

    private fun editScript(script: RecordScript) {
        val input = EditText(this).apply {
            hint = "脚本名称"
            setText(script.name)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("编辑脚本")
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

    private fun scheduleScript(script: RecordScript) {
        if (!isAccessibilityEnabled()) {
            toast("请先开启辅助功能权限")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        if (script.actions.isEmpty()) {
            toast("脚本还没有动作，先录制再设定时")
            return
        }
        if (!AlarmScheduler.canScheduleExact(this)) {
            toast("请允许本应用使用精确闹钟")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (_: Exception) {
                    toast("请在系统设置中手动允许精确闹钟")
                }
            }
            return
        }
        val now = Calendar.getInstance()
        TimePickerDialog(
            this,
            { _, hour, minute ->
                val time = AlarmScheduler.scheduleNextFromPicker(this, hour, minute)
                if (AlarmScheduler.scheduleAt(this, time, script.id)) {
                    binding.statusText.text =
                        "已设置定时：${formatTime(time)} 执行「${script.name}」"
                    toast("定时任务已设置")
                } else {
                    toast("定时任务设置失败")
                }
            },
            now.get(Calendar.HOUR_OF_DAY),
            now.get(Calendar.MINUTE),
            true
        ).show()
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
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(time))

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
                val running = AutoClickAccessibilityService.instance?.isRunning == true
                itemBinding.playScriptButton.setImageResource(
                    if (running) R.drawable.ic_pause else R.drawable.ic_play
                )
                itemBinding.playScriptButton.setColorFilter(
                    if (running) UiStyle.DANGER else UiStyle.PRIMARY_DARK
                )
                itemBinding.playScriptButton.setOnClickListener { togglePlay(script) }
                itemBinding.editScriptButton.setOnClickListener { editScript(script) }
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
