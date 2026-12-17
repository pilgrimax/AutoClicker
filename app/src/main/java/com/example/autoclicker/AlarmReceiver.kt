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

        // 先读脚本 id 再清除。scriptId = 0 是 1.7.0 以前点击器步骤的
        // 旧定时：点击步骤已集成到录制器，旧定时到点不再执行，通知重设
        val scriptId = Prefs.getScheduledScriptId(context)
        Prefs.clearScheduledAt(context)
        val service = AutoClickAccessibilityService.instance
        if (scriptId != 0L) {
            runScheduledScript(context, service, scriptId)
            return
        }
        showNotification(
            context,
            "旧版定时已取消",
            "点击步骤已集成到录制器，请到录制器选择脚本重新设置定时。"
        )
    }

    private fun runScheduledScript(
        context: Context,
        service: AutoClickAccessibilityService?,
        scriptId: Long
    ) {
        val script = ScriptStore.findScript(context, scriptId)
        when {
            service == null -> showNotification(
                context,
                "辅助功能服务未运行",
                "请先开启本应用的辅助功能服务，定时脚本才能执行。"
            )
            script == null -> showNotification(
                context,
                "定时脚本不存在",
                "定时任务要执行的录制脚本已被删除，请重新设置定时。"
            )
            script.actions.isEmpty() -> showNotification(
                context,
                "脚本没有动作",
                "定时脚本「${script.name}」还没有录制动作，请先录制。"
            )
            else -> {
                val powerManager =
                    context.getSystemService(PowerManager::class.java)
                val wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "AutoClicker:alarm"
                )
                wakeLock.acquire(10_000L)
                service.startScript(script)
            }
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
