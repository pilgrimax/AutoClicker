package com.example.autoclicker

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.coroutines.resume

class AutoClickAccessibilityService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var taskJob: Job? = null

    @Volatile
    private var running = false

    val isRunning: Boolean
        get() = running

    // 每次 start/stop 自增，防止旧任务的 finally 覆盖新任务的悬浮窗状态
    @Volatile
    private var taskGeneration = 0

    // 当前任务类型 + 运行期守护协程（1.8.6）：任务在跑期间周期性确认
    // 可停止的悬浮窗真实存在，丢失则重建，重建不了就立即停任务，
    // 从根上杜绝「浮窗关了但任务还在跑、无法停止」。
    private enum class ActiveTaskKind { NONE, CLICKER, SCRIPT }
    @Volatile
    private var activeTaskKind = ActiveTaskKind.NONE
    private var guardJob: Job? = null

    // ---- 录制脚本回放状态（手动停止后返回起始位置用，均在主线程访问）----
    // 当前脚本的通用设置；点击器任务运行时为 null
    private var activeScriptSettings: ScriptSettings? = null
    // 当前正在回放的脚本 id（1.9.0）：供脚本小浮窗同步 ▶/■ 图标，0 表示无
    @Volatile
    var activeScriptId: Long = 0L
        private set
    // 本轮已执行完的滑动（按执行顺序），返回时按相反顺序反向重放；
    // 每反向重放完一个就移除，避免重复返回
    private val executedSwipes = mutableListOf<ScriptAction>()
    // 正在派发中的滑动，手动停止打断它时也要算已执行、需要返回
    private var inFlightSwipe: ScriptAction? = null
    // 手动停止已请求、等待回放协程取消后转入返回阶段
    private var stopReturnRequested = false
    // 正在执行停止后的返回阶段，此时再点停止为强制停止
    private var returningToStart = false

    // 来电自动停止监听（1.7.6）：无 READ_PHONE_STATE 权限时不注册、不崩溃
    private var phoneCallback: TelephonyCallback? = null
    @Suppress("DEPRECATION")
    private var phoneListener: PhoneStateListener? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        registerCallListener()
        // 进程重启/开机后服务重连时，按开关恢复当前时间浮窗
        ClockOverlayController.sync(this)
        sendStatus("辅助功能服务已连接")
    }

    private fun onCallStateChanged(state: Int) {
        if (state == TelephonyManager.CALL_STATE_RINGING ||
            state == TelephonyManager.CALL_STATE_OFFHOOK
        ) {
            if (Prefs.getStopOnCall(this) && running) {
                sendStatus("检测到来电，任务自动停止")
                stopTask(returnToStart = false)
            }
        }
    }

    private fun registerCallListener() {
        try {
            if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) !=
                PackageManager.PERMISSION_GRANTED
            ) return
            val tm = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        this@AutoClickAccessibilityService.onCallStateChanged(state)
                    }
                }
                phoneCallback = cb
                tm.registerTelephonyCallback(mainExecutor, cb)
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        this@AutoClickAccessibilityService.onCallStateChanged(state)
                    }
                }
                phoneListener = listener
                @Suppress("DEPRECATION")
                tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            }
        } catch (_: Exception) {
            // 无权限/机型不支持时静默跳过，来电停止只是可选功能
        }
    }

    private fun unregisterCallListener() {
        try {
            val tm = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                phoneCallback?.let { tm.unregisterTelephonyCallback(it) }
            } else {
                @Suppress("DEPRECATION")
                phoneListener?.let { tm.listen(it, PhoneStateListener.LISTEN_NONE) }
            }
        } catch (_: Exception) {
        }
        phoneCallback = null
        phoneListener = null
    }

    /** 自定义 UI 改了来电开关/刚授权后可调用，重新注册监听。 */
    fun refreshCallListener() {
        unregisterCallListener()
        registerCallListener()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        // 服务被系统打断时手势多半派发不了，直接停，不做返回
        stopTask(returnToStart = false)
    }

    fun startTask(config: TaskConfig) {
        if (config.steps.isEmpty()) {
            sendStatus("没有预设步骤，请先添加点击位置")
            return
        }
        // 已隐藏的点位保留但不执行（长按准星可恢复显示）
        val activeSteps = config.steps.withIndex().filter { it.value.enabled }
        if (activeSteps.isEmpty()) {
            sendStatus("所有点位都已隐藏，长按准星可恢复显示")
            return
        }

        stopTask(notify = false, returnToStart = false)
        clearScriptState()
        val generation = ++taskGeneration
        running = true
        activeTaskKind = ActiveTaskKind.CLICKER
        // 启动瞬间立即把工具条首按钮切成醒目「停止」样式，不等异步 post
        OverlayController.syncPlayState()
        startGuard()
        val hiddenCount = config.steps.size - activeSteps.size
        sendStatus(
            "任务开始，共 ${activeSteps.size} 个步骤" +
                if (hiddenCount > 0) "（$hiddenCount 个已隐藏跳过）" else ""
        )

        taskJob = scope.launch {
            try {
                val totalLoops =
                    if (config.loopCount <= 0) Long.MAX_VALUE else config.loopCount.toLong()
                var loop = 0L
                var consecutiveFailures = 0

                while (isActive && running && loop < totalLoops) {
                    for ((index, step) in activeSteps) {
                        if (!running || !isActive) break

                        val point = randomPoint(step, config.randomRadiusPx)
                        val loopText =
                            if (config.loopCount <= 0) "${loop + 1}/∞"
                            else "${loop + 1}/${config.loopCount}"

                        sendStatus(
                            "循环 $loopText · 步骤 ${index + 1}/${config.steps.size} · " +
                                "${step.type.label} (${point.first}, ${point.second})"
                        )

                        val dispatched = dispatchStepSuspend(step, point, config)

                        if (!dispatched) {
                            consecutiveFailures++
                            sendStatus(
                                "手势发送失败（连续 $consecutiveFailures 次），" +
                                    "请确认屏幕已亮起并解锁"
                            )
                            if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                                sendStatus("连续失败次数过多，任务自动停止")
                                running = false
                                break
                            }
                        } else {
                            consecutiveFailures = 0
                        }

                        if (config.intervalMs > 0) {
                            delay(config.intervalMs)
                        }
                    }
                    loop++
                }

                if (running) {
                    sendStatus("任务完成")
                }
            } catch (e: CancellationException) {
                // stopTask() already notified; avoid a duplicate/stale message
                // when a new task replaces the cancelled one.
            } catch (e: Exception) {
                sendStatus("任务异常：${e.message ?: e.javaClass.simpleName}")
            } finally {
                if (generation == taskGeneration) {
                    running = false
                    stopGuard()
                    OverlayController.updateTaskStatus(null, running = false)
                    RecorderController.updateTaskStatus(null, running = false)
                }
            }
        }
    }

    /**
     * 回放录制脚本：按动作顺序以录制间隔重放点击/滑动轨迹，
     * 按通用设置的执行次数循环（0 = 无限），两轮之间停顿一个点击周期。
     * 与点击器任务共用 running/stopTask，同一时刻只跑一个。
     * 手动停止时若开启了「执行后返回起始位置」，会先反向重放本轮
     * 已执行的滑动回到起始位置再停（返回中再点停止为强制停止）。
     */
    fun startScript(script: RecordScript) {
        if (script.actions.isEmpty()) {
            sendStatus("脚本「${script.name}」没有动作，请先录制")
            return
        }

        val settings = script.settings.clamped()
        stopTask(notify = false, returnToStart = false)
        clearScriptState()
        activeScriptId = script.id
        activeScriptSettings = settings
        val generation = ++taskGeneration
        running = true
        // 回放前先移除录制窗/捕获层/标记，只留停止按钮：
        // 可触摸悬浮层会接收注入手势，目标应用收不到
        RecorderController.enterPlaybackMode(this)
        activeTaskKind = ActiveTaskKind.SCRIPT
        startGuard()
        sendStatus("脚本「${script.name}」开始，共 ${script.actions.size} 个动作")

        taskJob = scope.launch {
            try {
                val totalLoops =
                    if (settings.loopCount <= 0) Long.MAX_VALUE
                    else settings.loopCount.toLong()
                var loop = 0L
                var consecutiveFailures = 0

                while (isActive && running && !stopReturnRequested && loop < totalLoops) {
                    for ((index, action) in script.actions.withIndex()) {
                        if (!running || !isActive || stopReturnRequested) break
                        if (action.points.isEmpty()) continue

                        // 录制间隔优先；手动添加的动作间隔即点击周期。
                        // 间隔封顶，避免录制时长时间停顿让回放看起来卡住；
                        // 等待较久时先报状态，不再无声等待。
                        val waitMs = if (index == 0 && loop == 0L) {
                            0L
                        } else {
                            action.delayBeforeMs.coerceIn(0L, MAX_ACTION_DELAY_MS)
                        }
                        if (waitMs > 0) {
                            if (waitMs >= 2_000L) {
                                sendStatus(
                                    "等待 ${waitMs / 1000} 秒后执行动作 " +
                                        "${index + 1}/${script.actions.size}"
                                )
                            }
                            delay(waitMs)
                        }
                        if (!running || !isActive || stopReturnRequested) break

                        val loopText =
                            if (settings.loopCount <= 0) "${loop + 1}/∞"
                            else "${loop + 1}/${settings.loopCount}"
                        val first = action.points.first()
                        sendStatus(
                            "脚本循环 $loopText · 动作 ${index + 1}/${script.actions.size} · " +
                                (if (action.isSwipe) "滑动" else "点击") +
                                " (${first.x}, ${first.y})"
                        )

                        // 单个动作异常只跳过该动作，不中断整轮后续步骤
                        val dispatched = try {
                            dispatchTrackedAction(action, settings)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            sendStatus(
                                "动作 ${index + 1} 执行异常，已跳过：" +
                                    (e.message ?: e.javaClass.simpleName)
                            )
                            false
                        }
                        if (!dispatched) {
                            consecutiveFailures++
                            sendStatus(
                                "手势发送失败（连续 $consecutiveFailures 次），" +
                                    "请确认屏幕已亮起并解锁"
                            )
                            if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                                sendStatus("连续失败次数过多，脚本自动停止")
                                running = false
                                break
                            }
                        } else {
                            consecutiveFailures = 0
                        }
                        // 手势之间留一点间隔，等系统完全收尾，
                        // 避免紧接着派发的下一个手势被取消
                        if (index < script.actions.lastIndex) {
                            delay(ACTION_GAP_MS)
                        }
                    }
                    // 每轮结束反向重放滑动，回到录制起始位置，
                    // 否则下一轮/下次执行会从滑动后的页面位置继续
                    if (settings.returnAfterLoop && running && isActive &&
                        !stopReturnRequested && executedSwipes.isNotEmpty()
                    ) {
                        sendStatus("脚本循环 ${loop + 1} · 返回起始位置")
                        performReturnToStart(settings) {
                            running && isActive && !stopReturnRequested
                        }
                    }
                    loop++
                    // 两轮循环之间停顿一个点击周期（最后一轮后不再等）
                    if (running && isActive && !stopReturnRequested &&
                        loop < totalLoops && settings.intervalMs > 0
                    ) {
                        delay(settings.intervalMs)
                    }
                }

                if (running && !stopReturnRequested) {
                    sendStatus("脚本「${script.name}」执行完成")
                }
            } catch (e: CancellationException) {
                // 手动停止且需要返回：转入返回阶段（新协程，可再点停止强制停）
                if (stopReturnRequested && generation == taskGeneration &&
                    settings.returnAfterLoop && executedSwipes.isNotEmpty()
                ) {
                    returningToStart = true
                    running = true
                    sendStatus("已停止，返回起始位置…")
                    taskJob = scope.launch {
                        try {
                            performReturnToStart(settings) { isActive }
                            sendStatus("已返回起始位置，任务已停止")
                        } catch (ce: CancellationException) {
                            sendStatus("返回已取消，任务已停止")
                        } catch (e: Exception) {
                            sendStatus(
                                "返回起始位置异常：${e.message ?: e.javaClass.simpleName}"
                            )
                        } finally {
                            if (generation == taskGeneration) {
                                running = false
                                stopGuard()
                                returningToStart = false
                                stopReturnRequested = false
                                clearScriptState()
                                OverlayController.updateTaskStatus(null, running = false)
                                RecorderController.updateTaskStatus(null, running = false)
                            }
                        }
                    }
                }
                // 其余取消（新任务替换/强制停止）由 stopTask 通知，不重复报
            } catch (e: Exception) {
                sendStatus("脚本异常：${e.message ?: e.javaClass.simpleName}")
            } finally {
                // 返回阶段接管时不清理，等返回协程收尾
                if (generation == taskGeneration && !returningToStart) {
                    if (stopReturnRequested) {
                        // 停止时已无待返回的滑动（刚返回完），直接报停止
                        sendStatus("已返回起始位置，任务已停止")
                    }
                    running = false
                    stopGuard()
                    stopReturnRequested = false
                    clearScriptState()
                    OverlayController.updateTaskStatus(null, running = false)
                    RecorderController.updateTaskStatus(null, running = false)
                }
            }
        }
    }

    /**
     * 派发一个动作并记录已执行的滑动：派发成功、或派发途中被手动停止
     * 打断（页面已被部分滑动）的滑动记入 executedSwipes，供返回时反向重放。
     */
    private suspend fun dispatchTrackedAction(
        action: ScriptAction,
        settings: ScriptSettings
    ): Boolean {
        if (action.isSwipe) inFlightSwipe = action
        var dispatched = false
        try {
            dispatched = dispatchActionSuspend(action, settings)
        } catch (e: CancellationException) {
            if (action.isSwipe) executedSwipes.add(action)
            throw e
        } finally {
            if (inFlightSwipe === action) inFlightSwipe = null
        }
        if (dispatched && action.isSwipe) {
            executedSwipes.add(action)
        }
        return dispatched
    }

    /**
     * 按相反顺序反向重放已执行的滑动，回到录制起始位置。
     * 每反向重放完一个就从 executedSwipes 移除，中途被手动停止时
     * 只剩未返回的滑动，停止后的返回阶段接着处理，不会重复返回。
     * 点击动作无法撤销，返回只处理滑动。
     */
    private suspend fun performReturnToStart(
        settings: ScriptSettings,
        shouldContinue: () -> Boolean
    ) {
        while (executedSwipes.isNotEmpty() && shouldContinue()) {
            val action = executedSwipes.last()
            val reversed = action.copy(
                points = action.points.asReversed(),
                delayBeforeMs = 0L
            )
            try {
                dispatchActionSuspend(reversed, settings)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 单个返回滑动异常不挡住其余返回
            }
            executedSwipes.removeAt(executedSwipes.lastIndex)
            if (executedSwipes.isNotEmpty() && shouldContinue() &&
                settings.intervalMs > 0
            ) {
                delay(minOf(settings.intervalMs, 500L))
            }
        }
    }

    private fun clearScriptState() {
        activeScriptSettings = null
        activeScriptId = 0L
        executedSwipes.clear()
        inFlightSwipe = null
        stopReturnRequested = false
        returningToStart = false
    }

    /**
     * 停止当前任务。脚本回放中手动停止（returnToStart = true 且脚本开启
     * 「执行后返回起始位置」、本轮已有滑动执行）时不直接停，而是取消回放
     * 后转入返回阶段反向重放已执行的滑动；返回中再调用为强制停止。
     * 新任务替换、服务销毁等内部停止传 returnToStart = false 直接停。
     */
    fun stopTask(notify: Boolean = true, returnToStart: Boolean = true) {
        if (returningToStart) {
            // 返回阶段再点停止：强制停止，不再继续返回
            taskGeneration++
            running = false
            stopGuard()
            clearScriptState()
            taskJob?.cancel()
            taskJob = null
            OverlayController.updateTaskStatus(null, running = false)
            RecorderController.updateTaskStatus(null, running = false)
            if (notify) {
                sendStatus("任务已停止")
            }
            return
        }
        val settings = activeScriptSettings
        if (returnToStart && running && taskJob?.isActive == true &&
            settings?.returnAfterLoop == true &&
            (executedSwipes.isNotEmpty() || inFlightSwipe != null)
        ) {
            // 保持 running = true，界面仍显示可停止；回放协程取消后
            // 在 catch 里转入返回阶段
            stopReturnRequested = true
            taskJob?.cancel()
            if (notify) {
                sendStatus("正在停止，返回起始位置…")
            }
            return
        }
        taskGeneration++
        running = false
        stopGuard()
        clearScriptState()
        taskJob?.cancel()
        taskJob = null
        OverlayController.updateTaskStatus(null, running = false)
        RecorderController.updateTaskStatus(null, running = false)
        if (notify) {
            sendStatus("任务已停止")
        }
    }

    /**
     * 运行期守护（1.8.6）：任务在跑期间每秒确认「可停止的悬浮窗」真实
     * 挂在屏幕上——连点器看工具条，脚本回放看底部停止按钮。若被系统
     * 回收或权限收回而消失，先尝试重建；重建失败就立即停止任务，
     * 保证绝不会出现「浮窗没了、连点器/回放还在跑、无法停止」。
     */
    private fun startGuard() {
        stopGuard()
        guardJob = scope.launch {
            while (isActive && running) {
                delay(GUARD_INTERVAL_MS)
                if (!running || !isActive) break
                // 兜底对齐运行/停止按钮样式，确保工作中首按钮一直是醒目「停止」
                OverlayController.syncPlayState()
                val controlAlive = when (activeTaskKind) {
                    ActiveTaskKind.CLICKER ->
                        OverlayController.ensureToolbar(this@AutoClickAccessibilityService)
                    ActiveTaskKind.SCRIPT ->
                        if (ScriptOverlayController.isShowing) {
                            ScriptOverlayController.ensureRunningChip(this@AutoClickAccessibilityService)
                        } else {
                            RecorderController.ensureStopButton(this@AutoClickAccessibilityService)
                        }
                    ActiveTaskKind.NONE -> true
                }
                if (!controlAlive) {
                    stopTask(notify = true)
                    Toast.makeText(
                        this@AutoClickAccessibilityService,
                        "悬浮窗已丢失且无法恢复，任务已自动停止，请检查悬浮窗权限",
                        Toast.LENGTH_SHORT
                    ).show()
                    break
                }
            }
        }
    }

    private fun stopGuard() {
        guardJob?.cancel()
        guardJob = null
        activeTaskKind = ActiveTaskKind.NONE
        // 任务停止后把脚本小浮窗的 ■ 恢复为 ▶（1.9.0）
        ScriptOverlayController.syncState()
    }

    /** 按点位类型执行（1.7.6）：点击/滑动/双击/长按/长按10秒/主页/返回/通知栏。 */
    private suspend fun dispatchStepSuspend(
        step: ClickStep,
        point: Pair<Int, Int>,
        config: TaskConfig
    ): Boolean = when (step.type) {
        StepType.CLICK -> dispatchClickSuspend(point.first, point.second, config.durationMs)
        StepType.DOUBLE -> {
            val first = dispatchClickSuspend(point.first, point.second, config.durationMs)
            delay(90L)
            val second = dispatchClickSuspend(point.first, point.second, config.durationMs)
            first && second
        }
        StepType.LONG -> dispatchClickSuspend(
            point.first, point.second, maxOf(config.durationMs, 600L)
        )
        StepType.LONG10 -> dispatchClickSuspend(point.first, point.second, 10_000L)
        StepType.SWIPE -> {
            val (w, h) = ScreenSize.realSize(this)
            val endX = (if (step.x2 >= 0) step.x2 else step.x)
                .coerceIn(0, (w - 1).coerceAtLeast(0))
            val endY = (if (step.y2 >= 0) step.y2 else step.y - h / 4)
                .coerceIn(0, (h - 1).coerceAtLeast(0))
            val path = Path().apply {
                moveTo(point.first.toFloat(), point.second.toFloat())
                lineTo(endX.toFloat(), endY.toFloat())
            }
            dispatchPathSuspend(path, config.swipeDurationMs)
        }
        StepType.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
        StepType.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
        StepType.NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    }

    private suspend fun dispatchClickSuspend(
        x: Int,
        y: Int,
        durationMs: Long
    ): Boolean {
        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
            lineTo(x.toFloat(), y.toFloat())
        }
        return dispatchPathSuspend(path, durationMs)
    }

    /**
     * 按轨迹派发一个录制动作。随机距离把整个轨迹整体偏移（形状不变）；
     * 点击时长取录制时长与通用触摸时长的较大者，
     * 滑动时长取录制时长（无效时用通用滑动持续时间兜底）。
     * 时长封顶，避免录制时长时间按住让回放看起来卡在某一步。
     */
    private suspend fun dispatchActionSuspend(
        action: ScriptAction,
        settings: ScriptSettings
    ): Boolean {
        // 用真实屏幕尺寸钳制：displayMetrics 在部分机型只报可用区域，
        // 会把靠近导航栏/边缘的录制点位往里拉偏
        val (screenWidth, screenHeight) = ScreenSize.realSize(this)
        val maxX = (screenWidth - 1).coerceAtLeast(0)
        val maxY = (screenHeight - 1).coerceAtLeast(0)
        val (dx, dy) = randomOffset(settings.randomRadiusPx)

        // 滑动轨迹平滑 + 等弧长重采样：录制点疏密不均、带手指抖动，
        // 直接连折线回放方向会抖、速度忽快忽慢；平滑后按等间距取点，
        // 起止点保持录制原值。点击单点不处理
        val sampled = if (action.isSwipe) {
            smoothAndResample(action.points)
        } else {
            action.points
        }
        if (sampled.isEmpty()) return false
        val path = Path()
        sampled.forEachIndexed { i, point ->
            val x = (point.x + dx).coerceIn(0, maxX).toFloat()
            val y = (point.y + dy).coerceIn(0, maxY).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        if (sampled.size == 1) {
            val point = sampled.first()
            path.lineTo(
                (point.x + dx).coerceIn(0, maxX).toFloat(),
                (point.y + dy).coerceIn(0, maxY).toFloat()
            )
        }

        val durationMs = if (action.isSwipe) {
            (if (action.durationMs > 0) action.durationMs
            else settings.swipeDurationMs).coerceIn(50L, MAX_SWIPE_DURATION_MS)
        } else {
            maxOf(action.durationMs, settings.durationMs)
                .coerceIn(1L, MAX_CLICK_DURATION_MS)
        }

        return dispatchPathSuspend(path, durationMs)
    }

    /**
     * 派发手势并等待系统回调。回调显式投递到主线程 Handler（传 null 时
     * 个别 ROM 上回调可能丢失），并加超时兜底：回调迟迟不来时按失败
     * 返回、继续下一步，而不是永久挂起导致只执行第一个步骤。
     */
    private suspend fun dispatchPathSuspend(
        path: Path,
        durationMs: Long
    ): Boolean {
        val safeDuration = durationMs.coerceAtLeast(1L)
        val result = withTimeoutOrNull(safeDuration + GESTURE_CALLBACK_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val stroke = GestureDescription.StrokeDescription(
                    path,
                    0L,
                    safeDuration
                )
                val gesture = GestureDescription.Builder()
                    .addStroke(stroke)
                    .build()
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(
                            gestureDescription: GestureDescription?
                        ) {
                            if (continuation.isActive) {
                                continuation.resume(true)
                            }
                        }

                        override fun onCancelled(
                            gestureDescription: GestureDescription?
                        ) {
                            if (continuation.isActive) {
                                continuation.resume(false)
                            }
                        }
                    },
                    Handler(Looper.getMainLooper())
                )
                if (!dispatched && continuation.isActive) {
                    continuation.resume(false)
                }
            }
        }
        return result ?: false
    }

    /**
     * 滑动轨迹平滑 + 等弧长重采样：
     * 1. 去连续重复点（零长度线段会让系统取消手势）；
     * 2. Chaikin 切角平滑一轮（起止点原样保留），去掉手指抖动；
     * 3. 按弧长等间距重采样，间距约 RESAMPLE_SPACING_PX、总数封顶
     *    MAX_TRAJECTORY_POINTS，避免 Path 过长被系统拒绝，
     *    同时让回放速度沿轨迹均匀。起止点始终是录制原值。
     */
    private fun smoothAndResample(points: List<ScriptPoint>): List<ScriptPoint> {
        val deduped = points.fold(mutableListOf<ScriptPoint>()) { acc, point ->
            if (acc.lastOrNull() != point) acc.add(point)
            acc
        }
        if (deduped.size <= 2) return deduped

        val smoothed = mutableListOf(deduped.first())
        for (i in 0 until deduped.lastIndex) {
            val a = deduped[i]
            val b = deduped[i + 1]
            smoothed.add(
                ScriptPoint(
                    (a.x * 0.75 + b.x * 0.25).roundToInt(),
                    (a.y * 0.75 + b.y * 0.25).roundToInt()
                )
            )
            smoothed.add(
                ScriptPoint(
                    (a.x * 0.25 + b.x * 0.75).roundToInt(),
                    (a.y * 0.25 + b.y * 0.75).roundToInt()
                )
            )
        }
        smoothed.add(deduped.last())

        // 累计弧长
        val cumulative = DoubleArray(smoothed.size)
        for (i in 1 until smoothed.size) {
            val dx = (smoothed[i].x - smoothed[i - 1].x).toDouble()
            val dy = (smoothed[i].y - smoothed[i - 1].y).toDouble()
            cumulative[i] = cumulative[i - 1] + sqrt(dx * dx + dy * dy)
        }
        val totalLength = cumulative.last()
        if (totalLength < 1.0) return listOf(deduped.first(), deduped.last())

        val segments = (totalLength / RESAMPLE_SPACING_PX).toInt()
            .coerceIn(1, MAX_TRAJECTORY_POINTS - 1)
        val result = mutableListOf<ScriptPoint>()
        var segIndex = 1
        for (i in 0..segments) {
            val target = totalLength * i / segments
            while (segIndex < smoothed.lastIndex &&
                cumulative[segIndex] < target
            ) {
                segIndex++
            }
            val segStart = cumulative[segIndex - 1]
            val segLength = cumulative[segIndex] - segStart
            val ratio = if (segLength <= 0.0) {
                0.0
            } else {
                ((target - segStart) / segLength).coerceIn(0.0, 1.0)
            }
            val a = smoothed[segIndex - 1]
            val b = smoothed[segIndex]
            val point = ScriptPoint(
                (a.x + (b.x - a.x) * ratio).roundToInt(),
                (a.y + (b.y - a.y) * ratio).roundToInt()
            )
            if (result.lastOrNull() != point) result.add(point)
        }
        // 起止点用录制原值，不受平滑/取整影响
        if (result.isNotEmpty()) {
            result[0] = deduped.first()
            result[result.lastIndex] = deduped.last()
        }
        return result
    }

    private fun randomOffset(radiusPx: Int): Pair<Int, Int> {
        if (radiusPx <= 0) return 0 to 0
        val angle = Math.toRadians(Random.nextDouble(0.0, 360.0))
        val distance = sqrt(Random.nextDouble()) * radiusPx.toDouble()
        return (cos(angle) * distance).roundToInt() to
            (sin(angle) * distance).roundToInt()
    }

    private fun randomPoint(step: ClickStep, radiusPx: Int): Pair<Int, Int> {
        val (screenWidth, screenHeight) = ScreenSize.realSize(this)
        val maxX = screenWidth.coerceAtLeast(1)
        val maxY = screenHeight.coerceAtLeast(1)

        if (radiusPx <= 0) {
            return step.x.coerceIn(0, maxX - 1) to step.y.coerceIn(0, maxY - 1)
        }

        val angle = Math.toRadians(Random.nextDouble(0.0, 360.0))
        val distance = sqrt(Random.nextDouble()) * radiusPx.toDouble()
        val dx = (cos(angle) * distance).roundToInt()
        val dy = (sin(angle) * distance).roundToInt()

        return (step.x + dx).coerceIn(0, maxX - 1) to
            (step.y + dy).coerceIn(0, maxY - 1)
    }

    private fun sendStatus(message: String) {
        OverlayController.updateTaskStatus(message, running)
        RecorderController.updateTaskStatus(message, running)
        ScriptOverlayController.syncState()
        sendBroadcast(
            Intent(ACTION_STATUS)
                .putExtra(EXTRA_STATUS, message)
                .setPackage(packageName)
        )
    }

    override fun onDestroy() {
        unregisterCallListener()
        stopTask(notify = false, returnToStart = false)
        scope.cancel()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_STATUS = "com.example.autoclicker.ACTION_STATUS"
        const val EXTRA_STATUS = "status"
        private const val MAX_CONSECUTIVE_FAILURES = 5
        private const val MAX_TRAJECTORY_POINTS = 100
        // 轨迹重采样间距：约每这么多像素取一个点，速度沿轨迹均匀
        private const val RESAMPLE_SPACING_PX = 24.0
        // 动作间隔封顶：录制时停顿再久，回放最多等这么久
        private const val MAX_ACTION_DELAY_MS = 60_000L
        // 相邻手势之间的收尾间隔，避免下一个手势被系统取消
        private const val ACTION_GAP_MS = 50L
        // 手势时长封顶，避免录制的长时间按住让回放卡在某一步
        private const val MAX_SWIPE_DURATION_MS = 10_000L
        private const val MAX_CLICK_DURATION_MS = 10_000L
        // 手势回调超时余量：时长之外再等这么久没回调按失败继续
        private const val GESTURE_CALLBACK_TIMEOUT_MS = 3_000L
        // 运行期守护检查间隔：确认可停止悬浮窗仍在
        private const val GUARD_INTERVAL_MS = 1_000L

        @Volatile
        var instance: AutoClickAccessibilityService? = null
            private set
    }
}
