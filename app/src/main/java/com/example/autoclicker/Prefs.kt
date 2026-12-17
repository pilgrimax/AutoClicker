package com.example.autoclicker

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class ClickStep(
    val x: Int,
    val y: Int,
    /** false = 已隐藏：保留点位但执行时跳过（1.7.5 新增，长按准星切换）。 */
    val enabled: Boolean = true
)

data class TaskConfig(
    val intervalMs: Long,
    val durationMs: Long,
    val loopCount: Int,
    /** 点击位置随机距离，单位 PX（与常见点击器一致；1.1 及以前是 dp，加载时自动换算）。 */
    val randomRadiusPx: Int,
    /** 滑动持续时间，单位毫秒（预留参数，后续滑动步骤使用）。 */
    val swipeDurationMs: Long = 300L,
    /** 点击位置偏移纠正开关（预留，当前仅保存）。 */
    val offsetCorrection: Boolean = false,
    val steps: List<ClickStep>
) {
    fun clamped(): TaskConfig = copy(
        intervalMs = intervalMs.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS),
        durationMs = durationMs.coerceIn(20L, 60_000L),
        loopCount = loopCount.coerceIn(0, 1_000_000),
        randomRadiusPx = randomRadiusPx.coerceIn(0, 1000),
        swipeDurationMs = swipeDurationMs.coerceIn(50L, 10_000L)
    )

    companion object {
        // 快速设置「每秒 50 次」对应 20ms 周期，故下限放到 10ms
        const val MIN_INTERVAL_MS = 10L
        const val MAX_INTERVAL_MS = 3_600_000L
    }
}

/** 一套存档：名称 + 完整配置（含点位）。 */
data class Profile(
    val name: String,
    val config: TaskConfig
)

object Prefs {
    private const val PREFS_NAME = "auto_clicker_prefs"
    private const val KEY_INTERVAL = "interval_ms"
    private const val KEY_DURATION = "duration_ms"
    private const val KEY_LOOP = "loop_count"
    private const val KEY_RADIUS_PX = "random_radius_px"
    private const val KEY_RADIUS_DP_LEGACY = "random_radius_dp"
    private const val KEY_SWIPE_DURATION = "swipe_duration_ms"
    private const val KEY_OFFSET_CORRECTION = "offset_correction"
    private const val KEY_STEPS = "steps"
    private const val KEY_SCHEDULED_AT = "scheduled_at"
    private const val KEY_SCHEDULED_SCRIPT_ID = "scheduled_script_id"
    // 连点器点位准星显示开关（沿用旧键名，升级不丢已有设置）
    private const val KEY_SHOW_MARKERS = "show_markers"
    // 录制器点位/手势标记显示开关（1.7.3 新增，默认显示）
    private const val KEY_SHOW_RECORDER_MARKERS = "show_recorder_markers"
    private const val KEY_SHOW_CLOCK_OVERLAY = "show_clock_overlay"
    private const val KEY_CLOCK_OVERLAY_X = "clock_overlay_x"
    private const val KEY_CLOCK_OVERLAY_Y = "clock_overlay_y"
    private const val KEY_CROSS_APP = "cross_app_support"
    private const val KEY_PROFILES = "profiles"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun stepsToJson(steps: List<ClickStep>): JSONArray {
        val array = JSONArray()
        steps.forEach { step ->
            array.put(JSONObject().apply {
                put("x", step.x)
                put("y", step.y)
                put("enabled", step.enabled)
            })
        }
        return array
    }

