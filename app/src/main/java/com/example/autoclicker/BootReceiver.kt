package com.example.autoclicker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val scheduledAt = Prefs.getScheduledAt(context)
        if (scheduledAt <= 0L) return

        if (scheduledAt > System.currentTimeMillis()) {
            // 恢复时保留原任务类型（点击器步骤或录制脚本）
            AlarmScheduler.scheduleAt(
                context,
                scheduledAt,
                Prefs.getScheduledScriptId(context)
            )
        } else {
            Prefs.clearScheduledAt(context)
        }
    }
}
