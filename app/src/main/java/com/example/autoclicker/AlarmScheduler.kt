package com.example.autoclicker

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

object AlarmScheduler {

    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        return alarmManager.canScheduleExactAlarms()
    }

    /**
     * 设置单次定时：scriptId = 0 执行连点器（profileName 非空时用该
     * 存档的点位/参数，空用当前配置），非 0 执行对应录制器脚本。
     * 同一时刻只保留一个定时任务。
     */
    fun scheduleAt(
        context: Context,
        time: Long,
        scriptId: Long = 0L,
        profileName: String = ""
    ): Boolean {
        if (!canScheduleExact(context)) return false

        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = AlarmReceiver.ACTION_RUN
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        alarmManager.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            time,
            pendingIntent
        )
        Prefs.saveScheduledAt(context, time)
        Prefs.saveScheduledScriptId(context, scriptId)
        Prefs.saveScheduledProfileName(
            context,
            if (scriptId == 0L) profileName else ""
        )
        return true
    }

    fun cancel(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = AlarmReceiver.ACTION_RUN
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.cancel(pendingIntent)
        Prefs.clearScheduledAt(context)
    }

    /** 按时/分/秒算下一次触发时间：今天该时刻已过则顺延到明天。 */
    fun scheduleNextFromPicker(
        context: Context,
        hour: Int,
        minute: Int,
        second: Int = 0
    ): Long {
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, second)
            set(Calendar.MILLISECOND, 0)
            if (!after(now)) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return target.timeInMillis
    }

    private const val REQUEST_CODE = 1001
}
