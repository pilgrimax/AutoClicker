package com.example.autoclicker

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 轨迹点（屏幕绝对坐标，单位 PX）。 */
data class ScriptPoint(val x: Int, val y: Int)

/**
 * 录制的一个动作：
 * - type = "click"：单点点击/长按，points 只有一个点，durationMs 为按下时长；
 * - type = "swipe"：滑动，points 为轨迹点序列，durationMs 为滑动总时长。
 * delayBeforeMs 为与上一个动作结束之间的间隔（第一个动作固定为 0，
 * 手动用 ＋ 添加的动作取通用设置的点击周期）。
 */
data class ScriptAction(
    val type: String,
    val points: List<ScriptPoint>,
    val durationMs: Long,
    val delayBeforeMs: Long
) {
    val isSwipe: Boolean get() = type == TYPE_SWIPE

    companion object {
        const val TYPE_CLICK = "click"
        const val TYPE_SWIPE = "swipe"
    }
}

/**
 * 录制器通用设置（每个脚本一份，默认值与常见录制器一致）：
 * 点击周期 1000MS、触摸时长 10MS、执行次数 0 = 无限、随机距离 0PX、
 * 滑动持续时间 500MS。
 *
 * 回放时各参数的作用：
 * - loopCount：整个脚本循环次数，0 = 无限；
 * - intervalMs：手动添加动作的默认间隔，以及两轮循环之间的停顿；
 *   录制动作之间优先按录制时的真实间隔回放；
 * - durationMs：点击动作的最短触摸时长（录制时长更长时按录制时长）；
 * - swipeDurationMs：滑动动作无有效录制时长时的兜底时长；
 * - randomRadiusPx：每个动作整体随机偏移的半径（轨迹形状不变）；
 * - returnAfterLoop：默认关闭（与常见录制器一致，只执行录制动作，
 *   如录一个下滑就只下滑）；开启后每轮执行完按相反顺序反向重放滑动，
 *   回到录制起始位置，避免下一轮/下次执行从滑动后的页面位置继续。
 */
data class ScriptSettings(
    val intervalMs: Long = 1000L,
    val durationMs: Long = 10L,
    val loopCount: Int = 0,
    val randomRadiusPx: Int = 0,
    val swipeDurationMs: Long = 500L,
    val returnAfterLoop: Boolean = false
) {
    fun clamped(): ScriptSettings = copy(
        intervalMs = intervalMs.coerceIn(0L, 3_600_000L),
        durationMs = durationMs.coerceIn(1L, 60_000L),
        loopCount = loopCount.coerceIn(0, 1_000_000),
        randomRadiusPx = randomRadiusPx.coerceIn(0, 1000),
        swipeDurationMs = swipeDurationMs.coerceIn(50L, 60_000L)
    )
}

/** 一套录制脚本：名称 + 通用设置 + 动作列表。 */
data class RecordScript(
    val id: Long,
    val name: String,
    val settings: ScriptSettings = ScriptSettings(),
    val actions: List<ScriptAction> = emptyList()
) {
    /** 一轮回放的大致时长（间隔 + 动作时长），仅用于列表展示。 */
    val estimatedDurationMs: Long
        get() = actions.sumOf { it.delayBeforeMs + it.durationMs }
}

/** 脚本存储：JSON 存 SharedPreferences（与点击器配置同一文件、不同键）。 */
object ScriptStore {

    private const val PREFS_NAME = "auto_clicker_prefs"
    private const val KEY_SCRIPTS = "record_scripts"
    private const val KEY_RETURN_DEFAULT_OFF_MIGRATED = "return_default_off_migrated_v168"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadScripts(context: Context): MutableList<RecordScript> {
        val result = mutableListOf<RecordScript>()
        try {
            val array = JSONArray(prefs(context).getString(KEY_SCRIPTS, "[]") ?: "[]")
            for (i in 0 until array.length()) {
                scriptFromJson(array.getJSONObject(i))?.let { result.add(it) }
            }
        } catch (_: Exception) {
            // 脚本数据损坏时按空列表处理，不影响点击器功能
        }
        // 1.6.8 一次性迁移：旧版默认开启「执行后返回起始位置」，
        // 录一个下滑回放会下滑+上滑。统一改为关闭，需要的用户在
        // 通用设置里重新打开；迁移后用户再改的设置不再被覆盖。
        if (!prefs(context).getBoolean(KEY_RETURN_DEFAULT_OFF_MIGRATED, false)) {
            for (i in result.indices) {
                if (result[i].settings.returnAfterLoop) {
                    result[i] = result[i].copy(
                        settings = result[i].settings.copy(returnAfterLoop = false)
                    )
                }
            }
            prefs(context).edit()
                .putBoolean(KEY_RETURN_DEFAULT_OFF_MIGRATED, true).apply()
            saveScripts(context, result)
        }
        return result
    }

