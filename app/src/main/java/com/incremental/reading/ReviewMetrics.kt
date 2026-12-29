package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** 统计事实不依赖可重放的评价后状态。Anki 的负间隔以秒计。 */
internal object ReviewMetrics {
    private fun JSONObject?.number(key: String): Number? =
        (this?.opt(key) as? Number)?.takeIf { it.toDouble().isFinite() }

    private fun parse(raw: String?) = if (raw == null || raw == "null") null
        else runCatching { JSONObject(raw) }.getOrNull()

    fun shortRepeat(details: String?) = details?.contains("\"shortTermRepeat\"") == true &&
        parse(details)?.optBoolean("shortTermRepeat") == true

    fun facts(before: JSONObject?, details: JSONObject?, fallback: Int? = null): JSONObject {
        val anki = details?.optJSONObject("anki")
        val kind = anki.number("type")?.toInt()
        val interval = anki.number("lastIvl")?.toDouble()?.let { if (it < 0) -it / 86400.0 else it }
            ?: before.number("finalIntervalDays") ?: before.number("scheduledDays")
        return JSONObject()
            .put("beforeStage", kind?.takeIf { it in 0..3 }?.plus(1) ?: before.number("state") ?: fallback)
            .put("beforeDayLearning", before.number("dayLearning") ?: 0)
            .put("interval", interval)
            .put("durationMs", details.number("durationMs") ?: anki.number("time"))
            .put("kind", kind).put("factor", anki.number("factor"))
    }

    fun snapshot(before: String?, details: String?, fallback: Int?): JSONObject {
        val fact = facts(parse(before), parse(details), fallback)
        val interval = fact.remove("interval")
        if (shortRepeat(details)) fact.put("shortTermRepeat", true)
        return fact.put("ivl", interval).put("lastInterval", interval).put("dur", fact.remove("durationMs"))
    }

    // 旧桌面库可能已把 Anki type 原样写入 before_stage。按原始详情修正，兼容无 JSON1 的系统。
    fun repairImportedStages(sql: SQLiteDatabase) {
        sql.compileStatement("UPDATE hist.hist_review_log SET before_stage=? WHERE seq=?").use { update ->
            sql.rawQuery("""SELECT seq,before_stage,before_state,details FROM hist.hist_review_log
                WHERE before_stage IS NULL OR instr(details,'"anki"')>0 ORDER BY seq""", null).use { c ->
                while (c.moveToNext()) {
                    val stage = snapshot(c.getString(2), c.getString(3), null).optInt("beforeStage", -1)
                    if (stage !in 0..4 || (!c.isNull(1) && stage == c.getInt(1))) continue
                    update.bindLong(1, stage.toLong())
                    update.bindLong(2, c.getLong(0))
                    update.executeUpdateDelete()
                }
            }
        }
    }
}
