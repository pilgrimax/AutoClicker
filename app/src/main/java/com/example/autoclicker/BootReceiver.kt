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
            AlarmScheduler.scheduleAt(context, scheduledAt)
        } else {
            Prefs.clearScheduledAt(context)
        }
    }
}
