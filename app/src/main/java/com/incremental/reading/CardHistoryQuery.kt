package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 读取单卡复习、待办与状态/管理操作历史（同时兼容快照库与大库 hist 分库，按索引查单卡零全表扫描）。 */
internal fun Db.cardHistory(nodeId: String): String {
    val reviews = JSONArray()
    val readings = JSONArray()
    val operations = JSONArray()
    if (nodeId.isBlank()) {
        return JSONObject().put("reviews", reviews).put("readings", readings).put("operations", operations).toString()
    }
    val sql = readableDatabase
    val seenRev = HashSet<String>()
    val seenRead = HashSet<String>()
    val seenOp = HashSet<String>()

    fun putReview(
        eventId: String,
        at: Long,
        rating: Int,
        beforeRaw: String?,
        afterRaw: String?,
        detailsRaw: String?,
        undoneAt: Long?,
    ) {
        if (eventId.isNotEmpty() && !seenRev.add(eventId)) return
        val before = beforeRaw?.let { runCatching { JSONObject(it) }.getOrNull() }
        val after = afterRaw?.let { runCatching { JSONObject(it) }.getOrNull() }
        val details = detailsRaw?.let { runCatching { JSONObject(it) }.getOrNull() }
        val anki = details?.optJSONObject("anki")
        val intervalDays: Any = when {
            anki != null && anki.has("ivl") -> {
                val ivl = anki.optDouble("ivl", Double.NaN)
                if (ivl.isNaN()) JSONObject.NULL else if (ivl < 0) -ivl / 86400.0 else ivl
            }
            after?.has("finalIntervalDays") == true -> after.optDouble("finalIntervalDays")
            after?.has("scheduledDays") == true -> after.optDouble("scheduledDays")
            else -> JSONObject.NULL
        }
        reviews.put(
            JSONObject()
                .put("id", eventId)
                .put("at", at)
                .put("rating", rating)
                .put("intervalDays", intervalDays)
                .put("stability", after?.opt("stability") ?: JSONObject.NULL)
                .put("difficulty", after?.opt("difficulty") ?: JSONObject.NULL)
                .put("beforeStage", before?.opt("state") ?: JSONObject.NULL)
                .put("undone", undoneAt != null),
        )
    }

    // 1. 快照库主复习日志
    runCatching {
        sql.rawQuery(
            """SELECT event_id,reviewed_at,rating,before_state,after_state,details,undone_at
               FROM review_log WHERE node_id=? ORDER BY reviewed_at DESC,rowid DESC LIMIT 500""",
            arrayOf(nodeId),
        ).use { c ->
            while (c.moveToNext()) {
                putReview(
                    c.getString(0) ?: "",
                    c.getLong(1),
                    c.getInt(2),
                    if (c.isNull(3)) null else c.getString(3),
                    if (c.isNull(4)) null else c.getString(4),
                    if (c.isNull(5)) null else c.getString(5),
                    if (c.isNull(6)) null else c.getLong(6),
                )
            }
        }
    }

    // 2. 大库 hist 复习日志 & 待办日志
    runCatching {
        sql.rawQuery(
            """SELECT event_id,reviewed_at,rating,before_state,after_state,details,undone_at
               FROM hist.hist_review_log WHERE node_id=? ORDER BY reviewed_at DESC,seq DESC LIMIT 500""",
            arrayOf(nodeId),
        ).use { c ->
            while (c.moveToNext()) {
                putReview(
                    c.getString(0) ?: "",
                    c.getLong(1),
                    c.getInt(2),
                    if (c.isNull(3)) null else c.getString(3),
                    if (c.isNull(4)) null else c.getString(4),
                    if (c.isNull(5)) null else c.getString(5),
                    if (c.isNull(6)) null else c.getLong(6),
                )
            }
        }
    }
    runCatching {
        sql.rawQuery(
            """SELECT event_id,reviewed_at,action,undone_at
               FROM hist.hist_reading_log WHERE node_id=? ORDER BY reviewed_at DESC,seq DESC LIMIT 500""",
            arrayOf(nodeId),
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: ""
                if (id.isNotEmpty() && !seenRead.add(id)) continue
                readings.put(
                    JSONObject()
                        .put("id", id)
                        .put("at", c.getLong(1))
                        .put("action", c.getString(2) ?: "")
                        .put("undone", !c.isNull(3)),
                )
            }
        }
    }

    // 3. 同步操作流中的状态变更与重置/归零事件
    fun putOpRow(
        eventId: String,
        kind: String,
        at: Long,
        action: String?,
        beforeRaw: String?,
        afterRaw: String?,
        detailsRaw: String?,
        undoneAt: Long?,
    ) {
        if (kind != "schedule" && kind != "clear") return
        if (eventId.isNotEmpty() && !seenOp.add(eventId)) return
        operations.put(
            JSONObject()
                .put("id", eventId)
                .put("kind", kind)
                .put("at", at)
                .put("action", action ?: "")
                .put("beforeState", beforeRaw ?: "")
                .put("afterState", afterRaw ?: "")
                .put("details", detailsRaw ?: "{}")
                .put("undone", undoneAt != null),
        )
    }

    runCatching {
        sql.rawQuery(
            """SELECT event_id,kind,reviewed_at,action,before_state,after_state,details,undone_at
               FROM scale_sync_op_stream WHERE node_id=? AND kind IN ('schedule','clear')
               ORDER BY reviewed_at DESC,rowid DESC LIMIT 500""",
            arrayOf(nodeId),
        ).use { c ->
            while (c.moveToNext()) {
                putOpRow(
                    c.getString(0) ?: "",
                    c.getString(1) ?: "",
                    c.getLong(2),
                    if (c.isNull(3)) null else c.getString(3),
                    if (c.isNull(4)) null else c.getString(4),
                    if (c.isNull(5)) null else c.getString(5),
                    if (c.isNull(6)) null else c.getString(6),
                    if (c.isNull(7)) null else c.getLong(7),
                )
            }
        }
    }
    runCatching {
        sql.rawQuery("SELECT event_id,op FROM sync_pending ORDER BY rowid DESC LIMIT 500", null).use { c ->
            while (c.moveToNext()) {
                val op = runCatching { JSONObject(c.getString(1)) }.getOrNull() ?: continue
                if (op.optString("nodeId") != nodeId) continue
                putOpRow(
                    op.optString("id", c.getString(0) ?: ""),
                    op.optString("kind", ""),
                    op.optLong("reviewedAt", 0L),
                    op.optString("action", ""),
                    op.optString("beforeState", ""),
                    op.optString("afterState", ""),
                    op.optString("details", "{}"),
                    if (op.isNull("undoneAt")) null else op.optLong("undoneAt"),
                )
            }
        }
    }

    return JSONObject()
        .put("reviews", reviews)
        .put("readings", readings)
        .put("operations", operations)
        .toString()
}
