package com.incremental.reading

import android.content.ContentValues
import org.json.JSONObject

/** 卡片编辑与待办状态变更：单卡增量保存、待办阅读评价、撤销与归档/暂停操作。 */

/**
 * 单卡增量写入（< 10 ms）：
 * - 只更新变更单行与标签表
 * - 巨卡（正文+答案 > 100 万字）直接入 `fts_unindexed` 队列 0 ms 跳过切词（对齐桌面 B2-07）
 * - 普通卡同步更新 FTS 索引
 */
internal fun ScaleStore.cardSave(db: Db, payload: JSONObject): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val id = payload.getString("id")
    val now = System.currentTimeMillis()
    sql.beginTransaction()
    try {
        var nid = -1L
        var prevRev = 0
        sql.rawQuery("SELECT nid,revision FROM main.scale_nodes WHERE id=?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) {
                nid = c.getLong(0)
                prevRev = c.getInt(1)
            }
        }
        val supplied = payload.optString("title", "")
        val title = if (nid > 0 || supplied.isNotBlank()) supplied else {
            var next = 1L
            sql.rawQuery("""SELECT title FROM main.scale_nodes
                WHERE title GLOB '空白卡片([1-9]*)' ORDER BY CAST(substr(title,6) AS INTEGER)""", null).use { rows ->
                while (rows.moveToNext()) {
                    val label = rows.getString(0)
                    val number = label.substring(5, label.length - 1).toLongOrNull() ?: continue
                    if (label != "空白卡片($number)" || number < next) continue
                    if (number > next) break
                    next++
                }
            }
            "空白卡片($next)"
        }
        val content = payload.optString("content", "")
        val answer = payload.optString("answer", "")
        val nextRev = prevRev + 1
        val kind = payload.optString("kind", "topic")
        val folderId = payload.optString("folderId", "folder:unfiled").ifBlank { "folder:unfiled" }
        val deckId = payload.optString("deckId", "review-deck:default").ifBlank { "review-deck:default" }
        val sysFolderId = payload.optString("systemFolderId", "").ifBlank { null }
        val cv = ContentValues().apply {
            put("title", title)
            put("content", content)
            put("answer", answer)
            put("updated_at", payload.optLong("updatedAt", now))
            put("revision", nextRev)
            if (payload.has("priority")) put("priority", payload.optInt("priority", 5))
            if (payload.has("folderId")) put("folder_id", folderId)
            if (payload.has("deckId")) put("deck_id", deckId)
            if (payload.has("systemFolderId")) put("system_folder_id", sysFolderId)
        }
        val isNew = nid <= 0L
        if (!isNew) {
            sql.update("main.scale_nodes", cv, "nid=?", arrayOf(nid.toString()))
        } else {
            val revEnabled = if (kind == "cloze" && payload.optBoolean("reviewEnabled", false)) 1 else 0
            val readEnabled = if (revEnabled == 0 && payload.optBoolean("readingEnabled", true)) 1 else 0
            val readDueAt = payload.optLong("readingDueAt", now)
            val revDueAt = payload.optLong("reviewDueAt", now)
            cv.put("id", id)
            cv.put("kind", kind)
            cv.put("parent_id", payload.optString("parentId", folderId).ifBlank { folderId })
            cv.put("folder_id", folderId)
            if (kind == "cloze") cv.put("deck_id", deckId)
            if (sysFolderId != null) cv.put("system_folder_id", sysFolderId)
            cv.put("position", payload.optLong("position", 0L))
            cv.put("created_at", payload.optString("createdAt", java.time.Instant.ofEpochMilli(now).toString()))
            cv.put("reading_enabled", readEnabled)
            cv.put("reading_due_at", readDueAt)
            cv.put("review_enabled", revEnabled)
            cv.put("review_due_at", revDueAt)
            nid = sql.insertOrThrow("main.scale_nodes", null, cv)
            // O(1) 增量维护物化计数表，百万～数亿卡新建零 rebuildContainerCounts 扫描
            val todoDueDelta = if (readEnabled == 1 && readDueAt <= now) 1 else 0
            sql.execSQL(
                "INSERT INTO main.scale_container_counts(zone,container_id,total_count,due_count) VALUES('todo',?,1,?) " +
                    "ON CONFLICT(zone,container_id) DO UPDATE SET total_count=total_count+1, due_count=due_count+excluded.due_count",
                arrayOf<Any>(folderId, todoDueDelta)
            )
            if (kind == "cloze") {
                val revDueDelta = if (revEnabled == 1 && revDueAt <= now) 1 else 0
                sql.execSQL(
                    "INSERT INTO main.scale_container_counts(zone,container_id,total_count,due_count) VALUES('review',?,1,?) " +
                        "ON CONFLICT(zone,container_id) DO UPDATE SET total_count=total_count+1, due_count=due_count+excluded.due_count",
                    arrayOf<Any>(deckId, revDueDelta)
                )
            }
            if (kind == "material" && sysFolderId != null) {
                sql.execSQL(
                    "INSERT INTO main.scale_container_counts(zone,container_id,total_count,due_count) VALUES('system',?,1,1) " +
                        "ON CONFLICT(zone,container_id) DO UPDATE SET total_count=total_count+1, due_count=due_count+1",
                    arrayOf<Any>(sysFolderId)
                )
            }
        }
        if (payload.has("tags")) {
            sql.delete("main.scale_node_tags", "nid=?", arrayOf(nid.toString()))
            val tags = payload.optJSONArray("tags")
            if (tags != null) {
                val stmt = sql.compileStatement("INSERT OR IGNORE INTO main.scale_node_tags(nid,tag) VALUES(?,?)")
                stmt.use {
                    for (i in 0 until tags.length()) {
                        val tag = tags.optString(i, "").trim()
                        if (tag.isNotEmpty()) {
                            it.bindLong(1, nid)
                            it.bindString(2, tag)
                            it.executeInsert()
                        }
                    }
                }
            }
        }
        val isGiant = (content.length + answer.length) > ScaleSchema.GIANT_CARD_CHARS
        if (isGiant) {
            deleteFtsRow(sql, nid)
            sql.execSQL(
                "INSERT OR REPLACE INTO fts.fts_unindexed(nid,reason,queued_at) VALUES(?,?,?)",
                arrayOf<Any>(nid, "giant", now)
            )
        } else {
            upsertFtsRow(sql, nid, title, content, answer)
            sql.delete("fts.fts_unindexed", "nid=?", arrayOf(nid.toString()))
        }
        sql.execSQL(
            "INSERT OR IGNORE INTO main.scale_sync_op_stream(kind,event_id,node_id,payload_json,created_at) VALUES(?,?,?,?,?)",
            arrayOf<Any>("content", "card:$id:$nextRev", id, "{}", now)
        )
        sql.setTransactionSuccessful()
        return JSONObject().put("ok", true).put("nid", nid).put("id", id).put("revision", nextRev).put("deferredFts", isGiant)
    } finally {
        sql.endTransaction()
    }
}

