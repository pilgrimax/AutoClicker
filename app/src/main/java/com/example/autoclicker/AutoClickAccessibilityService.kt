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

                        val point = randomPoint(step, config.randomRadiusDp)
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

    private fun randomPoint(step: ClickStep, radiusDp: Float): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        val maxX = metrics.widthPixels.coerceAtLeast(1)
        val maxY = metrics.heightPixels.coerceAtLeast(1)

        if (radiusDp <= 0f) {
            return step.x.coerceIn(0, maxX - 1) to step.y.coerceIn(0, maxY - 1)
        }

        val radiusPx = radiusDp * metrics.density
        val angle = Math.toRadians(Random.nextDouble(0.0, 360.0))
        val distance = sqrt(Random.nextDouble()) * radiusPx
        val dx = (cos(angle) * distance).roundToInt()
        val dy = (sin(angle) * distance).roundToInt()

        return (step.x + dx).coerceIn(0, maxX - 1) to
            (step.y + dy).coerceIn(0, maxY - 1)
    }

    private fun sendStatus(message: String) {
        OverlayController.updateTaskStatus(message, running)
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

        @Volatile
        var instance: AutoClickAccessibilityService? = null
            private set
    }
}
