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
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import com.example.autoclicker.databinding.ActivityMainBinding
import com.example.autoclicker.databinding.DialogLogBinding
import com.example.autoclicker.databinding.DialogUpdateBinding
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var binding: ActivityMainBinding
    private var updateBinding: DialogUpdateBinding? = null
    private var logBinding: DialogLogBinding? = null
    private var updateDialog: AlertDialog? = null
    private var logDialog: AlertDialog? = null
    // 定时卡可选的录制器脚本（与 script_spinner 顺序一致）
    private val scheduleScripts = mutableListOf<RecordScript>()
    // 定时卡可选的连点器存档（排在当前配置之后、录制器脚本之前）
    private val scheduleProfiles = mutableListOf<Profile>()
    // 定时启动倒计时每 200ms 刷新（精确到秒，取消/到点后停）
    private val countdownHandler = Handler(Looper.getMainLooper())
    private val countdownRunnable = object : Runnable {
        override fun run() {
            if (updateCountdownText()) {
                countdownHandler.postDelayed(this, 200L)
            } else {
                updateScheduleStatus()
            }
        }
    }
    // 程序化同步时钟浮窗开关状态时抑制监听，避免误触发跳转/提示
    private var suppressClockSwitch = false
    private var receiverRegistered = false
    // 应用内更新进行中（检查或下载）时防重复点击
    private var updateInProgress = false
    // 已下载完成、等待安装的更新包；此时「检查更新」按钮显示为「继续安装」
    private var pendingCachedUpdate: AppUpdater.CachedUpdate? = null
    private val uiSyncHandler = Handler(Looper.getMainLooper())
    private val uiSyncRunnable = object : Runnable {
        override fun run() {
            // 兜底刷新：即使 ROM 丢回调，按钮也会在 1 秒内跟随真实浮窗/任务状态。
            updateLaunchButton(OverlayController.isToolbarShowing)
            uiSyncHandler.postDelayed(this, 1000L)
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val message = intent?.getStringExtra(
                AutoClickAccessibilityService.EXTRA_STATUS
            )
            if (!message.isNullOrBlank()) {
                appendStatus(message)
            }
            runOnUiThread { updateLaunchButton(OverlayController.isToolbarShowing) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupButtons()
        setupSchedulePickers()
        reloadFromPrefs()
        requestNotificationPermissionIfNeeded()
        registerStatusReceiver()
        handleInstallResultIntent(intent)
        handleMenuIntent(intent)
        // 每次打开软件检查仓库最新 Release：有更高版本先提醒，用户确认后直达最新版、
        // 跳过中间版本；已下载的同版本包复用不重复下载。已是最新版不打扰。
        if (savedInstanceState == null && !intent.hasExtra(EXTRA_OPEN_MENU)) {
            checkForUpdate(showProgressDialog = false)
        }
    }

    /** 录制器三点菜单复用主界面功能时，通过 Intent 指定要打开的面板。 */
    private fun handleMenuIntent(intent: Intent) {
        when (intent.getStringExtra(EXTRA_OPEN_MENU)) {
            MENU_UPDATE -> showUpdateDialog()
            MENU_LOG -> showLogDialog()
            MENU_FAQ -> showFaq()
        }
        intent.removeExtra(EXTRA_OPEN_MENU)
    }

    /** 刷新权限状态、连点器配置、定时任务列表和已设置定时状态。 */
    private fun reloadFromPrefs() {
        updateAccessibilityStatus()
        updateOverlayStatus()
        updatePermissionGating()
        refreshClickerUi()
        reloadScheduleScripts()
        updateScheduleStatus()
        // 同步时钟浮窗开关与实际显示（授权回来自动出现，进程重启自动恢复）
        suppressClockSwitch = true
        binding.clockOverlaySwitch.isChecked = Prefs.getShowClockOverlay(this)
        suppressClockSwitch = false
        ClockOverlayController.sync(this)
    }

    /**
     * 定时卡下拉：连点器当前配置、全部连点器存档、全部录制器脚本，
     * 默认选已定时的那个。选存档时到点用存档的点位/参数执行（1.7.9）。
     */
    private fun reloadScheduleScripts() {
        scheduleScripts.clear()
        scheduleScripts.addAll(ScriptStore.loadScripts(this))
        scheduleProfiles.clear()
        scheduleProfiles.addAll(Prefs.loadProfiles(this))
        fun clickerLabel(prefix: String, steps: List<ClickStep>): String {
            val hidden = steps.count { !it.enabled }
            return "$prefix（${steps.size} 个点位" +
                (if (hidden > 0) "，$hidden 个隐藏" else "") + "）"
        }
        val names = listOf(
            clickerLabel("连点器（当前配置）", Prefs.loadConfig(this).steps)
        ) + scheduleProfiles.map {
            clickerLabel("连点器存档：${it.name}", it.config.steps)
        } + scheduleScripts.map {
            "录制器：${it.name}（${it.actions.size} 个动作）"
        }
        binding.scriptSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            names
        )
        val scheduledId = Prefs.getScheduledScriptId(this)
        val scheduledProfile = Prefs.getScheduledProfileName(this)
        val index = when {
            scheduledId != 0L -> {
                val scriptIndex =
                    scheduleScripts.indexOfFirst { it.id == scheduledId }
                if (scriptIndex >= 0) {
                    1 + scheduleProfiles.size + scriptIndex
                } else {
                    0
                }
            }
            scheduledProfile.isNotBlank() -> {
                val profileIndex =
                    scheduleProfiles.indexOfFirst { it.name == scheduledProfile }
                if (profileIndex >= 0) 1 + profileIndex else 0
            }
            else -> 0
        }
        binding.scriptSpinner.setSelection(index)
    }

    /** 时/分/秒滚轮初始化：默认当前时刻，已有定时则显示定时时刻。 */
    private fun setupSchedulePickers() {
        val scheduledAt = Prefs.getScheduledAt(this)
        val initial = Calendar.getInstance().apply {
            if (scheduledAt > System.currentTimeMillis()) {
                timeInMillis = scheduledAt
            }
        }
        ScheduleUi.setupPicker(
            binding.hourPicker, 23, initial.get(Calendar.HOUR_OF_DAY)
        )
        ScheduleUi.setupPicker(
            binding.minutePicker, 59, initial.get(Calendar.MINUTE)
        )
        ScheduleUi.setupPicker(
            binding.secondPicker, 59, initial.get(Calendar.SECOND)
        )
    }

    private fun setupButtons() {
        // 连点器保留：大按钮启动/关闭悬浮工具条；录制器为独立入口
        binding.launchButton.setOnClickListener { toggleClickerToolbar() }
        binding.settingsButton.setOnClickListener { showClickerSettings() }
        binding.archiveButton.setOnClickListener { showArchives() }
        binding.customUiButton.setOnClickListener { showCustomUi() }
        OverlayController.onToolbarVisibilityChanged = { showing ->
            runOnUiThread { updateLaunchButton(showing) }
        }
        OverlayController.onTaskRunningChanged = { running ->
            runOnUiThread { updateLaunchButton(OverlayController.isToolbarShowing, running) }
        }
        updateLaunchButton(OverlayController.isToolbarShowing)
        binding.menuButton.setOnClickListener { view -> showMoreMenu(view) }
        binding.tabRecorder.setOnClickListener {
            startActivity(Intent(this, RecorderActivity::class.java))
        }
        binding.tabClicker.setOnClickListener { /* 已在连点器页 */ }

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
        binding.clockOverlayPermissionButton.setOnClickListener {
            openOverlayPermissionSettings()
        }
        binding.scheduleAccessibilityButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.welcomePermissionButton.setOnClickListener {
            if (!isAccessibilityEnabled()) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } else {
                openOverlayPermissionSettings()
            }
        }
        binding.welcomeGuideButton.setOnClickListener { showWelcomeGuide() }
        binding.welcomeCustomUiButton.setOnClickListener { showCustomUi() }
        binding.welcomeFaqButton.setOnClickListener { showFaq() }
        binding.welcomeCrossAppSwitch.isChecked = Prefs.getCrossApp(this)
        binding.welcomeCrossAppSwitch.setOnCheckedChangeListener { _, checked ->
            Prefs.saveCrossApp(this, checked)
        }

        binding.clockOverlaySwitch.setOnCheckedChangeListener { _, checked ->
            if (!suppressClockSwitch) {
                onClockOverlayToggled(checked)
            }
        }

        binding.scheduleButton.setOnClickListener { scheduleTask() }

        binding.cancelScheduleButton.setOnClickListener {
            AlarmScheduler.cancel(this)
            appendStatus("已取消定时任务")
            updateScheduleStatus()
        }

    }

    private fun showMoreMenu(anchor: View) {
        MenuHelper.showMoreMenu(this, anchor, ::showUpdateDialog, ::showLogDialog)
    }

    private fun showUpdateDialog(cached: AppUpdater.CachedUpdate? = null) {
        if (updateDialog?.isShowing == true) return
        val dialogBinding = DialogUpdateBinding.inflate(layoutInflater)
        updateBinding = dialogBinding
        dialogBinding.versionText.text = "当前版本：${AppUpdater.currentVersionName(this)}"
        dialogBinding.checkUpdateButton.setOnClickListener {
            // 一律对比仓库最新版本，跳过中间版本；同版本更新包已下载则自动复用
            checkForUpdate()
        }
        updateDialog = AlertDialog.Builder(this)
            .setView(dialogBinding.root)
            .setPositiveButton("关闭", null)
            .create()
            .also { it.setOnDismissListener { updateBinding = null; updateDialog = null } }
        updateDialog?.show()
        if (cached != null) {
            applyCachedUpdate(cached)
        } else {
            showCachedUpdateStatus()
        }
    }

    /** 把「检查更新」按钮切换为「继续安装」，并展示已下载版本提示。 */
    private fun applyCachedUpdate(cached: AppUpdater.CachedUpdate) {
        pendingCachedUpdate = cached
        updateBinding?.checkUpdateButton?.text = "继续安装"
        updateBinding?.updateStatus?.text =
            "已下载 v${cached.versionName}，点击「继续安装」直接安装，不用重新下载"
    }

    /** 已有下载完成的更新包时，直接校验并发起安装，不联网、不重复下载。 */
    private fun continueInstall(cached: AppUpdater.CachedUpdate) {
        if (updateInProgress) return
        if (!cached.file.isFile) {
            setUpdateAction(null)
            showCachedUpdateStatus()
            return
        }
        updateInProgress = true
        updateBinding?.checkUpdateButton?.isEnabled = false
        installDownloadedApk("v${cached.versionName}", cached.versionName, cached.file)
    }

    private fun showLogDialog() {
        if (logDialog?.isShowing == true) return
        val dialogBinding = DialogLogBinding.inflate(layoutInflater)
        logBinding = dialogBinding
        dialogBinding.statusText.text = AppLog.text().ifBlank { "状态：等待操作" }
        logDialog = AlertDialog.Builder(this)
            .setView(dialogBinding.root)
            .setPositiveButton("关闭", null)
            .create()
            .also {
                it.setOnDismissListener { logBinding = null; logDialog = null }
                it.show()
                dialogBinding.statusScroll.post {
                    dialogBinding.statusScroll.scrollTo(0, dialogBinding.statusText.bottom)
                }
            }
    }


    /**
     * 启动/关闭按钮（1.9.0）：缺无障碍权限或悬浮窗权限时按钮直接隐藏，
     * 两项权限都具备才显示；点「启动」出现浮窗后按钮变红色「关闭」，
     * 点浮窗 × 关闭浮窗并停止连点器后按钮变回绿色「启动」。
     */
    private fun updateLaunchButton(
        showing: Boolean,
        running: Boolean = AutoClickAccessibilityService.instance?.isRunning == true
    ) {
        val ready = isAccessibilityEnabled() && OverlayController.canDrawOverlays(this)
        binding.launchButton.visibility = if (ready) View.VISIBLE else View.GONE
        binding.launchButton.text = when {
            running -> "停止"
            showing -> "关闭"
            else -> "启动"
        }
        binding.launchButton.setBackgroundResource(
            if (showing || running) R.drawable.btn_red else R.drawable.btn_green
        )
        binding.launchButton.contentDescription = when {
            running -> "停止连点器"
            showing -> "关闭连点器悬浮窗"
            else -> "启动连点器"
        }
    }

    /** 启动/关闭连点器悬浮工具条；缺权限直接跳对应授权页。 */
    private fun toggleClickerToolbar() {
        if (AutoClickAccessibilityService.instance?.isRunning == true) {
            AutoClickAccessibilityService.instance?.stopTask()
            appendStatus("连点器已停止")
            updateLaunchButton(OverlayController.isToolbarShowing, false)
            return
        }
        if (OverlayController.isToolbarShowing) {
            OverlayController.hideToolbar()
            appendStatus("连点器悬浮窗已关闭")
            return
        }
        if (!OverlayController.canDrawOverlays(this)) {
            toast("请先授予悬浮窗权限")
            openOverlayPermissionSettings()
            return
        }
        if (!isAccessibilityEnabled()) {
            toast("请先开启辅助功能权限")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        if (OverlayController.showToolbar(this)) {
            appendStatus("连点器已启动：拖动准星定位，点工具条播放")
            toast("连点器已启动")
        } else {
            toast("悬浮窗启动失败，请检查悬浮窗权限")
            openOverlayPermissionSettings()
        }
        updateLaunchButton(OverlayController.isToolbarShowing)
    }

    private fun refreshClickerUi() {
        val config = Prefs.loadConfig(this)
        // 主界面不再展示步骤列表，只留一行参数摘要（步骤在悬浮窗操作）
        binding.clickerSummary.text =
            "${config.steps.size} 个点位 · 周期 ${config.intervalMs}MS · 触摸 ${config.durationMs}MS · " +
                "循环 ${if (config.loopCount == 0) "无限" else config.loopCount.toString()} 次 · " +
                "随机距离 ${config.randomRadiusPx}PX"
        updateLaunchButton(OverlayController.isToolbarShowing)
    }

    /** 自定义 UI（1.7.6）：控件大小、准星大小、皮肤主题色、来电自动停止。 */
    private fun showCustomUi() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, pad)
        }
        fun label(text: String) = TextView(this).apply {
            this.text = text; textSize = 14f; setPadding(0, 18, 0, 6)
        }
        fun choiceRow(current: Int, options: List<String>, onPick: (Int) -> Unit): LinearLayout {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val buttons = mutableListOf<Button>()
            options.forEachIndexed { i, name ->
                val b = Button(this).apply {
                    text = if (i == current) "● $name" else name
                    textSize = 13f
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        onPick(i)
                        buttons.forEachIndexed { j, btn ->
                            btn.text = if (j == i) "● ${options[j]}" else options[j]
                        }
                    }
                }
                buttons.add(b); row.addView(b)
            }
            return row
        }
        // 改动即时生效：已显示的工具条原地重建；没显示则自动打开预览，
        // 不用再重启连点器才看得到效果（1.7.7 修复「自定义 UI 没用」）
        fun applyCustomUiNow(message: String) {
            if (OverlayController.isToolbarShowing) {
                OverlayController.applyCustomUi(this)
            } else if (OverlayController.canDrawOverlays(this)) {
                OverlayController.showToolbar(this)
                updateLaunchButton(OverlayController.isToolbarShowing)
            }
            ClockOverlayController.applyTheme(this)
            toast(message)
        }
        layout.addView(TextView(this).apply {
            text = "改动即时生效，悬浮工具条会自动打开方便预览效果。"
            textSize = 12f; setPadding(0, 8, 0, 0)
        })
        layout.addView(label("悬浮控件按钮大小"))
        layout.addView(choiceRow(Prefs.getControlSize(this), listOf("小", "正常", "大")) {
            Prefs.saveControlSize(this, it)
            applyCustomUiNow("控件大小已生效")
        })
        layout.addView(label("点击准星大小"))
        layout.addView(choiceRow(Prefs.getMarkerSize(this), listOf("小", "正常", "大")) {
            Prefs.saveMarkerSize(this, it)
            applyCustomUiNow("准星大小已生效")
        })
        layout.addView(label("皮肤（主题色）"))
        val themes = listOf(
            "绿色" to 0xFF137A3D.toInt(), "蓝色" to 0xFF1565C0.toInt(),
            "橙色" to 0xFFEF6C00.toInt(), "紫色" to 0xFF6A1B9A.toInt()
        )
        val themeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        themes.forEach { (name, color) ->
            themeRow.addView(Button(this).apply {
                text = name; textSize = 13f; setTextColor(color)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    Prefs.saveThemeColor(this@MainActivity, color)
                    applyCustomUiNow("皮肤已切换为$name")
                }
            })
        }
        layout.addView(themeRow)
        val callSwitch = Switch(this).apply {
            text = "来电自动停止"
            isChecked = Prefs.getStopOnCall(this@MainActivity)
            setPadding(0, 20, 0, 0)
            setOnCheckedChangeListener { _, checked ->
                Prefs.saveStopOnCall(this@MainActivity, checked)
                if (checked && checkSelfPermission(Manifest.permission.READ_PHONE_STATE) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(
                        arrayOf(Manifest.permission.READ_PHONE_STATE), REQUEST_PHONE_STATE
                    )
                    toast("需要电话状态权限才能检测来电，不授权则不生效")
                } else {
                    AutoClickAccessibilityService.instance?.refreshCallListener()
                }
            }
        }
        layout.addView(callSwitch)
        layout.addView(TextView(this).apply {
            text = "开启后任务运行中来电会自动停止。需要电话状态权限；不授权不影响其他功能。"
            textSize = 12f; setPadding(0, 4, 0, 0)
        })
        AlertDialog.Builder(this)
            .setTitle("自定义 UI")
            .setView(ScrollView(this).apply { addView(layout) })
            .setPositiveButton("完成", null)
            .show()
    }

    private fun numberField(label: String, value: Long): Pair<TextView, EditText> {
        val text = TextView(this).apply {
            this.text = label
            textSize = 14f
            setPadding(0, 16, 0, 4)
        }
        val input = EditText(this).apply {
            setText(value.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
        }
        return text to input
    }

    /** 连点器参数设置：周期/触摸/循环/随机距离/滑动时长/偏移纠正 + 快速设置。 */
    private fun showClickerSettings() {
        val config = Prefs.loadConfig(this)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, pad)
        }
        val (intervalLabel, intervalInput) = numberField("点击周期（MS，最小 10）", config.intervalMs)
        val (durationLabel, durationInput) = numberField("触摸时长（MS，最小 20）", config.durationMs)
        val (loopLabel, loopInput) = numberField("循环次数（0 = 无限）", config.loopCount.toLong())
        val (radiusLabel, radiusInput) = numberField("点击位置随机距离（PX）", config.randomRadiusPx.toLong())
        val (swipeLabel, swipeInput) = numberField("滑动持续时间（MS）", config.swipeDurationMs)
        val offsetSwitch = Switch(this).apply {
            text = "点击位置偏移纠正"
            isChecked = config.offsetCorrection
            setPadding(0, 16, 0, 0)
        }
        listOf(
            intervalLabel, intervalInput, durationLabel, durationInput,
            loopLabel, loopInput, radiusLabel, radiusInput,
            swipeLabel, swipeInput, offsetSwitch
        ).forEach { layout.addView(it) }

        // 快速设置：每秒次数换算周期
        val quickLabel = TextView(this).apply {
            text = "快速设置周期"
            textSize = 14f
            setPadding(0, 20, 0, 4)
        }
        layout.addView(quickLabel)
        val quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("每秒1次" to 1000L, "每秒10次" to 100L, "每秒20次" to 50L, "每秒50次" to 20L)
            .forEach { (label, ms) ->
                quickRow.addView(Button(this).apply {
                    text = label
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                    setOnClickListener { intervalInput.setText(ms.toString()) }
                })
            }
        layout.addView(quickRow)

        val scroll = ScrollView(this).apply { addView(layout) }
        AlertDialog.Builder(this)
            .setTitle("连点器设置")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                fun parse(input: EditText, fallback: Long): Long =
                    input.text.toString().trim().toLongOrNull() ?: fallback
                val updated = config.copy(
                    intervalMs = parse(intervalInput, config.intervalMs),
                    durationMs = parse(durationInput, config.durationMs),
                    loopCount = parse(loopInput, config.loopCount.toLong())
                        .coerceIn(0, 1_000_000).toInt(),
                    randomRadiusPx = parse(radiusInput, config.randomRadiusPx.toLong())
                        .coerceIn(0, 1000).toInt(),
                    swipeDurationMs = parse(swipeInput, config.swipeDurationMs),
                    offsetCorrection = offsetSwitch.isChecked
                ).clamped()
                Prefs.saveConfig(this, updated)
                refreshClickerUi()
                appendStatus("连点器设置已保存")
                toast("设置已保存")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 连点器存档：保存当前参数+点位，点存档加载，长按删除。 */
    private fun showArchives() {
        val profiles = Prefs.loadProfiles(this)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, pad)
        }
        val nameInput = EditText(this).apply {
            hint = "新存档名称（留空自动命名）"
            setSingleLine(true)
        }
        layout.addView(nameInput)
        val hint = TextView(this).apply {
            text = if (profiles.isEmpty()) {
                "暂无存档。点「保存当前配置」把当前参数和点位存为一套。"
            } else {
                "点存档加载该套参数和点位，长按删除。"
            }
            textSize = 13f
            setPadding(0, 12, 0, 4)
        }
        layout.addView(hint)
        val scroll = ScrollView(this).apply { addView(layout) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("连点器存档")
            .setView(scroll)
            .setPositiveButton("保存当前点击位置") { _, _ ->
                val name = nameInput.text.toString().trim()
                    .ifBlank { "存档 ${profiles.size + 1}" }
                val existing = profiles.indexOfFirst { it.name == name }
                if (existing >= 0) {
                    profiles[existing] = Profile(name, Prefs.loadConfig(this))
                } else {
                    profiles.add(Profile(name, Prefs.loadConfig(this)))
                }
                Prefs.saveProfiles(this, profiles)
                reloadScheduleScripts()
                toast("已保存存档「$name」")
                appendStatus("已保存连点器存档「$name」")
            }
            .setNeutralButton("另存为") { _, _ ->
                var name = nameInput.text.toString().trim()
                    .ifBlank { "存档 ${profiles.size + 1}" }
                var suffix = 2
                val base = name
                while (profiles.any { it.name == name }) {
                    name = "$base ($suffix)"; suffix++
                }
                profiles.add(Profile(name, Prefs.loadConfig(this)))
                Prefs.saveProfiles(this, profiles)
                reloadScheduleScripts()
                toast("已另存为「$name」")
                appendStatus("已另存连点器存档「$name」")
            }
            .setNegativeButton("关闭", null)
            .create()
        profiles.forEachIndexed { index, profile ->
            val cfg = profile.config
            layout.addView(Button(this).apply {
                text = "${profile.name}（${cfg.steps.size} 点 · 周期 ${cfg.intervalMs}MS）"
                setOnClickListener {
                    Prefs.saveConfig(this@MainActivity, cfg)
                    if (OverlayController.isToolbarShowing) {
                        OverlayController.refreshMarkers(this@MainActivity)
                    }
                    refreshClickerUi()
                    reloadScheduleScripts()
                    toast("已加载存档「${profile.name}」")
                    appendStatus("已加载连点器存档「${profile.name}」")
                    dialog.dismiss()
                }
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("删除存档")
                        .setMessage("确定删除存档「${profile.name}」吗？")
                        .setPositiveButton("删除") { _, _ ->
                            profiles.removeAt(index)
                            Prefs.saveProfiles(this@MainActivity, profiles)
                            reloadScheduleScripts()
                            dialog.dismiss()
                            showArchives()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                    true
                }
            })
        }
        dialog.show()
    }

    /** 同步按钮文案与待安装缓存：有缓存显示「继续安装」，否则显示「检查更新」。 */
    private fun setUpdateAction(cached: AppUpdater.CachedUpdate?) {
        pendingCachedUpdate = cached
        updateBinding?.checkUpdateButton?.text = if (cached == null) "检查更新" else "继续安装"
    }

    /**
     * 打开更新弹窗时若已有下载好的新版更新包（上次退出安装/安装失败留下的），
     * 按钮直接变为「继续安装」，点一下即安装，不用重新下载。
     */
    private fun showCachedUpdateStatus() {
        Thread {
            val cached = AppUpdater.findCachedUpdate(this)
            runOnUiThread {
                if (!updateInProgress && updateDialog?.isShowing == true) {
                    if (cached != null) {
                        applyCachedUpdate(cached)
                    } else {
                        setUpdateAction(null)
                    }
                }
            }
        }.start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInstallResultIntent(intent)
        handleMenuIntent(intent)
    }

    /**
     * 会话安装失败且疑似签名冲突时，InstallResultReceiver 会把主界面
     * 拉到前台并带此标记，这里弹窗引导卸载旧版后重装。
     */
    private fun handleInstallResultIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(
                InstallResultReceiver.EXTRA_SIGNATURE_CONFLICT, false
            ) != true
        ) {
            return
        }
        intent.removeExtra(InstallResultReceiver.EXTRA_SIGNATURE_CONFLICT)
        showUpdateDialog()
        updateBinding?.updateStatus?.text = "安装失败：疑似签名不一致，需卸载旧版后重装新版"
        Thread {
            val cached = AppUpdater.findCachedUpdate(this)
            runOnUiThread {
                showSignatureConflictDialog(cached?.file, cached?.versionName)
            }
        }.start()
    }

    /**
     * 签名不一致引导：说明必须先卸载旧版、数据会丢，
     * 提供「卸载旧版」按钮跳系统卸载页。卸载前先把已下载的
     * 新版安装包另存到下载文件夹（卸载会删应用目录），
     * 卸载后可直接从下载文件夹安装、不用重新下载。
     */
    private fun showSignatureConflictDialog(apk: File?, versionName: String?) {
        val versionText = versionName?.let { " v$it" } ?: ""
        AlertDialog.Builder(this)
            .setTitle("签名不一致，需卸载旧版")
            .setMessage(
                "新版$versionText 与已安装版本的签名不一致，系统不允许覆盖安装。" +
                    "必须先卸载旧版，再安装新版。\n\n" +
                    "注意：卸载会删除点位、脚本、存档等全部数据。" +
                    if (apk != null) {
                        "点「卸载旧版」会先把已下载的新版安装包另存到手机「下载」文件夹，" +
                            "卸载后打开下载文件夹里的安装包即可装新版，不用重新下载。"
                    } else {
                        "卸载后请到 GitHub Release 重新下载新版 APK 安装。"
                    }
            )
            .setPositiveButton("卸载旧版") { _, _ ->
                if (apk != null && versionName != null) {
                    Thread {
                        val saved = AppUpdater.exportApkToDownloads(
                            this, apk, versionName
                        )
                        runOnUiThread {
                            toast(
                                if (saved != null) {
                                    "新版安装包已保存到 $saved，卸载后从那里安装"
                                } else {
                                    "安装包另存失败，卸载后请重新下载新版"
                                }
                            )
                            openUninstallPage()
                        }
                    }.start()
                } else {
                    openUninstallPage()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openUninstallPage() {
        try {
            startActivity(
                Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
            try {
                @Suppress("DEPRECATION")
                startActivity(
                    Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.parse("package:$packageName"))
                )
            } catch (_: Exception) {
                toast("请在系统设置的应用管理里手动卸载本应用")
            }
        }
    }

    /** 检查 GitHub 最新 Release；有新版弹窗确认后下载并会话安装。 */
    private fun checkForUpdate(showProgressDialog: Boolean = true) {
        if (showProgressDialog) showUpdateDialog()
        if (updateInProgress) return
        updateInProgress = true
        updateBinding?.checkUpdateButton?.isEnabled = false
        updateBinding?.updateStatus?.text = "正在检查更新…"
        Thread {
            val result = AppUpdater.checkForUpdate(this)
            // 缓存扫描/校验在子线程做：同版本已下载则复用，
            // 检查失败时本地有已下载新版也可直接安装
            val cachedApk = (result as? AppUpdater.CheckResult.UpdateAvailable)
                ?.let { AppUpdater.cachedApk(this, it.release.versionName) }
            val cachedUpdate = if (result is AppUpdater.CheckResult.Failed) {
                AppUpdater.findCachedUpdate(this)
            } else {
                null
            }
            runOnUiThread {
                when (result) {
                    is AppUpdater.CheckResult.UpToDate -> {
                        finishUpdateFlow()
                        val latest = result.latestTag?.let { "（仓库最新 $it）" } ?: ""
                        updateBinding?.updateStatus?.text =
                            "已是最新版：当前 ${AppUpdater.currentVersionName(this)}$latest"
                        if (showProgressDialog) toast("已是最新版")
                    }
                    is AppUpdater.CheckResult.Failed -> {
                        // 检查失败但本地已有下载好的新版时，直接提供安装
                        val cached = cachedUpdate
                        if (cached != null) {
                            finishUpdateFlow()
                            if (!showProgressDialog) showUpdateDialog()
                            updateBinding?.updateStatus?.text =
                                "已下载 v${cached.versionName}，点击安装（不用重新下载）"
                            showCachedInstallDialog(cached)
                        } else {
                            finishUpdateFlow()
                            updateBinding?.updateStatus?.text = result.message
                            if (showProgressDialog) toast(result.message)
                        }
                    }
                    is AppUpdater.CheckResult.UpdateAvailable -> {
                        // 始终直达仓库最新 Release，但下载前必须由用户确认。
                        finishUpdateFlow()
                        showUpdateConfirmation(result.release, cachedApk)
                    }
                }
            }
        }.start()
    }

    /** 发现新版后先确认，用户点「确认更新」才下载或复用缓存安装。 */
    private fun showUpdateConfirmation(
        release: AppUpdater.ReleaseInfo,
        cachedApk: File?
    ) {
        val notes = release.notes.takeIf { it.isNotBlank() }?.let { "\n\n$it" }.orEmpty()
        val cacheHint = if (cachedApk != null) {
            "\n\n更新包已下载，确认后直接安装，不用重新下载。"
        } else {
            ""
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("发现新版 ${release.tagName}")
            .setMessage("当前版本：${AppUpdater.currentVersionName(this)}$cacheHint$notes")
            .setPositiveButton("确认更新") { _, _ ->
                showUpdateDialog()
                updateBinding?.updateStatus?.text = "已确认，准备更新到 ${release.tagName}…"
                downloadAndInstall(release, cachedApk)
            }
            .setNegativeButton("取消") { _, _ ->
                if (cachedApk != null) {
                    applyCachedUpdate(AppUpdater.CachedUpdate(release.versionName, cachedApk))
                }
                updateBinding?.updateStatus?.text = "已取消更新"
            }
            .setOnCancelListener {
                if (cachedApk != null) {
                    applyCachedUpdate(AppUpdater.CachedUpdate(release.versionName, cachedApk))
                }
                updateBinding?.updateStatus?.text = "已取消更新"
            }
            .create()
        dialog.show()
    }

    /** 检查更新失败但本地有已下载新版时，弹窗直接安装缓存包。 */
    private fun showCachedInstallDialog(cached: AppUpdater.CachedUpdate) {
        AlertDialog.Builder(this)
            .setTitle("已下载 v${cached.versionName}")
            .setMessage(
                "检查更新失败，但本地已有下载好的 v${cached.versionName} 更新包，" +
                    "可直接安装，不用重新下载。"
            )
            .setPositiveButton("继续安装") { _, _ -> continueInstall(cached) }
            .setNegativeButton("取消") { _, _ ->
                finishUpdateFlow()
                applyCachedUpdate(cached)
            }
            .setOnCancelListener {
                finishUpdateFlow()
                applyCachedUpdate(cached)
            }
            .show()
    }

    private fun downloadAndInstall(
        release: AppUpdater.ReleaseInfo,
        cachedApk: File? = null
    ) {
        // 先把最新版更新包准备好（有缓存直接复用），安装权限在
        // installDownloadedApk 里检查；即使缺权限也不会白重下更新包。
        if (cachedApk != null) {
            // 已有同版本下载包：跳过下载，直接校验签名并安装
            installDownloadedApk(release.tagName, release.versionName, cachedApk)
            return
        }
        updateBinding?.updateProgress?.visibility = android.view.View.VISIBLE
        updateBinding?.updateProgress?.progress = 0
        updateBinding?.updateStatus?.text = "正在下载新版 ${release.tagName}…"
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
                                updateBinding?.updateProgress?.isIndeterminate = false
                                updateBinding?.updateProgress?.progress = percent
                                updateBinding?.updateStatus?.text = "正在下载新版 ${release.tagName}… $percent%"
                            } else {
                                updateBinding?.updateProgress?.isIndeterminate = true
                                updateBinding?.updateStatus?.text =
                                    "正在下载新版 ${release.tagName}… 已下载 ${downloaded / 1024} KB"
                            }
                        }
                    }
                }
                runOnUiThread {
                    installDownloadedApk(release.tagName, release.versionName, apk)
                }
            } catch (e: Exception) {
                val message = e.message ?: "下载失败"
                runOnUiThread {
                    finishUpdateFlow()
                    updateBinding?.updateStatus?.text = message
                    toast(message)
                }
            }
        }.start()
    }

    /**
     * 安装已下载好的更新包（新下载或缓存复用都走这里）：
     * 先校验包名/版本，再比对签名——签名不一致时弹窗引导卸载旧版，
     * 不白白发起必失败的覆盖安装；同签名才发起会话安装。
     * 安装未完成（退出系统安装界面/失败）时更新包保留在应用目录，
     * 按钮变为「继续安装」，点一下即可直接复用安装。
     */
    private fun installDownloadedApk(tagName: String, versionName: String, apk: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            finishUpdateFlow()
            applyCachedUpdate(AppUpdater.CachedUpdate(versionName, apk))
            updateBinding?.updateStatus?.text =
                "已下载 v$versionName，请先允许本应用安装未知应用，" +
                    "再点「继续安装」直接安装"
            AlertDialog.Builder(this)
                .setTitle("需要安装权限")
                .setMessage(
                    "应用内更新需要允许「任务自动点击器」安装未知应用。" +
                        "更新包已下载保留，点「去设置」开启后回来再点「继续安装」" +
                        "即可直接安装，不用重新下载。"
                )
                .setPositiveButton("去设置") { _, _ -> openInstallPermissionSettings() }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        updateBinding?.checkUpdateButton?.isEnabled = false
        updateBinding?.updateStatus?.text = "已下载 v$versionName，正在准备安装…"
        Thread {
            val verifyError = AppUpdater.verifyApk(this, apk)
            val sameSignature = if (verifyError == null) {
                AppUpdater.hasSameSignature(this, apk)
            } else {
                null
            }
            val installError = if (verifyError == null && sameSignature != false) {
                AppUpdater.installApk(this, apk)
            } else {
                null
            }
            runOnUiThread {
                finishUpdateFlow()
                if (apk.isFile) {
                    applyCachedUpdate(AppUpdater.CachedUpdate(versionName, apk))
                }
                when {
                    verifyError != null -> {
                        updateBinding?.updateStatus?.text = verifyError
                        toast(verifyError)
                    }
                    sameSignature == false -> {
                        updateBinding?.updateStatus?.text =
                            "签名不一致：需卸载旧版后重装 v$versionName"
                        showSignatureConflictDialog(apk, versionName)
                    }
                    installError == null -> {
                        updateBinding?.updateStatus?.text =
                            "已下载 v$versionName，请在系统弹窗中确认安装"
                        appendStatus("新版 $tagName 已下载，等待系统安装确认")
                    }
                    else -> {
                        updateBinding?.updateStatus?.text =
                            "$installError（更新包已保留，点「继续安装」可直接重试安装）"
                        toast(installError)
                    }
                }
            }
        }.start()
    }

    private fun finishUpdateFlow() {
        updateInProgress = false
        setUpdateAction(null)
        if (updateBinding == null) return
        updateBinding?.checkUpdateButton?.isEnabled = true
        updateBinding?.updateProgress?.visibility = android.view.View.GONE
        updateBinding?.updateProgress?.isIndeterminate = false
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

    private fun showFaq() {
        MenuHelper.showFaq(this)
    }

    /**
     * 主界面定时卡：选录制器脚本 + 时/分/秒（精确到秒），
     * 复用精确闹钟机制；今天该时刻已过自动顺延到明天。
     */
    private fun scheduleTask() {
        if (!isAccessibilityEnabled()) {
            toast("请先开启辅助功能权限")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        // 下拉顺序：连点器当前配置、连点器存档、录制器脚本。
        // 选存档时到点用存档的点位/参数执行（1.7.9）。
        val position = binding.scriptSpinner.selectedItemPosition
        val profile = if (position in 1..scheduleProfiles.size) {
            scheduleProfiles.getOrNull(position - 1)
        } else {
            null
        }
        val scriptPosition = position - 1 - scheduleProfiles.size
        val script = if (scriptPosition >= 0) {
            scheduleScripts.getOrNull(scriptPosition)
        } else {
            null
        }
        if (position > scheduleProfiles.size && script == null) {
            toast("脚本不存在，请重新选择")
            return
        }
        val clickerConfig = profile?.config ?: Prefs.loadConfig(this)
        val clickerLabel = if (profile != null) {
            "连点器存档「${profile.name}」"
        } else {
            "连点器"
        }
        if (script == null && clickerConfig.steps.isEmpty()) {
            toast("$clickerLabel 还没有点位，先添加点位")
            return
        }
        if (script == null && clickerConfig.steps.none { it.enabled }) {
            toast("$clickerLabel 点位全部已隐藏，恢复显示后再设定时")
            return
        }
        if (script != null && script.actions.isEmpty()) {
            toast("脚本「${script.name}」还没有动作，先录制或手动添加")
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
            binding.hourPicker.value,
            binding.minutePicker.value,
            binding.secondPicker.value
        )
        val taskName = script?.name ?: clickerLabel
        if (AlarmScheduler.scheduleAt(
                this,
                time,
                script?.id ?: 0L,
                profile?.name ?: ""
            )
        ) {
            appendStatus("已设置定时开始：${formatTime(time)} 执行「$taskName」")
            toast("定时任务已设置")
            updateScheduleStatus()
        } else {
            toast("定时任务设置失败")
        }
    }

    /**
     * 当前时间浮窗开关：状态持久化；开启缺悬浮窗权限时跳授权页，
     * 授权回来 onResume 的 sync() 会自动显示；关闭立即移除。
     */
    private fun onClockOverlayToggled(checked: Boolean) {
        Prefs.saveShowClockOverlay(this, checked)
        if (!checked) {
            ClockOverlayController.hide()
            appendStatus("当前时间浮窗已关闭")
            return
        }
        if (!OverlayController.canDrawOverlays(this)) {
            toast("请先授予悬浮窗权限，授权后时间浮窗自动显示")
            openOverlayPermissionSettings()
            return
        }
        if (ClockOverlayController.show(this)) {
            appendStatus("当前时间浮窗已开启，可拖动位置")
        } else {
            toast("时间浮窗启动失败，请检查悬浮窗权限")
            openOverlayPermissionSettings()
        }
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

    private fun showWelcomeGuide() {
        AlertDialog.Builder(this)
            .setTitle("新手指南")
            .setMessage("1. 点本页权限按钮，前往系统设置开启辅助功能；按提示再授予悬浮窗权限。\n\n2. 回到连点器点「启动」，拖动准星到需要点击的位置。\n\n3. 点悬浮工具条首按钮开始，停止时该按钮显示停止方块；点 × 直接关闭并停止。\n\n4. 录制器可新建脚本，录制手势或手动添加点击、滑动步骤；点「启动」打开脚本浮窗后，在对应小浮窗内启停，同一时间只运行一个脚本。")
            .setPositiveButton("知道了", null)
            .show()
    }

    /** 无权限时显示简洁欢迎页；两项权限齐备后恢复完整功能页。 */
    private fun updatePermissionGating() {
        val overlayGranted = OverlayController.canDrawOverlays(this)
        val accessibilityEnabled = isAccessibilityEnabled()
        val ready = overlayGranted && accessibilityEnabled
        binding.welcomePanel.visibility = if (ready) View.GONE else View.VISIBLE
        binding.clickerContent.visibility = if (ready) View.VISIBLE else View.GONE
        binding.welcomePermissionButton.text = if (accessibilityEnabled) {
            "授予悬浮窗权限"
        } else {
            "设置辅助功能权限"
        }
        binding.clockCard.visibility = if (overlayGranted) View.VISIBLE else View.GONE
        binding.clockOverlayPermissionButton.visibility =
            if (overlayGranted) View.GONE else View.VISIBLE
        binding.scheduleCard.visibility =
            if (accessibilityEnabled) View.VISIBLE else View.GONE
        binding.scheduleAccessibilityButton.visibility =
            if (accessibilityEnabled) View.GONE else View.VISIBLE
        updateLaunchButton(OverlayController.isToolbarShowing)
    }

    private fun updateOverlayStatus() {
        val granted = OverlayController.canDrawOverlays(this)
        binding.overlayStatus.text = if (granted) {
            "悬浮窗权限：已授予"
        } else {
            "悬浮窗权限：未授予（录制窗和动作标记需要）"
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
        val scriptId = Prefs.getScheduledScriptId(this)
        val profileName = Prefs.getScheduledProfileName(this)
        binding.scheduleStatus.text = when {
            scheduledAt > System.currentTimeMillis() && scriptId != 0L -> {
                val name = scheduleScripts.firstOrNull { it.id == scriptId }?.name
                    ?: ScriptStore.findScript(this, scriptId)?.name
                    ?: "脚本"
                "已设置定时：${formatTime(scheduledAt)} 执行「$name」" +
                    "（同一时刻只保留一个定时）"
            }
            scheduledAt > System.currentTimeMillis() && profileName.isNotBlank() ->
                "已设置定时：${formatTime(scheduledAt)} " +
                    "执行「连点器存档：$profileName」" +
                    "（同一时刻只保留一个定时）"
            scheduledAt > System.currentTimeMillis() ->
                "已设置定时：${formatTime(scheduledAt)} 执行「连点器」" +
                    "（同一时刻只保留一个定时）"
            else ->
                "未设置定时；今天该时刻已过则顺延到明天，定时执行需要亮屏解锁。"
        }
        // 定时卡顶部启动倒计时（1.7.9）：有定时显示并每秒刷新，
        // 取消定时/到点后消失
        countdownHandler.removeCallbacks(countdownRunnable)
        if (scheduledAt > System.currentTimeMillis()) {
            binding.scheduleCountdown.visibility = View.VISIBLE
            updateCountdownText()
            countdownHandler.postDelayed(countdownRunnable, 200L)
        } else {
            binding.scheduleCountdown.visibility = View.GONE
        }
    }

    /** 刷新倒计时文本；返回 false 表示已到点/无定时。 */
    private fun updateCountdownText(): Boolean {
        val remaining = Prefs.getScheduledAt(this) - System.currentTimeMillis()
        if (remaining <= 0L) {
            binding.scheduleCountdown.visibility = View.GONE
            return false
        }
        binding.scheduleCountdown.visibility = View.VISIBLE
        binding.scheduleCountdown.text = ScheduleUi.formatCountdown(remaining)
        return true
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
        AppLog.append(message)
        logBinding?.statusText?.text = AppLog.text()
        // 只滚日志区内部，不用 fullScroll(FOCUS_DOWN)：那会抢焦点，
        // 导致外层整页跟着滚到最下方（开关悬浮时钟时页面弹到底）。
        logBinding?.statusScroll?.post {
            logBinding?.statusScroll?.scrollTo(0, logBinding?.statusText?.bottom ?: 0)
        }
    }

    private fun formatTime(time: Long): String {
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(time))
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PHONE_STATE) {
            AutoClickAccessibilityService.instance?.refreshCallListener()
            toast(
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                    "来电自动停止已开启"
                } else {
                    "未授权电话状态，来电自动停止不生效"
                }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        // 录制器页可能新建/改过脚本或定时，回来统一刷新
        reloadFromPrefs()
        updateLaunchButton(OverlayController.isToolbarShowing)
        uiSyncHandler.removeCallbacks(uiSyncRunnable)
        uiSyncHandler.postDelayed(uiSyncRunnable, 1000L)
    }

    override fun onPause() {
        super.onPause()
        // 页面不在前台时停刷倒计时和状态兜底，onResume 的刷新会重新启动
        countdownHandler.removeCallbacks(countdownRunnable)
        uiSyncHandler.removeCallbacks(uiSyncRunnable)
    }


    override fun onDestroy() {
        countdownHandler.removeCallbacks(countdownRunnable)
        uiSyncHandler.removeCallbacks(uiSyncRunnable)
        OverlayController.onToolbarVisibilityChanged = null
        OverlayController.onTaskRunningChanged = null
        updateDialog?.dismiss()
        logDialog?.dismiss()
        if (receiverRegistered) {
            unregisterReceiver(statusReceiver)
            receiverRegistered = false
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_OPEN_MENU = "extra_open_menu"
        const val MENU_UPDATE = "update"
        const val MENU_LOG = "log"
        const val MENU_FAQ = "faq"
        private const val REQUEST_NOTIFICATIONS = 3002
        private const val REQUEST_PHONE_STATE = 3003
    }
}
