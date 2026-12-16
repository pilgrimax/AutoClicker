package com.example.autoclicker

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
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

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        sendStatus("辅助功能服务已连接")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        stopTask()
    }

    fun startTask(config: TaskConfig) {
        if (config.steps.isEmpty()) {
            sendStatus("没有预设步骤，请先添加点击位置")
            return
        }

        stopTask(notify = false)
        val generation = ++taskGeneration
        running = true
        sendStatus("任务开始，共 ${config.steps.size} 个步骤")

        taskJob = scope.launch {
            try {
                val totalLoops =
                    if (config.loopCount <= 0) Long.MAX_VALUE else config.loopCount.toLong()
                var loop = 0L
                var consecutiveFailures = 0

                while (isActive && running && loop < totalLoops) {
                    for ((index, step) in config.steps.withIndex()) {
                        if (!running || !isActive) break

                        val point = randomPoint(step, config.randomRadiusPx)
                        val loopText =
                            if (config.loopCount <= 0) "${loop + 1}/∞"
                            else "${loop + 1}/${config.loopCount}"

                        sendStatus(
                            "循环 $loopText · 步骤 ${index + 1}/${config.steps.size} · " +
                                "点击 (${point.first}, ${point.second})"
                        )

                        val dispatched =
                            dispatchClickSuspend(point.first, point.second, config.durationMs)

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
     */
    fun startScript(script: RecordScript) {
        if (script.actions.isEmpty()) {
            sendStatus("脚本「${script.name}」没有动作，请先录制")
            return
        }

        val settings = script.settings.clamped()
        stopTask(notify = false)
        val generation = ++taskGeneration
        running = true
        sendStatus("脚本「${script.name}」开始，共 ${script.actions.size} 个动作")

        taskJob = scope.launch {
            try {
                val totalLoops =
                    if (settings.loopCount <= 0) Long.MAX_VALUE
                    else settings.loopCount.toLong()
                var loop = 0L
                var consecutiveFailures = 0

                while (isActive && running && loop < totalLoops) {
                    for ((index, action) in script.actions.withIndex()) {
                        if (!running || !isActive) break

                        // 录制间隔优先；手动添加的动作间隔即点击周期
                        val waitMs = if (index == 0 && loop == 0L) {
                            0L
                        } else {
                            action.delayBeforeMs
                        }
                        if (waitMs > 0) delay(waitMs)
                        if (!running || !isActive) break

                        val loopText =
                            if (settings.loopCount <= 0) "${loop + 1}/∞"
                            else "${loop + 1}/${settings.loopCount}"
                        val first = action.points.first()
                        sendStatus(
                            "脚本循环 $loopText · 动作 ${index + 1}/${script.actions.size} · " +
                                (if (action.isSwipe) "滑动" else "点击") +
                                " (${first.x}, ${first.y})"
                        )

                        val dispatched = dispatchActionSuspend(action, settings)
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
                    }
                    // 每轮结束反向重放滑动，回到录制起始位置，
                    // 否则下一轮/下次执行会从滑动后的页面位置继续
                    if (settings.returnAfterLoop && running && isActive) {
                        val swipes = script.actions.filter { it.isSwipe }
                        if (swipes.isNotEmpty()) {
                            sendStatus("脚本循环 ${loop + 1} · 返回起始位置")
                            for (action in swipes.asReversed()) {
                                if (!running || !isActive) break
                                val reversed = action.copy(
                                    points = action.points.asReversed(),
                                    delayBeforeMs = 0L
                                )
                                dispatchActionSuspend(reversed, settings)
                                if (settings.intervalMs > 0) {
                                    delay(minOf(settings.intervalMs, 500L))
                                }
                            }
                        }
                    }
                    loop++
                    // 两轮循环之间停顿一个点击周期（最后一轮后不再等）
                    if (running && isActive && loop < totalLoops && settings.intervalMs > 0) {
                        delay(settings.intervalMs)
                    }
                }

                if (running) {
                    sendStatus("脚本「${script.name}」执行完成")
                }
            } catch (e: CancellationException) {
                // stopTask() 已通知，避免重复/过期消息
            } catch (e: Exception) {
                sendStatus("脚本异常：${e.message ?: e.javaClass.simpleName}")
            } finally {
                if (generation == taskGeneration) {
                    running = false
                    OverlayController.updateTaskStatus(null, running = false)
                    RecorderController.updateTaskStatus(null, running = false)
                }
            }
        }
    }

    fun stopTask(notify: Boolean = true) {
        taskGeneration++
        running = false
        taskJob?.cancel()
        taskJob = null
        OverlayController.updateTaskStatus(null, running = false)
        RecorderController.updateTaskStatus(null, running = false)
        if (notify) {
            sendStatus("任务已停止")
        }
    }

    private suspend fun dispatchClickSuspend(
        x: Int,
        y: Int,
        durationMs: Long
    ): Boolean = suspendCancellableCoroutine { continuation ->
        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
            lineTo(x.toFloat(), y.toFloat())
        }

        val stroke = GestureDescription.StrokeDescription(
            path,
            0L,
            durationMs.coerceAtLeast(1L)
        )

        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) {
                        continuation.resume(true)
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) {
                        continuation.resume(false)
                    }
                }
            },
            null
        )

        if (!dispatched && continuation.isActive) {
            continuation.resume(false)
        }
    }

    /**
     * 按轨迹派发一个录制动作。随机距离把整个轨迹整体偏移（形状不变）；
     * 点击时长取录制时长与通用触摸时长的较大者，
     * 滑动时长取录制时长（无效时用通用滑动持续时间兜底）。
     */
    private suspend fun dispatchActionSuspend(
        action: ScriptAction,
        settings: ScriptSettings
    ): Boolean {
        val metrics = resources.displayMetrics
        val maxX = (metrics.widthPixels - 1).coerceAtLeast(0)
        val maxY = (metrics.heightPixels - 1).coerceAtLeast(0)
        val (dx, dy) = randomOffset(settings.randomRadiusPx)

        // 轨迹点过多时抽稀，避免 Path 过长导致手势被系统拒绝
        val sampled = samplePoints(action.points, MAX_TRAJECTORY_POINTS)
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
            if (action.durationMs > 0) action.durationMs else settings.swipeDurationMs
        } else {
            maxOf(action.durationMs, settings.durationMs)
        }.coerceIn(1L, 60_000L)

        return dispatchPathSuspend(path, durationMs)
    }

    private suspend fun dispatchPathSuspend(
        path: Path,
        durationMs: Long
    ): Boolean = suspendCancellableCoroutine { continuation ->
        val stroke = GestureDescription.StrokeDescription(
            path,
            0L,
            durationMs.coerceAtLeast(1L)
        )
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) {
                        continuation.resume(true)
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) {
                        continuation.resume(false)
                    }
                }
            },
            null
        )
        if (!dispatched && continuation.isActive) {
            continuation.resume(false)
        }
    }

    private fun samplePoints(
        points: List<ScriptPoint>,
        maxPoints: Int
    ): List<ScriptPoint> {
        if (points.size <= maxPoints) return points
        val result = mutableListOf<ScriptPoint>()
        val step = (points.size - 1).toDouble() / (maxPoints - 1)
        for (i in 0 until maxPoints) {
            result.add(points[(i * step).toInt().coerceIn(0, points.lastIndex)])
        }
        if (result.last() != points.last()) {
            result[result.lastIndex] = points.last()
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
        val metrics = resources.displayMetrics
        val maxX = metrics.widthPixels.coerceAtLeast(1)
        val maxY = metrics.heightPixels.coerceAtLeast(1)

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
        sendBroadcast(
            Intent(ACTION_STATUS)
                .putExtra(EXTRA_STATUS, message)
                .setPackage(packageName)
        )
    }

    override fun onDestroy() {
        stopTask(notify = false)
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

        @Volatile
        var instance: AutoClickAccessibilityService? = null
            private set
    }
}
