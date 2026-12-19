package com.example.autoclicker

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 连点器和录制器共用的运行日志，仅保留最近 100 条。 */
object AppLog {
    private const val MAX_LINES = 100
    private val entries = StringBuilder()

    @Synchronized
    fun append(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        entries.append("[$time] $message\n")
        var lines = entries.count { it == '\n' }
        while (lines > MAX_LINES) {
            val index = entries.indexOf("\n")
            if (index < 0) break
            entries.delete(0, index + 1)
            lines--
        }
    }

    @Synchronized
    fun text(): String = entries.toString()
}
