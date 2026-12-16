package com.example.autoclicker

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import com.example.autoclicker.databinding.ActivityMainBinding
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var binding: ActivityMainBinding
    private val steps = mutableListOf<ClickStep>()
    private lateinit var stepAdapter: StepAdapter
    private val log = StringBuilder()
    private var receiverRegistered = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val message = intent?.getStringExtra(
                AutoClickAccessibilityService.EXTRA_STATUS
            )
            if (!message.isNullOrBlank()) {
                appendStatus(message)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        loadSavedConfig()
        setupStepList()
        setupButtons()
        requestNotificationPermissionIfNeeded()
        registerStatusReceiver()
        updateAccessibilityStatus()
        updateScheduleStatus()
        updateOverlayStatus()
    }

    private fun loadSavedConfig() {
        val config = Prefs.loadConfig(this)
        binding.intervalInput.setText(config.intervalMs.toString())
        binding.durationInput.setText(config.durationMs.toString())
        binding.loopInput.setText(config.loopCount.toString())
        binding.radiusInput.setText(formatFloat(config.randomRadiusDp))
        steps.clear()
        steps.addAll(config.steps)
        binding.showMarkersCheckbox.isChecked = Prefs.getShowMarkers(this)
    }

    private fun setupStepList() {
        stepAdapter = StepAdapter(
            steps = steps,
            onMoveUp = { position ->
                if (position > 0) {
                    Collections.swap(steps, position, position - 1)
                    stepAdapter.notifyDataSetChanged()
                    onStepsChanged()
                }
            },
            onMoveDown = { position ->
                if (position < steps.lastIndex) {
                    Collections.swap(steps, position, position + 1)
                    stepAdapter.notifyDataSetChanged()
                    onStepsChanged()
                }
            },
            onDelete = { position ->
                if (position in steps.indices) {
                    steps.removeAt(position)
                    stepAdapter.notifyDataSetChanged()
                    onStepsChanged()
                }
            }
        )
        binding.stepsList.adapter = stepAdapter
    }

    private fun setupButtons() {
        binding.enableAccessibilityButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.batteryButton.setOnClickListener {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }

        binding.addStepButton.setOnClickListener {
            val intent = Intent(this, PositionPickerActivity::class.java)
            startActivityForResult(intent, REQUEST_PICK_POSITION)
        }

        binding.clearStepsButton.setOnClickListener {
            steps.clear()
            stepAdapter.notifyDataSetChanged()
            onStepsChanged()
            appendStatus("已清空全部步骤")
        }

        binding.startButton.setOnClickListener {
            startTask()
        }

        binding.stopButton.setOnClickListener {
            val service = AutoClickAccessibilityService.instance
            if (service == null) {
                appendStatus("辅助功能服务未运行")
            } else {
                service.stopTask()
            }
        }

        binding.overlayPermissionButton.setOnClickListener {
            openOverlayPermissionSettings()
        }

        binding.toggleOverlayButton.setOnClickListener {
            toggleOverlayControl()
        }

        binding.showMarkersCheckbox.setOnCheckedChangeListener { _, isChecked ->
            Prefs.saveShowMarkers(this, isChecked)
            if (isChecked && !OverlayController.canDrawOverlays(this)) {
                toast("显示点位标记需要悬浮窗权限")
                openOverlayPermissionSettings()
            }
            OverlayController.refreshMarkers(this)
        }

        binding.scheduleButton.setOnClickListener {
            scheduleTask()
        }

        binding.cancelScheduleButton.setOnClickListener {
            AlarmScheduler.cancel(this)
            appendStatus("已取消定时任务")
        }
    }

    private fun startTask() {
        if (!isAccessibilityEnabled()) {
            toast("请先开启辅助功能权限")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }

        val config = saveCurrentConfig()
        normalizeInputs(config)
        if (config.steps.isEmpty()) {
            toast("请先添加至少一个点击步骤")
            return
        }

        val service = AutoClickAccessibilityService.instance
        if (service == null) {
            toast("辅助功能服务尚未连接，请稍后重试")
            return
        }

        service.startTask(config)
    }

    private fun scheduleTask() {
        if (!isAccessibilityEnabled()) {
            toast("请先开启辅助功能权限")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }

        val config = saveCurrentConfig()
        if (config.steps.isEmpty()) {
            toast("请先添加至少一个点击步骤")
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

        val time = AlarmScheduler.scheduleNextFromPicker(
            this,
            binding.timePicker.hour,
            binding.timePicker.minute
        )

        if (AlarmScheduler.scheduleAt(this, time)) {
            appendStatus("已设置定时开始：${formatTime(time)}")
            toast("定时任务已设置")
        } else {
            toast("定时任务设置失败")
        }
    }

    private fun saveCurrentConfig(): TaskConfig {
        val interval = binding.intervalInput.text.toString()
            .toLongOrNull()
            ?.coerceIn(50L, 3_600_000L)
            ?: 1000L

        val duration = binding.durationInput.text.toString()
            .toLongOrNull()
            ?.coerceIn(20L, 60_000L)
            ?: 80L

        val loop = binding.loopInput.text.toString()
            .toIntOrNull()
            ?.coerceIn(0, 1_000_000)
            ?: 1

        val radius = binding.radiusInput.text.toString()
            .toFloatOrNull()
            ?.coerceIn(0f, 200f)
            ?: 0f

        val config = TaskConfig(
            intervalMs = interval,
            durationMs = duration,
            loopCount = loop,
            randomRadiusDp = radius,
            steps = steps.toList()
        )
        Prefs.saveConfig(this, config)
        return config
    }

    private fun onStepsChanged() {
        saveCurrentConfig()
        OverlayController.refreshMarkers(this)
    }

    /** 把超出范围被修正的参数回填到输入框，让用户看到实际生效值。 */
    private fun normalizeInputs(config: TaskConfig) {
        binding.intervalInput.setText(config.intervalMs.toString())
        binding.durationInput.setText(config.durationMs.toString())
        binding.loopInput.setText(config.loopCount.toString())
        binding.radiusInput.setText(formatFloat(config.randomRadiusDp))
    }

    private fun openOverlayPermissionSettings() {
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
    }

    private fun toggleOverlayControl() {
        if (OverlayController.isControlShowing) {
            OverlayController.hideControl()
            updateOverlayStatus()
            return
        }
        // 先保存当前参数，悬浮窗点开始时读的是已保存配置
        normalizeInputs(saveCurrentConfig())
        if (!OverlayController.canDrawOverlays(this)) {
            toast("悬浮窗需要先授予悬浮窗权限")
            openOverlayPermissionSettings()
            return
        }
        if (OverlayController.showControl(this)) {
            OverlayController.refreshMarkers(this)
            appendStatus("悬浮窗已显示，可切换到目标应用后点开始")
        } else {
            toast("悬浮窗显示失败，请检查悬浮窗权限")
        }
        updateOverlayStatus()
    }

    private fun updateOverlayStatus() {
        val granted = OverlayController.canDrawOverlays(this)
        binding.overlayStatus.text = if (granted) {
            "悬浮窗权限：已授予"
        } else {
            "悬浮窗权限：未授予（标记和悬浮控制窗需要）"
        }
        binding.toggleOverlayButton.text = if (OverlayController.isControlShowing) {
            "隐藏悬浮控制窗"
        } else {
            "显示悬浮控制窗"
        }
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

    private fun updateAccessibilityStatus() {
        val enabled = isAccessibilityEnabled()
        val connected = AutoClickAccessibilityService.instance != null
        binding.accessibilityStatus.text = when {
            enabled && connected -> "辅助功能状态：已开启并连接"
            enabled -> "辅助功能状态：已开启，等待服务连接"
            else -> "辅助功能状态：未开启"
        }
    }

    private fun updateScheduleStatus() {
        val scheduledAt = Prefs.getScheduledAt(this)
        if (scheduledAt > System.currentTimeMillis() && log.isEmpty()) {
            binding.statusText.text = "状态：已设置定时 ${formatTime(scheduledAt)}"
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQUEST_NOTIFICATIONS
                )
            }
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

    private fun appendStatus(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        log.append("[$time] $message\n")
        if (log.length > 8000) {
            log.delete(0, log.length - 8000)
        }
        binding.statusText.text = log.toString()
    }

    private fun formatFloat(value: Float): String {
        return if (value % 1f == 0f) {
            value.toInt().toString()
        } else {
            value.toString()
        }
    }

    private fun formatTime(time: Long): String {
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(time))
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_PICK_POSITION && resultCode == RESULT_OK) {
            val x = data?.getIntExtra(PositionPickerActivity.EXTRA_X, -1) ?: -1
            val y = data?.getIntExtra(PositionPickerActivity.EXTRA_Y, -1) ?: -1
            if (x >= 0 && y >= 0) {
                steps.add(ClickStep(x, y))
                stepAdapter.notifyDataSetChanged()
                onStepsChanged()
                appendStatus("已添加步骤 ${steps.size}：($x, $y)")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateAccessibilityStatus()
        updateScheduleStatus()
        updateOverlayStatus()
        // 从悬浮窗权限设置页返回后，标记开关开着就立即显示
        OverlayController.refreshMarkers(this)
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            unregisterReceiver(statusReceiver)
            receiverRegistered = false
        }
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_PICK_POSITION = 3001
        private const val REQUEST_NOTIFICATIONS = 3002
    }
}