    fun saveScripts(context: Context, scripts: List<RecordScript>) {
        val array = JSONArray()
        scripts.forEach { array.put(scriptToJson(it)) }
        // commit 同步落盘：apply 异步写在进程被杀/重启时可能丢失，
        // 表现为脚本保存了却不见。脚本数据量小，同步写无感。
        prefs(context).edit().putString(KEY_SCRIPTS, array.toString()).commit()
    }

    fun findScript(context: Context, id: Long): RecordScript? =
        loadScripts(context).firstOrNull { it.id == id }

    /** 新增或更新单个脚本（按 id 匹配），其余脚本不动。 */
    fun upsertScript(context: Context, script: RecordScript) {
        val scripts = loadScripts(context)
        val index = scripts.indexOfFirst { it.id == script.id }
        if (index >= 0) {
            scripts[index] = script
        } else {
            scripts.add(script)
        }
        saveScripts(context, scripts)
    }

    fun deleteScript(context: Context, id: Long) {
        val scripts = loadScripts(context)
        scripts.removeAll { it.id == id }
        saveScripts(context, scripts)
    }

    /** 导出为可分享的 JSON 文本（与存储格式一致，方便日后导入）。 */
    fun exportJson(script: RecordScript): String =
        scriptToJson(script).toString(2)

    private fun scriptToJson(script: RecordScript): JSONObject = JSONObject().apply {
        put("id", script.id)
        put("name", script.name)
        val s = script.settings.clamped()
        put("settings", JSONObject().apply {
            put("intervalMs", s.intervalMs)
            put("durationMs", s.durationMs)
            put("loopCount", s.loopCount)
            put("randomRadiusPx", s.randomRadiusPx)
            put("swipeDurationMs", s.swipeDurationMs)
            put("returnAfterLoop", s.returnAfterLoop)
        })
        val actions = JSONArray()
        script.actions.forEach { action ->
            val points = JSONArray()
            action.points.forEach { point ->
                points.put(JSONArray().put(point.x).put(point.y))
            }
            actions.put(JSONObject().apply {
                put("type", action.type)
                put("points", points)
                put("durationMs", action.durationMs)
                put("delayBeforeMs", action.delayBeforeMs)
            })
        }
        put("actions", actions)
    }

    private fun scriptFromJson(obj: JSONObject): RecordScript? {
        val id = obj.optLong("id", 0L)
        if (id == 0L) return null
        val name = obj.optString("name").ifBlank { "未命名脚本" }
        val s = obj.optJSONObject("settings")
        val settings = ScriptSettings(
            intervalMs = s?.optLong("intervalMs", 1000L) ?: 1000L,
            durationMs = s?.optLong("durationMs", 10L) ?: 10L,
            loopCount = s?.optInt("loopCount", 0) ?: 0,
            randomRadiusPx = s?.optInt("randomRadiusPx", 0) ?: 0,
            swipeDurationMs = s?.optLong("swipeDurationMs", 500L) ?: 500L,
            returnAfterLoop = s?.optBoolean("returnAfterLoop", false) ?: false
        ).clamped()

        val actions = mutableListOf<ScriptAction>()
        val actionsArray = obj.optJSONArray("actions")
        if (actionsArray != null) {
            for (i in 0 until actionsArray.length()) {
                val a = actionsArray.optJSONObject(i) ?: continue
                val points = mutableListOf<ScriptPoint>()
                val pointsArray = a.optJSONArray("points")
                if (pointsArray != null) {
                    for (j in 0 until pointsArray.length()) {
                        val pair = pointsArray.optJSONArray(j) ?: continue
                        if (pair.length() >= 2) {
                            points.add(ScriptPoint(pair.optInt(0), pair.optInt(1)))
                        }
                    }
                }
                if (points.isEmpty()) continue
                val type = if (a.optString("type") == ScriptAction.TYPE_SWIPE && points.size > 1) {
                    ScriptAction.TYPE_SWIPE
                } else {
                    ScriptAction.TYPE_CLICK
                }
                actions.add(
                    ScriptAction(
                        type = type,
                        points = if (type == ScriptAction.TYPE_CLICK) {
                            listOf(points.first())
                        } else {
                            points
                        },
                        durationMs = a.optLong("durationMs", 50L).coerceIn(1L, 60_000L),
                        delayBeforeMs = a.optLong("delayBeforeMs", 0L).coerceIn(0L, 3_600_000L)
                    )
                )
            }
        }
        return RecordScript(id = id, name = name, settings = settings, actions = actions)
    }
}
