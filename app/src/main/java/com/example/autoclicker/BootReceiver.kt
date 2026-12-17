package com.example.autoclicker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val scheduledAt = Prefs.getScheduledAt(context)
        if (scheduledAt <= 0L) return

        val scriptId = Prefs.getScheduledScriptId(context)
        if (scheduledAt > System.currentTimeMillis()) {
            // 恢复定时：scriptId = 0 为连点器，非 0 为录制器脚本
            AlarmScheduler.scheduleAt(context, scheduledAt, scriptId)
        } else {
            Prefs.clearScheduledAt(context)
        }
    }
}
