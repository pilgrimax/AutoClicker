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

        // 先读脚本 id / 存档名再清除。scriptId = 0 执行连点器
        // （存档名非空用该存档配置），非 0 执行对应录制器脚本。
        val scriptId = Prefs.getScheduledScriptId(context)
        val profileName = Prefs.getScheduledProfileName(context)
        Prefs.clearScheduledAt(context)
        val service = AutoClickAccessibilityService.instance
        if (scriptId != 0L) {
            runScheduledScript(context, service, scriptId)
            return
        }
        runScheduledClicker(context, service, profileName)
    }

    private fun runScheduledClicker(
        context: Context,
        service: AutoClickAccessibilityService?,
        profileName: String
    ) {
        // 选了存档就用存档的点位/参数（1.7.9），没选才用当前配置
        val profile = if (profileName.isBlank()) {
            null
        } else {
            Prefs.loadProfiles(context).firstOrNull { it.name == profileName }
        }
        val config = profile?.config ?: Prefs.loadConfig(context)
        val sourceLabel = if (profileName.isBlank()) {
            "连点器"
        } else {
            "连点器存档「$profileName」"
        }
        when {
            service == null -> showNotification(
                context,
                "辅助功能服务未运行",
                "请先开启本应用的辅助功能服务，定时连点器才能执行。"
            )
            profileName.isNotBlank() && profile == null -> showNotification(
                context,
                "定时存档不存在",
                "定时任务要执行的存档「$profileName」已被删除，请重新设置定时。"
            )
            config.steps.isEmpty() -> showNotification(
                context,
                "连点器没有点位",
                "定时任务要执行的$sourceLabel 还没有点位，请先添加点位。"
            )
            config.steps.none { it.enabled } -> showNotification(
                context,
                "连点器点位全部已隐藏",
                "定时任务要执行的$sourceLabel 点位都已隐藏，请长按准星恢复显示。"
            )
            else -> {
                val powerManager =
                    context.getSystemService(PowerManager::class.java)
                val wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "AutoClicker:alarm"
                )
                wakeLock.acquire(10_000L)
                // 用存档执行时先把存档载入当前配置，工具条准星才和
                // 实际执行的点位一致
                if (profile != null) {
                    Prefs.saveConfig(context, config)
                }
                // 定时启动也要弹出悬浮工具条，否则没法停止（1.7.8）
                if (!OverlayController.showToolbar(context)) {
                    showNotification(
                        context,
                        "悬浮窗无法显示",
                        "定时连点器的工具条无法显示，请检查悬浮窗权限后重试。"
                    )
                    return
                }
                service.startTask(config)
            }
        }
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
                if (!ScriptOverlayController.canDrawOverlays(context)) {
                    showNotification(
                        context,
                        "悬浮窗权限未开启",
                        "定时脚本需要在脚本浮窗中显示并控制，请先授予悬浮窗权限。"
                    )
                    return
                }
                val powerManager =
                    context.getSystemService(PowerManager::class.java)
                val wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "AutoClicker:alarm"
                )
                wakeLock.acquire(10_000L)
                // 与手动启动一致：先显示该脚本的浮窗行，停止/关闭都在浮窗行操作
                if (!ScriptOverlayController.startScriptInOverlay(context, script)) {
                    showNotification(
                        context,
                        "定时脚本未启动",
                        "脚本「${script.name}」的浮窗无法显示，请检查悬浮窗权限后重试。"
                    )
                }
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
