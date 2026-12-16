package com.example.autoclicker

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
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
    // 应用内更新进行中（检查或下载）时防重复点击
    private var updateInProgress = false
    // reloadFromPrefs 程序化设置开关时抑制监听，避免误触发提示/跳转设置
    private var suppressSwitchListeners = false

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

        setupStepList()
        setupButtons()
        reloadFromPrefs()
        requestNotificationPermissionIfNeeded()
        registerStatusReceiver()
        // 工具条在悬浮层被 × 关闭时，同步主界面「启动/关闭」按钮
        OverlayController.onToolbarVisibilityChanged = { showing ->
            runOnUiThread { updateLaunchButton(showing) }
        }
        updateLaunchButton(OverlayController.isToolbarShowing)
    }

    /** 从已保存配置刷新步骤列表、参数摘要和各状态行。 */
    private fun reloadFromPrefs() {
        val config = Prefs.loadConfig(this)
        steps.clear()
        steps.addAll(config.steps)
        if (::stepAdapter.isInitialized) {
            stepAdapter.notifyDataSetChanged()
        }
        binding.paramsSummary.text =
            "当前参数：周期 ${config.intervalMs}MS · 触摸 ${config.durationMs}MS · " +
                "执行 ${if (config.loopCount == 0) "无限" else config.loopCount.toString()} 次 · " +
                "随机距离 ${config.randomRadiusPx}PX（在「设置」里修改）"
        suppressSwitchListeners = true
        binding.showMarkersCheckbox.isChecked = Prefs.getShowMarkers(this)
        binding.crossAppSwitch.isChecked = Prefs.getCrossApp(this)
        suppressSwitchListeners = false
        updateAccessibilityStatus()
        updateScheduleStatus()
        updateOverlayStatus()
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
        binding.launchButton.setOnClickListener { toggleLaunch() }

        binding.settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.menuButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.archiveButton.setOnClickListener {
            startActivity(Intent(this, ArchiveActivity::class.java))
        }
        binding.faqButton.setOnClickListener { showFaq() }
        binding.tabRecorder.setOnClickListener {
            startActivity(Intent(this, RecorderActivity::class.java))
        }
        binding.tabClicker.setOnClickListener { /* 已在点击器页 */ }

        binding.crossAppSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchListeners) return@setOnCheckedChangeListener
            Prefs.saveCrossApp(this, isChecked)
            appendStatus(
                if (isChecked) "跨应用支持已开启：悬浮工具条在其他应用上方保持显示"
                else "跨应用支持已关闭"
            )
        }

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

        binding.overlayPermissionButton.setOnClickListener {
            openOverlayPermissionSettings()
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

        binding.showMarkersCheckbox.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchListeners) return@setOnCheckedChangeListener
            Prefs.saveShowMarkers(this, isChecked)
            if (isChecked && !OverlayController.canDrawOverlays(this)) {
                toast("显示点位标记需要悬浮窗权限")
                openOverlayPermissionSettings()
            }
            OverlayController.refreshMarkers(this)
        }

        binding.startButton.setOnClickListener { startTaskInApp() }

        binding.stopButton.setOnClickListener {
            val service = AutoClickAccessibilityService.instance
            if (service == null) {
                appendStatus("辅助功能服务未运行")
            } else {
                service.stopTask()
            }
        }

        binding.scheduleButton.setOnClickListener { scheduleTask() }

        binding.cancelScheduleButton.setOnClickListener {
            AlarmScheduler.cancel(this)
            appendStatus("已取消定时任务")
        }

        binding.versionText.text = "当前版本：${AppUpdater.currentVersionName(this)}"
        binding.checkUpdateButton.setOnClickListener { checkForUpdate() }
    }

    /** 检查 GitHub 最新 Release；有新版弹窗确认后下载并会话安装。 */
    private fun checkForUpdate() {
        if (updateInProgress) return
        updateInProgress = true
        binding.checkUpdateButton.isEnabled = false
        binding.updateStatus.text = "正在检查更新…"
        Thread {
            val result = AppUpdater.checkForUpdate(this)
            runOnUiThread {
                when (result) {
                    is AppUpdater.CheckResult.UpToDate -> {
                        finishUpdateFlow()
                        val latest = result.latestTag?.let { "（仓库最新 $it）" } ?: ""
                        binding.updateStatus.text =
                            "已是最新版：当前 ${AppUpdater.currentVersionName(this)}$latest"
                        toast("已是最新版")
                    }
                    is AppUpdater.CheckResult.Failed -> {
                        finishUpdateFlow()
                        binding.updateStatus.text = result.message
                        toast(result.message)
                    }
                    is AppUpdater.CheckResult.UpdateAvailable -> {
                        // 保持 updateInProgress，弹窗确认/取消后再释放
                        showUpdateDialog(result.release)
                    }
                }
            }
        }.start()
    }

    private fun showUpdateDialog(release: AppUpdater.ReleaseInfo) {
        val sizeText = if (release.assetSizeBytes > 0) {
            "，约 ${"%.1f".format(release.assetSizeBytes / 1024.0 / 1024.0)} MB"
        } else {
            ""
        }
        val notes = release.notes.take(500)
        binding.updateStatus.text = "发现新版 ${release.tagName}$sizeText"
        AlertDialog.Builder(this)
            .setTitle("发现新版 ${release.tagName}")
            .setMessage(
                "当前版本 ${AppUpdater.currentVersionName(this)}，新版 ${release.versionName}$sizeText。" +
                    if (notes.isNotBlank()) "\n\n更新说明：\n$notes" else ""
            )
            .setPositiveButton("下载并安装") { _, _ -> downloadAndInstall(release) }
            .setNegativeButton("取消") { _, _ ->
                finishUpdateFlow()
                binding.updateStatus.text = "已取消更新（新版 ${release.tagName} 可用）"
            }
            .setOnCancelListener {
                finishUpdateFlow()
                binding.updateStatus.text = "已取消更新（新版 ${release.tagName} 可用）"
            }
            .show()
    }

    private fun downloadAndInstall(release: AppUpdater.ReleaseInfo) {
        // 会话安装需要先允许本应用「安装未知应用」
        if (!packageManager.canRequestPackageInstalls()) {
            finishUpdateFlow()
            binding.updateStatus.text =
                "请先允许本应用安装未知应用，再点「检查更新」下载新版"
            AlertDialog.Builder(this)
                .setTitle("需要安装权限")
                .setMessage(
                    "应用内更新需要允许「任务自动点击器」安装未知应用。" +
                        "点「去设置」打开系统页面并开启，回来再点「检查更新」即可。"
                )
                .setPositiveButton("去设置") { _, _ -> openInstallPermissionSettings() }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        binding.updateProgress.visibility = android.view.View.VISIBLE
        binding.updateProgress.progress = 0
        binding.updateStatus.text = "正在下载新版 ${release.tagName}…"
        Thread {
            try {
                var lastPercent = -1
                val apk = AppUpdater.downloadApk(this, release) { downloaded, total ->
                    val percent = if (total > 0) {
                        ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                    } else {
                        -1
                    }
                    if (percent != lastPercent) {
                        lastPercent = percent
                        runOnUiThread {
                            if (percent >= 0) {
                                binding.updateProgress.isIndeterminate = false
                                binding.updateProgress.progress = percent
                                binding.updateStatus.text = "正在下载新版 ${release.tagName}… $percent%"
                            } else {
                                binding.updateProgress.isIndeterminate = true
                                binding.updateStatus.text =
                                    "正在下载新版 ${release.tagName}… 已下载 ${downloaded / 1024} KB"
                            }
                        }
                    }
                }
                val verifyError = AppUpdater.verifyApk(this, apk)
                if (verifyError != null) {
                    runOnUiThread {
                        finishUpdateFlow()
                        binding.updateStatus.text = verifyError
                        toast(verifyError)
                    }
                    return@Thread
                }
                val installError = AppUpdater.installApk(this, apk)
                runOnUiThread {
                    finishUpdateFlow()
                    if (installError == null) {
                        binding.updateStatus.text = "下载完成，请在系统弹窗中确认安装新版"
                        appendStatus("新版 ${release.tagName} 已下载，等待系统安装确认")
                    } else {
                        binding.updateStatus.text = installError
                        toast(installError)
                    }
                }
            } catch (e: Exception) {
                val message = e.message ?: "下载失败"
                runOnUiThread {
                    finishUpdateFlow()
                    binding.updateStatus.text = message
                    toast(message)
                }
            }
        }.start()
    }

    private fun finishUpdateFlow() {
        updateInProgress = false
        binding.checkUpdateButton.isEnabled = true
        binding.updateProgress.visibility = android.view.View.GONE
        binding.updateProgress.isIndeterminate = false
    }

    private fun openInstallPermissionSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES))
            } catch (_: Exception) {
                toast("请在系统设置中手动允许本应用安装未知应用")
            }
        }
    }

    /** 「启动」显示悬浮工具条+准星标记；「关闭」收起（同时停任务）。 */
    private fun toggleLaunch() {
        if (OverlayController.isToolbarShowing) {
            AutoClickAccessibilityService.instance?.stopTask()
            OverlayController.hideToolbar()
            appendStatus("悬浮工具条已关闭")
            return
        }
        if (!isAccessibilityEnabled()) {
            toast("请先开启辅助功能权限")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        if (!OverlayController.canDrawOverlays(this)) {
            toast("启动悬浮工具条需要先授予悬浮窗权限")
            openOverlayPermissionSettings()
            return
        }
        if (OverlayController.showToolbar(this)) {
            appendStatus("悬浮工具条已显示：加号添加点位，拖动准星定位，播放按钮开始执行")
        } else {
            toast("悬浮工具条显示失败，请检查悬浮窗权限")
        }
        updateLaunchButton(OverlayController.isToolbarShowing)
    }

    private fun updateLaunchButton(showing: Boolean) {
        binding.launchButton.text = if (showing) "关闭" else "启动"
        binding.launchButton.setBackgroundResource(
            if (showing) R.drawable.btn_red else R.drawable.btn_green
        )
    }

    private fun showFaq() {
        AlertDialog.Builder(this)
            .setTitle("常见问题")
            .setMessage(
                "1. 点「启动」没反应？\n" +
                    "先确认辅助功能已开启、悬浮窗权限已授予（本页「权限」区有状态和入口）。\n\n" +
                    "2. 辅助功能开关是灰的？\n" +
                    "侧载应用受「受限设置」限制：系统设置 → 应用 → 任务自动点击器 → " +
                    "权限管理 → 右上角菜单 →「允许应用获取权限」，再回辅助功能开启。\n\n" +
                    "3. 怎么添加和调整点位？\n" +
                    "启动后点工具条的加号增加编号准星，拖动准星到目标位置松手即保存；" +
                    "减号删除最后一个点位；眼睛图标显示/隐藏标记；拖动图标移动工具条。\n\n" +
                    "4. 点位点不准？\n" +
                    "坐标是屏幕绝对坐标，横竖屏切换或改显示大小后要重新拖准星定位；" +
                    "随机距离设为 0 可精确点击。\n\n" +
                    "5. 定时到点没执行？\n" +
                    "定时执行需要亮屏解锁，并把本应用加入电池优化白名单/允许自启动。\n\n" +
                    "6. 工具条在其他应用里不见了？\n" +
                    "确认「跨应用支持」已开启、悬浮窗权限没被系统收回；" +
                    "部分国产 ROM 还要在系统管家允许「显示在其他应用上层」。\n\n" +
                    "7. 录制时目标应用为什么没反应？\n" +
                    "录制层会拦截触摸只做记录，不会传到目标应用（同类录制器通病）；" +
                    "停止录制并保存后，点播放才会按轨迹和间隔回放。\n\n" +
                    "8. 怎么更新到新版？\n" +
                    "主界面「应用更新」点「检查更新」，有新版会下载并弹系统安装确认。" +
                    "首次更新需按提示允许本应用「安装未知应用」。更新走系统会话安装，" +
                    "不会触发受限设置，点位和脚本数据保留。"
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun startTaskInApp() {
        if (!isAccessibilityEnabled()) {
            toast("请先开启辅助功能权限")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        val config = Prefs.loadConfig(this)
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
        val config = Prefs.loadConfig(this)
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

    private fun onStepsChanged() {
        Prefs.saveSteps(this, steps.toList())
        OverlayController.refreshMarkers(this)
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

    private fun updateOverlayStatus() {
        val granted = OverlayController.canDrawOverlays(this)
        binding.overlayStatus.text = if (granted) {
            "悬浮窗权限：已授予"
        } else {
            "悬浮窗权限：未授予（工具条和点位标记需要）"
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
        // 设置页/存档页/悬浮层可能改过配置与点位，回来统一刷新
        reloadFromPrefs()
        updateLaunchButton(OverlayController.isToolbarShowing)
        if (OverlayController.isToolbarShowing) {
            OverlayController.refreshMarkers(this)
        }
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            unregisterReceiver(statusReceiver)
            receiverRegistered = false
        }
        if (OverlayController.onToolbarVisibilityChanged != null) {
            OverlayController.onToolbarVisibilityChanged = null
        }
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_PICK_POSITION = 3001
        private const val REQUEST_NOTIFICATIONS = 3002
    }
}
