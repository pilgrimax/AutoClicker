package com.example.autoclicker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RUN) return

        Prefs.clearScheduledAt(context)
        val service = AutoClickAccessibilityService.instance
        val config = Prefs.loadConfig(context)
        if (service != null && config.steps.isNotEmpty()) {
            // RTC_WAKEUP only wakes the CPU for onReceive; keep it awake
            // briefly so the first gesture is not lost to immediate sleep.
            val powerManager =
                context.getSystemService(PowerManager::class.java)
            val wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "AutoClicker:alarm"
            )
            wakeLock.acquire(10_000L)
            service.startTask(config)
        } else if (service != null) {
            showNotification(
                context,
                "没有预设步骤",
                "定时任务已触发，但没有预设点击步骤，请先添加步骤。"
            )
        } else {
            showNotification(
                context,
                "辅助功能服务未运行",
                "请先开启本应用的辅助功能服务，定时任务才能执行。"
            )
        }
    }

    private fun showNotification(context: Context, title: String, message: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val channelId = "auto_clicker_status"
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "任务状态",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "显示自动点击任务的运行状态"
            }
            manager.createNotificationChannel(channel)
        }

        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()

        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
    }

    companion object {
        const val ACTION_RUN = "com.example.autoclicker.ACTION_RUN"
        private const val NOTIFICATION_ID = 2001
    }
}
