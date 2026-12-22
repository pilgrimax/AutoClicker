package com.example.autoclicker

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 录制器定时启动弹窗（1.7.0 起精确到秒）：
 * 顶部实时显示当前时间（精确到秒，每 200ms 刷新对齐整秒），
 * 下方时/分/秒三个滚轮选择触发时刻；今天该时刻已过自动顺延到明天。
 * 主界面定时卡、脚本列表时钟图标、录制悬浮窗时钟图标共用。
 * 复用 AlarmScheduler 精确闹钟机制，同一时刻只保留一个定时。
 */
object ScheduleUi {

    fun formatDateTime(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            .format(Date(time))

    fun formatClock(time: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(time))

    /** 启动倒计时文本（1.7.9）：剩余时间精确到秒，向上取整到触发时刻。 */
    fun formatCountdown(remainingMs: Long): String {
        val totalSeconds = ((remainingMs + 999L) / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return "启动倒计时 %02d:%02d:%02d".format(hours, minutes, seconds)
    }

    /**
     * 给时/分/秒滚轮设范围、循环滚动和两位补零显示（1.8.1 重做）：
     * 去掉系统默认的长分隔线（改透明、高度 0），选中行改由滚轮
     * 背后的圆角高亮框标示（见主界面布局与弹窗 pickerColumn）；
     * 字号放大、滚轮加高拉开上下数字间距，禁止点按弹出键盘输入。
     * 主界面定时卡与录制器定时弹窗共用同一套样式。
     */
    fun setupPicker(picker: NumberPicker, maxValue: Int, value: Int) {
        picker.minValue = 0
        picker.maxValue = maxValue
        picker.wrapSelectorWheel = true
        picker.setFormatter { "%02d".format(it) }
        picker.value = value.coerceIn(0, maxValue)
        picker.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            picker.textSize = 20f * picker.resources.displayMetrics.scaledDensity
            picker.textColor = UiStyle.TEXT_PRIMARY
            picker.selectionDividerHeight = 0
        }
        try {
            val dividerField = NumberPicker::class.java
                .getDeclaredField("mSelectionDivider")
            dividerField.isAccessible = true
            dividerField.set(
                picker,
                ColorDrawable(android.graphics.Color.TRANSPARENT)
            )
            val heightField = NumberPicker::class.java
                .getDeclaredField("mSelectionDividerHeight")
            heightField.isAccessible = true
            heightField.setInt(picker, 0)
        } catch (_: Exception) {
            // 个别 ROM 反射受限时保持系统默认分隔线，不影响选择
        }
    }

    /**
     * 弹出定时设置。asOverlay 时以悬浮窗类型显示（从录制悬浮窗打开）。
     * 设置成功回调触发时间；已有定时指向本脚本时提供「取消定时」，
     * 取消成功回调 null。缺精确闹钟权限时跳转系统授权页、不设置。
     */
    fun showScheduleDialog(
        context: Context,
        script: RecordScript,
        asOverlay: Boolean,
        onChanged: (Long?) -> Unit
    ) {
        if (script.actions.isEmpty()) {
            toast(context, "脚本还没有动作，先录制或手动添加再设定时")
            return
        }
        if (!RecorderController.isAccessibilityEnabled(context)) {
            toast(context, "请先开启辅助功能权限")
            RecorderController.openAccessibilitySettings(context)
            return
        }
        if (!AlarmScheduler.canScheduleExact(context)) {
            toast(context, "请允许本应用使用精确闹钟")
            openExactAlarmSettings(context)
            return
        }

        val scheduledAt = Prefs.getScheduledAt(context)
        val hasOwnSchedule = scheduledAt > System.currentTimeMillis() &&
            Prefs.getScheduledScriptId(context) == script.id
        val initial = Calendar.getInstance().apply {
            if (hasOwnSchedule) timeInMillis = scheduledAt
        }

        val padding = UiStyle.dp(context, 16)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, UiStyle.dp(context, 4), padding, 0)
        }
        val clockText = TextView(context).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(UiStyle.TEXT_PRIMARY)
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium",
                android.graphics.Typeface.NORMAL
            )
        }
        container.addView(clockText)
        val countdownText = TextView(context).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(UiStyle.PRIMARY_DARK)
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium",
                android.graphics.Typeface.NORMAL
            )
            visibility = if (hasOwnSchedule) {
                android.view.View.VISIBLE
            } else {
                android.view.View.GONE
            }
        }
        container.addView(countdownText)
        if (hasOwnSchedule) {
            container.addView(TextView(context).apply {
                text = "已设置定时：${formatDateTime(scheduledAt)} 执行「${script.name}」"
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(UiStyle.TEXT_SECONDARY)
            })
        }

        // 1.8.1：去掉大片浅绿底，选中行只留圆角高亮框（与主界面一致）
        val pickerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiStyle.dp(context, 4) }
        }
        fun pickerColumn(label: String, maxValue: Int, value: Int): NumberPicker {
            val picker = NumberPicker(context).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    UiStyle.dp(context, 72), UiStyle.dp(context, 120),
                    Gravity.CENTER
                )
            }
            setupPicker(picker, maxValue, value)
            val wheel = android.widget.FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    UiStyle.dp(context, 84), UiStyle.dp(context, 120)
                )
                // 选中行高亮框：居中圆角浅绿底，数字滚过其上
                addView(android.view.View(context).apply {
                    background = GradientDrawable().apply {
                        cornerRadius = UiStyle.dp(context, 12).toFloat()
                        setColor(0xFFE7F5EC.toInt())
                        setStroke(UiStyle.dp(context, 1), 0xFFBFE3CC.toInt())
                    }
                    layoutParams = android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        UiStyle.dp(context, 44),
                        Gravity.CENTER
                    )
                })
                addView(picker)
            }
            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
                addView(wheel)
                addView(TextView(context).apply {
                    text = label
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setTextColor(UiStyle.TEXT_SECONDARY)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = UiStyle.dp(context, 2) }
                })
            }
            pickerRow.addView(column)
            return picker
        }
        val hourPicker = pickerColumn(
            "时", 23, initial.get(Calendar.HOUR_OF_DAY)
        )
        val minutePicker = pickerColumn(
            "分", 59, initial.get(Calendar.MINUTE)
        )
        // 时/分、 分/秒之间加冒号分隔（与主界面定时卡一致）
        fun colonView() = TextView(context).apply {
            text = ":"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(UiStyle.TEXT_SECONDARY)
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium",
                android.graphics.Typeface.NORMAL
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, UiStyle.dp(context, 120)
            )
        }
        pickerRow.addView(colonView(), 1)
        val secondPicker = pickerColumn(
            "秒", 59, initial.get(Calendar.SECOND)
        )
        pickerRow.addView(colonView(), 3)
        container.addView(pickerRow)
        val previewText = TextView(context).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(UiStyle.PRIMARY_DARK)
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium",
                android.graphics.Typeface.NORMAL
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiStyle.dp(context, 8) }
        }
        fun refreshPreview() {
            val target = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, hourPicker.value)
                set(Calendar.MINUTE, minutePicker.value)
                set(Calendar.SECOND, secondPicker.value)
                set(Calendar.MILLISECOND, 0)
            }
            val dayLabel = if (target.timeInMillis > System.currentTimeMillis()) {
                "今天"
            } else {
                "明天"
            }
            previewText.text = "将设置为 $dayLabel " +
                "%02d:%02d:%02d".format(
                    hourPicker.value, minutePicker.value, secondPicker.value
                )
        }
        listOf(hourPicker, minutePicker, secondPicker).forEach { picker ->
            picker.setOnValueChangedListener { _, _, _ -> refreshPreview() }
        }
        refreshPreview()
        container.addView(previewText)
        container.addView(TextView(context).apply {
            text = "到点自动显示该脚本浮窗并开始执行；停止和关闭都在浮窗内操作。" +
                "今天该时刻已过则顺延到明天，定时执行需要亮屏解锁。"
            textSize = 12f
            setTextColor(UiStyle.TEXT_SECONDARY)
        })

        val handler = Handler(Looper.getMainLooper())
        val clockRunnable = object : Runnable {
            override fun run() {
                val now = System.currentTimeMillis()
                clockText.text = "当前时间 ${formatClock(now)}"
                if (hasOwnSchedule) {
                    val remaining = scheduledAt - now
                    if (remaining > 0L) {
                        countdownText.text = formatCountdown(remaining)
                    } else {
                        countdownText.visibility = android.view.View.GONE
                    }
                }
                handler.postDelayed(this, 200L)
            }
        }

        val builder = AlertDialog.Builder(context)
            .setTitle("定时执行「${script.name}」")
            .setView(container)
            .setPositiveButton("设置定时") { _, _ ->
                val time = AlarmScheduler.scheduleNextFromPicker(
                    context,
                    hourPicker.value,
                    minutePicker.value,
                    secondPicker.value
                )
                if (AlarmScheduler.scheduleAt(context, time, script.id)) {
                    toast(context, "已设置定时：${formatDateTime(time)}")
                    onChanged(time)
                } else {
                    toast(context, "定时任务设置失败，请允许精确闹钟")
                    openExactAlarmSettings(context)
                }
            }
            .setNegativeButton("取消", null)
        if (hasOwnSchedule) {
            builder.setNeutralButton("取消定时") { _, _ ->
                AlarmScheduler.cancel(context)
                toast(context, "已取消定时任务")
                onChanged(null)
            }
        }
        val dialog = builder.create()
        dialog.setOnDismissListener { handler.removeCallbacks(clockRunnable) }
        if (asOverlay) {
            dialog.window?.setType(
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            )
        }
        dialog.show()
        handler.post(clockRunnable)
    }

    private fun openExactAlarmSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            toast(context, "请在系统设置中手动允许精确闹钟")
        }
    }

    private fun toast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}
