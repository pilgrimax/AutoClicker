package com.example.autoclicker

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class ClickStep(
    val x: Int,
    val y: Int
)

data class TaskConfig(
    val intervalMs: Long,
    val durationMs: Long,
    val loopCount: Int,
    val randomRadiusDp: Float,
    val steps: List<ClickStep>
)

object Prefs {
    private const val PREFS_NAME = "auto_clicker_prefs"
    private const val KEY_INTERVAL = "interval_ms"
    private const val KEY_DURATION = "duration_ms"
    private const val KEY_LOOP = "loop_count"
    private const val KEY_RADIUS = "random_radius_dp"
    private const val KEY_STEPS = "steps"
    private const val KEY_SCHEDULED_AT = "scheduled_at"
    private const val KEY_SHOW_MARKERS = "show_markers"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveConfig(context: Context, config: TaskConfig) {
        val array = JSONArray()
        config.steps.forEach { step ->
            array.put(
                JSONObject().apply {
                    put("x", step.x)
                    put("y", step.y)
                }
            )
        }

        prefs(context).edit()
            .putLong(KEY_INTERVAL, config.intervalMs)
            .putLong(KEY_DURATION, config.durationMs)
            .putInt(KEY_LOOP, config.loopCount)
            .putFloat(KEY_RADIUS, config.randomRadiusDp)
            .putString(KEY_STEPS, array.toString())
            .apply()
    }

    fun loadConfig(context: Context): TaskConfig {
        val p = prefs(context)
        val steps = mutableListOf<ClickStep>()
        val raw = p.getString(KEY_STEPS, "[]") ?: "[]"

        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                steps.add(ClickStep(obj.getInt("x"), obj.getInt("y")))
            }
        } catch (_: Exception) {
            // Ignore corrupted data and use an empty step list.
        }

        return TaskConfig(
            intervalMs = p.getLong(KEY_INTERVAL, 1000L).coerceIn(50L, 3_600_000L),
            durationMs = p.getLong(KEY_DURATION, 80L).coerceIn(20L, 60_000L),
            loopCount = p.getInt(KEY_LOOP, 1).coerceIn(0, 1_000_000),
            randomRadiusDp = p.getFloat(KEY_RADIUS, 0f).coerceIn(0f, 200f),
            steps = steps
        )
    }

    fun saveScheduledAt(context: Context, time: Long) {
        prefs(context).edit().putLong(KEY_SCHEDULED_AT, time).apply()
    }

    fun getScheduledAt(context: Context): Long =
        prefs(context).getLong(KEY_SCHEDULED_AT, 0L)

    fun saveShowMarkers(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_MARKERS, show).apply()
    }

    fun getShowMarkers(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SHOW_MARKERS, true)

    fun clearScheduledAt(context: Context) {
        prefs(context).edit().remove(KEY_SCHEDULED_AT).apply()
    }
}