    private fun stepsFromJson(raw: String?): MutableList<ClickStep> {
        val steps = mutableListOf<ClickStep>()
        try {
            val array = JSONArray(raw ?: "[]")
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                // 旧数据没有 enabled 字段，默认显示/执行
                steps.add(
                    ClickStep(
                        obj.getInt("x"),
                        obj.getInt("y"),
                        obj.optBoolean("enabled", true)
                    )
                )
            }
        } catch (_: Exception) {
            // Ignore corrupted data and use an empty step list.
        }
        return steps
    }

    private fun configToJson(config: TaskConfig): JSONObject = JSONObject().apply {
        put("intervalMs", config.intervalMs)
        put("durationMs", config.durationMs)
        put("loopCount", config.loopCount)
        put("randomRadiusPx", config.randomRadiusPx)
        put("swipeDurationMs", config.swipeDurationMs)
        put("offsetCorrection", config.offsetCorrection)
        put("steps", stepsToJson(config.steps))
    }

    private fun configFromJson(obj: JSONObject): TaskConfig = TaskConfig(
        intervalMs = obj.optLong("intervalMs", 50L),
        durationMs = obj.optLong("durationMs", 20L),
        loopCount = obj.optInt("loopCount", 0),
        randomRadiusPx = obj.optInt("randomRadiusPx", 5),
        swipeDurationMs = obj.optLong("swipeDurationMs", 300L),
        offsetCorrection = obj.optBoolean("offsetCorrection", false),
        steps = stepsFromJson(obj.optJSONArray("steps")?.toString())
    ).clamped()

    fun saveConfig(context: Context, config: TaskConfig) {
        val c = config.clamped()
        prefs(context).edit()
            .putLong(KEY_INTERVAL, c.intervalMs)
            .putLong(KEY_DURATION, c.durationMs)
            .putInt(KEY_LOOP, c.loopCount)
            .putInt(KEY_RADIUS_PX, c.randomRadiusPx)
            .putLong(KEY_SWIPE_DURATION, c.swipeDurationMs)
            .putBoolean(KEY_OFFSET_CORRECTION, c.offsetCorrection)
            .putString(KEY_STEPS, stepsToJson(c.steps).toString())
            .apply()
    }

    fun loadConfig(context: Context): TaskConfig {
        val p = prefs(context)
        // 1.1 及以前随机距离以 dp 保存，首次加载换算成 PX
        val radiusPx = if (p.contains(KEY_RADIUS_PX)) {
            p.getInt(KEY_RADIUS_PX, 5)
        } else if (p.contains(KEY_RADIUS_DP_LEGACY)) {
            val dp = p.getFloat(KEY_RADIUS_DP_LEGACY, 0f)
            (dp * context.resources.displayMetrics.density).toInt()
        } else {
            5
        }
        return TaskConfig(
            intervalMs = p.getLong(KEY_INTERVAL, 50L),
            durationMs = p.getLong(KEY_DURATION, 20L),
            loopCount = p.getInt(KEY_LOOP, 0),
            randomRadiusPx = radiusPx,
            swipeDurationMs = p.getLong(KEY_SWIPE_DURATION, 300L),
            offsetCorrection = p.getBoolean(KEY_OFFSET_CORRECTION, false),
            steps = stepsFromJson(p.getString(KEY_STEPS, "[]"))
        ).clamped()
    }

    /** 只更新点位（拖动准星 / 工具条增删点位时用，不动其他参数）。 */
    fun saveSteps(context: Context, steps: List<ClickStep>) {
        prefs(context).edit()
            .putString(KEY_STEPS, stepsToJson(steps).toString())
            .apply()
    }

    // ---------- 存档 ----------

    fun loadProfiles(context: Context): MutableList<Profile> {
        val result = mutableListOf<Profile>()
        try {
            val array = JSONArray(prefs(context).getString(KEY_PROFILES, "[]") ?: "[]")
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val name = obj.optString("name").ifBlank { "存档 ${i + 1}" }
                val cfgObj = obj.optJSONObject("config") ?: continue
                result.add(Profile(name, configFromJson(cfgObj)))
            }
        } catch (_: Exception) {
            // 存档损坏时按空列表处理
        }
        return result
    }

    fun saveProfiles(context: Context, profiles: List<Profile>) {
        val array = JSONArray()
        profiles.forEach { profile ->
            array.put(JSONObject().apply {
                put("name", profile.name)
                put("config", configToJson(profile.config.clamped()))
            })
        }
        prefs(context).edit().putString(KEY_PROFILES, array.toString()).apply()
    }

    // ---------- 其他开关 ----------

    fun saveScheduledAt(context: Context, time: Long) {
        prefs(context).edit().putLong(KEY_SCHEDULED_AT, time).apply()
    }

    fun getScheduledAt(context: Context): Long =
        prefs(context).getLong(KEY_SCHEDULED_AT, 0L)

    /** 显示连点器点位准星（只由工具条眼睛按钮切换，默认显示）。 */
    fun saveShowClickerMarkers(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_MARKERS, show).apply()
    }

    fun getShowClickerMarkers(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SHOW_MARKERS, true)

    /** 显示录制器点位/手势标记（只由录制窗眼睛按钮切换，默认显示）。 */
    fun saveShowRecorderMarkers(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_RECORDER_MARKERS, show).apply()
    }

    fun getShowRecorderMarkers(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SHOW_RECORDER_MARKERS, true)

    /** 当前时间悬浮窗开关（1.7.2 新增，默认关）。 */
    fun saveShowClockOverlay(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_CLOCK_OVERLAY, show).apply()
    }

    fun getShowClockOverlay(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SHOW_CLOCK_OVERLAY, false)

    /** 时钟浮窗上次拖动位置；-1 表示还没拖过，用默认位置。 */
    fun saveClockOverlayPosition(context: Context, x: Int, y: Int) {
        prefs(context).edit()
            .putInt(KEY_CLOCK_OVERLAY_X, x)
            .putInt(KEY_CLOCK_OVERLAY_Y, y)
            .apply()
    }

    fun getClockOverlayX(context: Context): Int =
        prefs(context).getInt(KEY_CLOCK_OVERLAY_X, -1)

    fun getClockOverlayY(context: Context): Int =
        prefs(context).getInt(KEY_CLOCK_OVERLAY_Y, -1)

    fun saveCrossApp(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CROSS_APP, enabled).apply()
    }

    fun getCrossApp(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CROSS_APP, true)

    fun clearScheduledAt(context: Context) {
        prefs(context).edit()
            .remove(KEY_SCHEDULED_AT)
            .remove(KEY_SCHEDULED_SCRIPT_ID)
            .apply()
    }

    /**
     * 定时任务要执行的录制脚本 id；0 表示执行点击器预设步骤。
     * 与 scheduled_at 一起保存，闹钟触发和开机恢复时据此区分。
     */
    fun saveScheduledScriptId(context: Context, scriptId: Long) {
        prefs(context).edit().putLong(KEY_SCHEDULED_SCRIPT_ID, scriptId).apply()
    }

    fun getScheduledScriptId(context: Context): Long =
        prefs(context).getLong(KEY_SCHEDULED_SCRIPT_ID, 0L)
}
