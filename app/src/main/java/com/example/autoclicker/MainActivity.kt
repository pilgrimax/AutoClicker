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
import android.widget.ArrayAdapter
import android.widget.Toast
import java.io.File
import com.example.autoclicker.databinding.ActivityMainBinding
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var binding: ActivityMainBinding
    // 定时卡可选的录制器脚本（与 script_spinner 顺序一致）
    private val scheduleScripts = mutableListOf<RecordScript>()
    private val log = StringBuilder()
    // 当前时间实时刷新（精确到秒）
    private val clockHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val clockRunnable = object : Runnable {
        override fun run() {
            binding.currentTimeText.text =
                "当前时间 ${ScheduleUi.formatClock(System.currentTimeMillis())}"
            clockHandler.postDelayed(this, 200L)
        }
    }
    private var receiverRegistered = false
    // 应用内更新进行中（检查或下载）时防重复点击
    private var updateInProgress = false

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

        setupButtons()
        setupSchedulePickers()
        reloadFromPrefs()
        requestNotificationPermissionIfNeeded()
        registerStatusReceiver()
        handleInstallResultIntent(intent)
    }

    /** 刷新权限状态、定时脚本列表和已设置定时状态。 */
    private fun reloadFromPrefs() {
        updateAccessibilityStatus()
        updateOverlayStatus()
        reloadScheduleScripts()
        updateScheduleStatus()
    }

    /** 定时卡脚本下拉：列出全部录制器脚本，默认选已定时的那个。 */
    private fun reloadScheduleScripts() {
        scheduleScripts.clear()
        scheduleScripts.addAll(ScriptStore.loadScripts(this))
        val names = if (scheduleScripts.isEmpty()) {
            listOf("暂无脚本（先去录制器新建）")
        } else {
            scheduleScripts.map { "${it.name}（${it.actions.size} 个动作）" }
        }
        binding.scriptSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            names
        )
        val scheduledId = Prefs.getScheduledScriptId(this)
        val index = scheduleScripts.indexOfFirst { it.id == scheduledId }
        if (index >= 0) {
            binding.scriptSpinner.setSelection(index)
        }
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
        // 点击步骤已集成到录制器：主界面只做入口、权限、定时、更新
        binding.launchButton.setOnClickListener {
            startActivity(Intent(this, RecorderActivity::class.java))
        }
        binding.menuButton.setOnClickListener { showFaq() }
        binding.faqButton.setOnClickListener { showFaq() }
        binding.tabRecorder.setOnClickListener {
            startActivity(Intent(this, RecorderActivity::class.java))
        }
        binding.tabClicker.setOnClickListener { /* 已在首页 */ }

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

        binding.scheduleButton.setOnClickListener { scheduleTask() }

        binding.cancelScheduleButton.setOnClickListener {
            AlarmScheduler.cancel(this)
            appendStatus("已取消定时任务")
            updateScheduleStatus()
        }

        binding.versionText.text = "当前版本：${AppUpdater.currentVersionName(this)}"
        binding.checkUpdateButton.setOnClickListener { checkForUpdate() }
        showCachedUpdateStatus()
    }

    /**
     * 启动时若已有下载好的新版更新包（上次退出安装/安装失败留下的），
     * 状态行直接提示可安装；点「检查更新」会复用该包、不重新下载。
     */
    private fun showCachedUpdateStatus() {
        Thread {
            val cached = AppUpdater.findCachedUpdate(this)
            if (cached != null) {
                runOnUiThread {
                    if (!updateInProgress) {
                        binding.updateStatus.text =
                            "已下载 v${cached.versionName}，点击「检查更新」即可安装（不用重新下载）"
                    }
                }
            }
        }.start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInstallResultIntent(intent)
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
        binding.updateStatus.text = "安装失败：疑似签名不一致，需卸载旧版后重装新版"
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
    private fun checkForUpdate() {
        if (updateInProgress) return
        updateInProgress = true
        binding.checkUpdateButton.isEnabled = false
        binding.updateStatus.text = "正在检查更新…"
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
                        binding.updateStatus.text =
                            "已是最新版：当前 ${AppUpdater.currentVersionName(this)}$latest"
                        toast("已是最新版")
                    }
                    is AppUpdater.CheckResult.Failed -> {
                        // 检查失败但本地已有下载好的新版时，直接提供安装
                        val cached = cachedUpdate
                        if (cached != null) {
                            binding.updateStatus.text =
                                "已下载 v${cached.versionName}，点击安装（不用重新下载）"
                            showCachedInstallDialog(cached)
                        } else {
                            finishUpdateFlow()
                            binding.updateStatus.text = result.message
                            toast(result.message)
                        }
                    }
                    is AppUpdater.CheckResult.UpdateAvailable -> {
                        // 保持 updateInProgress，弹窗确认/取消后再释放；
                        // 同版本更新包已下载则复用，不重新下载
                        showUpdateDialog(result.release, cachedApk)
                    }
                }
            }
        }.start()
    }

    private fun showUpdateDialog(
        release: AppUpdater.ReleaseInfo,
        cachedApk: File? = null
    ) {
        val sizeText = if (release.assetSizeBytes > 0) {
            "，约 ${"%.1f".format(release.assetSizeBytes / 1024.0 / 1024.0)} MB"
        } else {
            ""
        }
        val notes = release.notes.take(500)
        val cancelStatus = if (cachedApk != null) {
            "已下载 v${release.versionName}，点击「检查更新」即可安装（不用重新下载）"
        } else {
            "已取消更新（新版 ${release.tagName} 可用）"
        }
        binding.updateStatus.text = if (cachedApk != null) {
            "已下载 v${release.versionName}，点击安装（不用重新下载）"
        } else {
            "发现新版 ${release.tagName}$sizeText"
        }
        AlertDialog.Builder(this)
            .setTitle("发现新版 ${release.tagName}")
            .setMessage(
                "当前版本 ${AppUpdater.currentVersionName(this)}，新版 ${release.versionName}$sizeText。" +
                    if (cachedApk != null) {
                        "\n\n该版本更新包已下载，点「直接安装」即可，不用重新下载。"
                    } else {
                        ""
                    } +
                    if (notes.isNotBlank()) "\n\n更新说明：\n$notes" else ""
            )
            .setPositiveButton(
                if (cachedApk != null) "直接安装" else "下载并安装"
            ) { _, _ -> downloadAndInstall(release, cachedApk) }
            .setNegativeButton("取消") { _, _ ->
                finishUpdateFlow()
                binding.updateStatus.text = cancelStatus
            }
            .setOnCancelListener {
                finishUpdateFlow()
                binding.updateStatus.text = cancelStatus
            }
            .show()
    }

    /** 检查更新失败但本地有已下载新版时，弹窗直接安装缓存包。 */
    private fun showCachedInstallDialog(cached: AppUpdater.CachedUpdate) {
        AlertDialog.Builder(this)
            .setTitle("已下载 v${cached.versionName}")
            .setMessage(
                "检查更新失败，但本地已有下载好的 v${cached.versionName} 更新包，" +
                    "可直接安装，不用重新下载。"
            )
            .setPositiveButton("直接安装") { _, _ ->
                installDownloadedApk("v${cached.versionName}", cached.versionName, cached.file)
            }
            .setNegativeButton("取消") { _, _ ->
                finishUpdateFlow()
                binding.updateStatus.text =
                    "已下载 v${cached.versionName}，点击「检查更新」即可安装（不用重新下载）"
            }
            .setOnCancelListener {
                finishUpdateFlow()
                binding.updateStatus.text =
                    "已下载 v${cached.versionName}，点击「检查更新」即可安装（不用重新下载）"
            }
            .show()
    }

    private fun downloadAndInstall(
        release: AppUpdater.ReleaseInfo,
        cachedApk: File? = null
    ) {
        // 会话安装需要先允许本应用「安装未知应用」
        if (!packageManager.canRequestPackageInstalls()) {
            finishUpdateFlow()
            binding.updateStatus.text = if (cachedApk != null) {
                "已下载 v${release.versionName}，请先允许本应用安装未知应用，" +
                    "再点「检查更新」直接安装"
            } else {
                "请先允许本应用安装未知应用，再点「检查更新」下载新版"
            }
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
        if (cachedApk != null) {
            // 已有同版本下载包：跳过下载，直接校验签名并安装
            installDownloadedApk(release.tagName, release.versionName, cachedApk)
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
                runOnUiThread {
                    installDownloadedApk(release.tagName, release.versionName, apk)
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

    /**
     * 安装已下载好的更新包（新下载或缓存复用都走这里）：
     * 先校验包名/版本，再比对签名——签名不一致时弹窗引导卸载旧版，
     * 不白白发起必失败的覆盖安装；同签名才发起会话安装。
     * 安装未完成（退出系统安装界面/失败）时更新包保留在应用目录，
     * 再点「检查更新」直接复用。
     */
    private fun installDownloadedApk(tagName: String, versionName: String, apk: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            finishUpdateFlow()
            binding.updateStatus.text =
                "已下载 v$versionName，请先允许本应用安装未知应用，" +
                    "再点「检查更新」直接安装"
            AlertDialog.Builder(this)
                .setTitle("需要安装权限")
                .setMessage(
                    "应用内更新需要允许「任务自动点击器」安装未知应用。" +
                        "更新包已下载保留，点「去设置」开启后回来再点「检查更新」" +
                        "即可直接安装，不用重新下载。"
                )
                .setPositiveButton("去设置") { _, _ -> openInstallPermissionSettings() }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        binding.updateStatus.text = "已下载 v$versionName，正在准备安装…"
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
                when {
                    verifyError != null -> {
                        binding.updateStatus.text = verifyError
                        toast(verifyError)
                    }
                    sameSignature == false -> {
                        binding.updateStatus.text =
                            "签名不一致：需卸载旧版后重装 v$versionName"
                        showSignatureConflictDialog(apk, versionName)
                    }
                    installError == null -> {
                        binding.updateStatus.text =
                            "已下载 v$versionName，请在系统弹窗中确认安装"
                        appendStatus("新版 $tagName 已下载，等待系统安装确认")
                    }
                    else -> {
                        binding.updateStatus.text =
                            "$installError（更新包已保留，点「检查更新」可直接重试安装）"
                        toast(installError)
                    }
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

    private fun showFaq() {
        AlertDialog.Builder(this)
            .setTitle("常见问题")
            .setMessage(
                "1. 点「打开录制器」没反应？\n" +
                    "先确认辅助功能已开启、悬浮窗权限已授予（本页「权限」区有状态和入口）。\n\n" +
                    "2. 辅助功能开关是灰的？\n" +
                    "侧载应用受「受限设置」限制：系统设置 → 应用 → 任务自动点击器 → " +
                    "权限管理 → 右上角菜单 →「允许应用获取权限」，再回辅助功能开启。\n\n" +
                    "3. 以前的点击步骤去哪了？\n" +
                    "点击步骤已集成到录制器：新建脚本后点录制窗的加号，" +
                    "可手动添加点击/上滑/下滑步骤，拖动编号标记定位，" +
                    "每行编辑按钮可改间隔、时长和坐标；也可以直接录制手势。\n\n" +
                    "4. 点位点不准？\n" +
                    "坐标是屏幕绝对坐标，横竖屏切换或改显示大小后要重新拖标记定位；" +
                    "通用设置里随机距离设为 0 可精确点击。\n\n" +
                    "5. 定时到点没执行？\n" +
                    "定时精确到秒，执行需要亮屏解锁，并把本应用加入电池优化" +
                    "白名单/允许自启动。主界面定时卡、脚本列表和录制窗的" +
                    "时钟图标都能设置，同一时刻只保留一个定时。\n\n" +
                    "6. 录制窗在其他应用里不见了？\n" +
                    "确认悬浮窗权限没被系统收回；部分国产 ROM 还要在系统管家" +
                    "允许「显示在其他应用上层」。回放执行时录制窗会关闭、" +
                    "只留底部「停止」按钮，结束自动恢复。\n\n" +
                    "7. 录制时目标应用为什么没反应？\n" +
                    "录制层会拦截触摸只做记录，不会传到目标应用（同类录制器通病）；" +
                    "停止录制并保存后，点播放才会按轨迹和间隔回放。\n\n" +
                    "8. 怎么更新到新版？\n" +
                    "主界面「应用更新」点「检查更新」，有新版会下载并弹系统安装确认。" +
                    "首次更新需按提示允许本应用「安装未知应用」。更新走系统会话安装，" +
                    "不会触发受限设置，脚本数据保留。下载好的更新包会保留，" +
                    "退出安装或安装失败后再点「检查更新」直接安装、不用重新下载；" +
                    "若提示签名不一致，需按弹窗引导卸载旧版后重装（数据会丢）。"
            )
            .setPositiveButton("知道了", null)
            .show()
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
        val script = scheduleScripts.getOrNull(
            binding.scriptSpinner.selectedItemPosition
        )
        if (script == null) {
            toast("暂无脚本，先去录制器新建一个")
            startActivity(Intent(this, RecorderActivity::class.java))
            return
        }
        if (script.actions.isEmpty()) {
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
        if (AlarmScheduler.scheduleAt(this, time, script.id)) {
            appendStatus("已设置定时开始：${formatTime(time)} 执行「${script.name}」")
            toast("定时任务已设置")
            updateScheduleStatus()
        } else {
            toast("定时任务设置失败")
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
        binding.scheduleStatus.text = when {
            scheduledAt > System.currentTimeMillis() && scriptId != 0L -> {
                val name = scheduleScripts.firstOrNull { it.id == scriptId }?.name
                    ?: ScriptStore.findScript(this, scriptId)?.name
                    ?: "脚本"
                "已设置定时：${formatTime(scheduledAt)} 执行「$name」" +
                    "（同一时刻只保留一个定时）"
            }
            scheduledAt > System.currentTimeMillis() ->
                "旧版点击器定时已取消，请重新选择脚本设置定时"
            else ->
                "未设置定时；今天该时刻已过则顺延到明天，定时执行需要亮屏解锁。"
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
        // 只保留最近 100 条，避免日志无限增长；显示区为固定高度可滚动，
        // 页面长度不再随日志变长。
        var lines = log.count { it == '\n' }
        while (lines > 100) {
            val idx = log.indexOf("\n")
            if (idx < 0) break
            log.delete(0, idx + 1)
            lines--
        }
        binding.statusText.text = log.toString()
        binding.statusScroll.post {
            binding.statusScroll.fullScroll(android.view.View.FOCUS_DOWN)
        }
    }

    private fun formatTime(time: Long): String {
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(time))
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        // 录制器页可能新建/改过脚本或定时，回来统一刷新
        reloadFromPrefs()
        clockHandler.removeCallbacks(clockRunnable)
        clockHandler.post(clockRunnable)
    }

    override fun onPause() {
        clockHandler.removeCallbacks(clockRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        clockHandler.removeCallbacks(clockRunnable)
        if (receiverRegistered) {
            unregisterReceiver(statusReceiver)
            receiverRegistered = false
        }
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_NOTIFICATIONS = 3002
    }
}