internal fun ScaleStore.todoGrade(db: Db, payload: JSONObject): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val id = payload.getString("id")
    val rawAction = payload.optString("action", "read")
    val action = if (rawAction == "pause") "dismiss" else rawAction
    val now = payload.optLong("reviewedAt", System.currentTimeMillis())
    val nextDueAt = payload.optLong("nextDueAt", now + 86_400_000L)
    val eventId = payload.optString("eventId", java.util.UUID.randomUUID().toString())

    sql.beginTransaction()
    try {
        var nid = -1L
        var folderId = "folder:unfiled"
        var wasDue = false
        var beforeDueAt = 0L
        var beforeEnabled = 1
        var beforeBuried = 0L
        var curExtraRaw: String? = null
        var beforeReviewEnabled = 0
        var beforeHold = 0
        sql.rawQuery(
            "SELECT nid,COALESCE(folder_id,'folder:unfiled'),reading_enabled,reading_due_at,reading_buried_until,extra_json,review_enabled,hold FROM main.scale_nodes WHERE id=?",
            arrayOf(id)
        ).use { c ->
            check(c.moveToFirst()) { "待办卡片不存在。" }
            nid = c.getLong(0)
            folderId = c.getString(1)
            beforeEnabled = c.getInt(2)
            val enabled = c.getInt(2) == 1
            val dueAt = if (c.isNull(3)) 0L else c.getLong(3)
            val buried = c.getLong(4)
            beforeBuried = buried
            curExtraRaw = if (c.isNull(5)) null else c.getString(5)
            beforeReviewEnabled = c.getInt(6)
            beforeHold = c.getInt(7)
            beforeDueAt = dueAt
            wasDue = enabled && dueAt <= now && buried <= now
        }
        if (action == "dismiss") {
            check(wasDue && beforeHold == 0) { "待办状态已变化，请刷新。" }
            val extra = JSONObject(curExtraRaw ?: "{}")
            val before = JSONObject().put("node_id", id).put("enabled", 1)
                .put("eligible", if (extra.optBoolean("readingEligible", true)) 1 else 0)
                .put("due_at", beforeDueAt).put("buried_until", beforeBuried)
                .put("interval_ms", extra.optLong("readingIntervalMs")).put("reps", extra.optInt("readingReps"))
                .put("last_read_at", extra.opt("readingLastAt") ?: JSONObject.NULL)
            val op = JSONObject().put("id", eventId).put("nodeId", id).put("kind", "reading")
                .put("action", action).put("reviewedAt", now).put("rating", JSONObject.NULL)
                .put("algorithmVersion", JSONObject.NULL).put("details", "{}").put("undoneAt", JSONObject.NULL)
                .put("beforeState", before.toString())
                .put("afterState", before.put("enabled", 0).put("last_read_at", now).put("source", "push").toString())
            sql.execSQL("INSERT INTO sync_pending(event_id,op) VALUES(?,?)", arrayOf(eventId, op.toString()))
        }
        val cv = ContentValues().apply {
            if (action != "bury" && action != "dismiss") put("reading_due_at", nextDueAt)
            put("updated_at", now)
            if (action == "dismiss") put("reading_enabled", 0)
            if (action != "dismiss" && payload.has("readingEnabled")) put("reading_enabled", if (payload.optBoolean("readingEnabled")) 1 else 0)
            if (action == "bury") {
                val until = payload.optLong("buriedUntil", offsetStudyDayStartMs(now, quotaConfig(db, sql, now).dayStartHour, 1))
                put("reading_buried_until", until)
                put("review_buried_until", until)
            }
            if (action == "read" || action == "later") {
                put("reading_buried_until", 0)
                put("review_buried_until", 0)
            }
        }
        // 待办排程字段（周期 / 次数 / 上次时间 / 来源 / 算法到期 / 动作）写回 extra_json，与桌面 reading 状态一致
        val extra = runCatching { JSONObject(curExtraRaw ?: "{}") }.getOrNull() ?: JSONObject()
        for (k in listOf("readingIntervalMs", "readingReps", "readingLastAt", "readingPendingGrade", "readingLastAction", "readingAlgorithmDue")) {
            if (payload.has(k) && !payload.isNull(k)) extra.put(k, payload.get(k))
        }
        if (action == "read" || action == "later") {
            extra.put("readingLastAction", action)
            extra.remove("todoAdjustment")
        } else if (action == "dismiss") {
            extra.put("readingLastAction", "dismiss").put("readingLastAt", now).put("readingPendingGrade", false)
        }
        if (payload.has("readingOrigin")) {
            if (payload.isNull("readingOrigin")) extra.remove("readingOrigin") else extra.put("readingOrigin", payload.get("readingOrigin"))
        }
        // 稍后累计阈值联动：同事务写 later 标签与可选留存判断，并记录回滚凭据
        val laterEffect = payload.optJSONObject("laterEffect")
        var addedLaterTag = false
        var appliedHold = false
        if (laterEffect != null) {
            if (laterEffect.optBoolean("addLaterTag", false)) {
                val hadLater = scalarLong(sql, "SELECT 1 FROM main.scale_node_tags WHERE nid=? AND tag='later' LIMIT 1", arrayOf(nid.toString())) == 1L
                if (!hadLater) {
                    sql.execSQL("INSERT OR IGNORE INTO main.scale_node_tags(nid,tag) VALUES(?,?)", arrayOf<Any>(nid, "later"))
                    addedLaterTag = true
                }
            }
            if (laterEffect.optBoolean("holdCard", false)) {
                val holdSrc = laterEffect.optString("holdSource", "todo").ifBlank { "todo" }
                extra.put("holdSource", holdSrc)
                cv.put("hold", 1)
                cv.put("reading_enabled", 0)
                cv.put("review_enabled", 0)
                sql.execSQL("INSERT OR IGNORE INTO main.scale_node_tags(nid,tag) VALUES(?,?)", arrayOf<Any>(nid, "hold"))
                appliedHold = true
            }
        }
        if (extra.length() > 0) cv.put("extra_json", extra.toString())
        sql.update("main.scale_nodes", cv, "nid=?", arrayOf(nid.toString()))
        if (action == "bury") {
            sql.execSQL("INSERT OR IGNORE INTO main.scale_node_tags(nid,tag) VALUES(?,?)", arrayOf<Any>(nid, "buried"))
        } else if (action == "read" || action == "later") {
            sql.execSQL("DELETE FROM main.scale_node_tags WHERE nid=? AND tag=?", arrayOf<Any>(nid, "buried"))
        }
        val isStillDue = action != "dismiss" && !appliedHold && nextDueAt <= now
        if (wasDue && !isStillDue) {
            sql.execSQL(
                "UPDATE main.scale_container_counts SET due_count = MAX(0, due_count - 1) WHERE zone='todo' AND container_id=?",
                arrayOf(folderId)
            )
        }
        val payloadObj = runCatching { JSONObject(payload.optString("payloadJson", "{}")) }.getOrNull() ?: JSONObject()
        if (addedLaterTag || appliedHold) {
            val effectEventId = laterEffect?.optString("effectEventId", "")?.ifBlank { null }
            payloadObj.put(
                "_laterUndo",
                JSONObject()
                    .put("addedLaterTag", addedLaterTag)
                    .put("appliedHold", appliedHold)
                    .put("beforeHold", beforeHold)
                    .put("beforeReviewEnabled", beforeReviewEnabled)
                    .apply { if (effectEventId != null) put("effectEventId", effectEventId) },
            )
        }
        val finalPayloadJson = payloadObj.toString()
        sql.execSQL(
            "INSERT OR REPLACE INTO hist.hist_reading_log(event_id,nid,node_id,reviewed_at,action,payload_json,undone_at,before_due_at,before_enabled,before_extra,before_buried) VALUES(?,?,?,?,?,?,NULL,?,?,?,?)",
            arrayOf(eventId, nid, id, now, action, finalPayloadJson, beforeDueAt, beforeEnabled, curExtraRaw ?: "{}", beforeBuried)
        )
        sql.execSQL(
            "INSERT OR IGNORE INTO main.scale_sync_op_stream(kind,event_id,node_id,payload_json,created_at) VALUES(?,?,?,?,?)",
            arrayOf<Any>("reading", eventId, id, finalPayloadJson, now)
        )
        sql.setTransactionSuccessful()
        return JSONObject().put("ok", true).put("nid", nid).put("eventId", eventId).put("nextDueAt", nextDueAt)
            .put("beforeDueAt", beforeDueAt).put("beforeEnabled", beforeEnabled)
    } finally {
        sql.endTransaction()
    }
}

