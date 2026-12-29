package com.incremental.reading

import android.content.ContentValues
import org.json.JSONObject

/**
 * 卡片排程状态操作（对齐桌面 pause / bury / hold / setDue / priority），并同步维护 extra_json 与物化计数。
 * op: pauseReview | resumeReview | pauseReading | resumeReading | bury | unbury | hold | unhold | priority | setReviewDue | setReadingDue
 */
internal fun ScaleStore.cardStateOp(db: Db, payload: JSONObject): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val id = payload.getString("id")
    val op = payload.getString("op")
    val now = System.currentTimeMillis()
    sql.beginTransaction()
    try {
        var nid = -1L
        var kind = "topic"
        var extraRaw: String? = null
        var revEnabled = 0
        var readEnabled = 0
        var reviewDue = 0L
        var readingDue = 0L
        sql.rawQuery(
            "SELECT nid,kind,extra_json,review_enabled,reading_enabled,review_due_at,reading_due_at FROM main.scale_nodes WHERE id=?",
            arrayOf(id)
        ).use { c ->
            check(c.moveToFirst()) { "卡片不存在。" }
            nid = c.getLong(0)
            kind = c.getString(1) ?: "topic"
            extraRaw = if (c.isNull(2)) null else c.getString(2)
            revEnabled = c.getInt(3)
            readEnabled = c.getInt(4)
            reviewDue = if (c.isNull(5)) 0L else c.getLong(5)
            readingDue = if (c.isNull(6)) 0L else c.getLong(6)
        }
        val extra = runCatching { JSONObject(extraRaw ?: "{}") }.getOrNull() ?: JSONObject()
        val cv = ContentValues().apply {
            put("updated_at", now)
            put("revision", scalarLong(sql, "SELECT revision FROM main.scale_nodes WHERE nid=?", arrayOf(nid.toString())) + 1)
        }
        var tagAdd: String? = null
        var tagRemove: String? = null
        when (op) {
            "pauseReview", "resumeReview" -> {
                if (kind != "cloze") throw IllegalArgumentException("只有检测卡可以切换复习状态。")
                val enable = op == "resumeReview"
                val cfg = quotaConfig(db, sql, now)
                cv.put("review_enabled", if (enable) 1 else 0)
                cv.put("reading_enabled", if (enable) 0 else 1)
                if (!enable) {
                    val waitDue = offsetStudyDayStartMs(now, cfg.dayStartHour, cfg.newCardWaitDays)
                    cv.put("reading_due_at", waitDue)
                    cv.put("reading_buried_until", 0)
                    extra.put("readingReps", 0)
                    extra.put("readingIntervalMs", 0)
                    extra.put("readingPendingGrade", false)
                    extra.remove("readingLastAt")
                    extra.remove("readingLastAction")
                    extra.remove("readingAlgorithmDue")
                    extra.remove("todoAdjustment")
                    extra.remove("holdSource")
                    val origin = JSONObject()
                        .put("read", cfg.readingInitialDays)
                        .put("later", cfg.readingLaterDays)
                        .put("sort", cfg.newCardSortBaseDays)
                        .put("paused", true)
                    if (cfg.readingPendingDays != 1) origin.put("pending", cfg.readingPendingDays)
                    extra.put("readingOrigin", origin)
                } else if (payload.optString("memoryMode", "preserve") == "new") {
                    cv.put("review_due_at", now)
                    cv.put("review_buried_until", 0)
                    cv.put("reading_buried_until", 0)
                    cv.put("review_stage", 0)
                    cv.put("day_learning", 0)
                    extra.put("stage", 0)
                    extra.remove("fsrsState")
                    extra.remove("state")
                    tagRemove = "buried"
                }
            }
            "pauseReading", "resumeReading" -> {
                cv.put("reading_enabled", if (op == "resumeReading") 1 else 0)
            }
            "bury" -> {
                val cfg = quotaConfig(db, sql, now)
                val until = offsetStudyDayStartMs(now, cfg.dayStartHour, 1)
                cv.put("review_buried_until", until)
                cv.put("reading_buried_until", until)
                tagAdd = "buried"
            }
            "unbury" -> {
                cv.put("review_buried_until", 0)
                cv.put("reading_buried_until", 0)
                tagRemove = "buried"
            }
            "hold" -> {
                val curStage = extractReviewStageAndDayLearning(extraRaw).first
                val isPausedTodo = kind == "cloze" && readEnabled == 1 && (
                    curStage > 0 || extra.optJSONObject("readingOrigin")?.optBoolean("paused", false) == true
                )
                val source = when {
                    kind == "cloze" && revEnabled == 1 -> "review"
                    isPausedTodo -> "pausedTodo"
                    kind == "cloze" && readEnabled == 1 -> "todo"
                    kind == "cloze" -> "disabled"
                    else -> if (readEnabled == 1) "todo" else "completed"
                }
                extra.put("holdSource", source)
                cv.put("hold", 1)
                cv.put("review_enabled", 0)
                cv.put("reading_enabled", 0)
                tagAdd = "hold"
            }
            "unhold" -> {
                val source = extra.optString("holdSource", "")
                extra.remove("holdSource")
                cv.put("hold", 0)
                val cloze = kind == "cloze"
                cv.put("review_enabled", if (source == "review" && cloze) 1 else 0)
                // 已完成的主题/提取卡取消留存判断后仍保持已完成（reading_enabled=0），绝不重新激活回待办
                cv.put("reading_enabled", if (source == "todo" || source == "pausedTodo" || (source == "convertedReview" && !cloze)) 1 else 0)
                tagRemove = "hold"
            }
            "priority" -> {
                cv.put("priority", payload.optInt("priority", 5).coerceIn(0, 10))
                if (payload.has("readingDueAt") && !payload.isNull("readingDueAt")) {
                    cv.put("reading_due_at", payload.optLong("readingDueAt", readingDue))
                }
                if (payload.has("readingIntervalMs") && !payload.isNull("readingIntervalMs")) {
                    extra.put("readingIntervalMs", payload.optLong("readingIntervalMs", 0L))
                }
                if (payload.has("todoAdjustment")) {
                    if (payload.isNull("todoAdjustment")) extra.remove("todoAdjustment")
                    else extra.put("todoAdjustment", payload.get("todoAdjustment"))
                }
            }
            "setReviewDue" -> {
                val due = payload.optLong("dueAt", reviewDue)
                cv.put("review_due_at", due)
                cv.put("review_buried_until", 0)
                val fsrs = extra.optJSONObject("fsrsState") ?: extra.optJSONObject("state")
                if (fsrs != null) {
                    fsrs.put("dueAt", java.time.Instant.ofEpochMilli(due).toString())
                    extra.put("fsrsState", fsrs)
                }
                tagRemove = "buried"
            }
            "setReadingDue" -> {
                cv.put("reading_due_at", payload.optLong("dueAt", readingDue))
                cv.put("reading_buried_until", 0)
                tagRemove = "buried"
            }
            else -> throw IllegalArgumentException("不支持的操作。")
        }
        cv.put("extra_json", extra.toString())
        sql.update("main.scale_nodes", cv, "nid=?", arrayOf(nid.toString()))
        if (tagAdd != null) {
            sql.execSQL("INSERT OR IGNORE INTO main.scale_node_tags(nid,tag) VALUES(?,?)", arrayOf<Any>(nid, tagAdd))
        }
        if (tagRemove != null) {
            sql.execSQL("DELETE FROM main.scale_node_tags WHERE nid=? AND tag=?", arrayOf<Any>(nid, tagRemove))
        }
        sql.execSQL(
            "INSERT OR IGNORE INTO main.scale_sync_op_stream(kind,event_id,node_id,payload_json,created_at) VALUES(?,?,?,?,?)",
            arrayOf<Any>("schedule", "op:" + java.util.UUID.randomUUID().toString(), id, JSONObject().put("op", op).toString(), now)
        )
        rebuildContainerCounts(sql, now)
        sql.setTransactionSuccessful()
    } finally {
        sql.endTransaction()
    }
    return cardGet(db, id) ?: JSONObject().put("missing", true)
}