/** 撤销一次待办评价（对齐桌面 undo）：恢复待办到期与启用状态，标记历史撤销并移除待同步操作。 */
internal fun ScaleStore.undoReadingGrade(db: Db, payload: JSONObject): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    val eventId = payload.getString("eventId")
    val now = System.currentTimeMillis()
    sql.beginTransaction()
    try {
        var nid = -1L
        var nodeId = ""
        var beforeDueAt = 0L
        var beforeEnabled = 1
        var beforeExtra: String? = null
        var beforeBuried = 0L
        var histAction = "read"
        var histPayload: String? = null
        sql.rawQuery(
            "SELECT nid,node_id,before_due_at,before_enabled,before_extra,before_buried,action,payload_json FROM hist.hist_reading_log WHERE event_id=? AND undone_at IS NULL",
            arrayOf(eventId)
        ).use { c ->
            check(c.moveToFirst()) { "没有可撤销的操作。" }
            nid = c.getLong(0)
            nodeId = c.getString(1)
            beforeDueAt = if (c.isNull(2)) 0L else c.getLong(2)
            beforeEnabled = if (c.isNull(3)) 1 else c.getInt(3)
            beforeExtra = if (c.isNull(4)) null else c.getString(4)
            beforeBuried = if (c.isNull(5)) 0L else c.getLong(5)
            histAction = if (c.isNull(6)) "read" else c.getString(6)
            histPayload = if (c.isNull(7)) null else c.getString(7)
        }
        val laterUndo = histPayload?.let { runCatching { JSONObject(it).optJSONObject("_laterUndo") }.getOrNull() }
        val cv = ContentValues().apply {
            put("reading_due_at", beforeDueAt)
            put("reading_enabled", beforeEnabled)
            put("reading_buried_until", beforeBuried)
            if (histAction == "bury") put("review_buried_until", beforeBuried)
            if (laterUndo != null && laterUndo.optBoolean("appliedHold", false)) {
                put("hold", laterUndo.optInt("beforeHold", 0))
                put("review_enabled", laterUndo.optInt("beforeReviewEnabled", 0))
            }
            if (!beforeExtra.isNullOrBlank()) put("extra_json", beforeExtra)
            put("updated_at", now)
        }
        sql.update("main.scale_nodes", cv, "nid=?", arrayOf(nid.toString()))
        if (beforeBuried <= now) {
            sql.execSQL("DELETE FROM main.scale_node_tags WHERE nid=? AND tag=?", arrayOf<Any>(nid, "buried"))
        }
        if (laterUndo != null) {
            if (laterUndo.optBoolean("addedLaterTag", false)) {
                sql.execSQL("DELETE FROM main.scale_node_tags WHERE nid=? AND tag='later'", arrayOf<Any>(nid))
            }
            if (laterUndo.optBoolean("appliedHold", false)) {
                sql.execSQL("DELETE FROM main.scale_node_tags WHERE nid=? AND tag='hold'", arrayOf<Any>(nid))
            }
        }
        sql.execSQL("UPDATE hist.hist_reading_log SET undone_at=? WHERE event_id=?", arrayOf(now, eventId))
        sql.execSQL("DELETE FROM main.scale_sync_op_stream WHERE kind='reading' AND event_id=?", arrayOf(eventId))
        // 同步：正式评价已发送则不可撤销，bury 只改本地排程
        val pendingDeleted = sql.delete("sync_pending", "event_id=?", arrayOf(eventId))
        if (histAction in setOf("read", "later", "dismiss")) check(pendingDeleted == 1) { "评价已发送，无法撤销。" }
        val effectEventId = laterUndo?.optString("effectEventId", "")?.ifBlank { null }
        if (effectEventId != null) {
            val effDeleted = sql.delete("sync_pending", "event_id=?", arrayOf(effectEventId))
            check(effDeleted == 1) { "稍后标注已发送，无法撤销。" }
        }
        rebuildContainerCounts(sql, now)
        sql.setTransactionSuccessful()
        return JSONObject().put("ok", true).put("nid", nid).put("id", nodeId)
    } finally {
        sql.endTransaction()
    }
}
