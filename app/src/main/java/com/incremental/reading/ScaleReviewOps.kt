package com.incremental.reading

import android.content.ContentValues
import org.json.JSONArray
import org.json.JSONObject

/** 复习评分与 FSRS-6 批量重排：单卡复习提交、撤销、训练样本游标与批量更新。 */

internal fun ScaleStore.reviewGrade(db: Db, payload: JSONObject): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val id = payload.getString("id")
    val rating = payload.getInt("rating")
    require(rating in 1..4) { "无效评分。" }
    val algVer = payload.optString("algorithmVersion", "ts-fsrs/6.0.0:FSRS-6")
    require(!algVer.contains("FSRS-7", ignoreCase = true)) { "禁止使用 FSRS-7。" }
    val now = payload.optLong("reviewedAt", System.currentTimeMillis())
    val nextDueAt = payload.optLong("nextDueAt", now + 86_400_000L)
    val eventId = payload.optString("eventId", java.util.UUID.randomUUID().toString())

    sql.beginTransaction()
    try {
        var nid = -1L
        var deckId = "review-deck:default"
        var wasDue = false
        var curExtraRaw: String? = null
        var beforeDueAt = 0L
        var beforeStage = 0
        var beforeRevEnabled = 1
        var beforeReadEnabled = 0
        var beforeReadDueAt = 0L
        var beforeReadBuried = 0L
        sql.rawQuery(
            "SELECT nid,COALESCE(deck_id,'review-deck:default'),review_enabled,review_due_at,review_buried_until,extra_json,reading_enabled,reading_due_at,reading_buried_until FROM main.scale_nodes WHERE id=?",
            arrayOf(id)
        ).use { c ->
            check(c.moveToFirst()) { "复习卡片不存在。" }
            nid = c.getLong(0)
            deckId = c.getString(1)
            beforeRevEnabled = c.getInt(2)
            val enabled = beforeRevEnabled == 1
            val dueAt = if (c.isNull(3)) 0L else c.getLong(3)
            val buried = c.getLong(4)
            curExtraRaw = if (c.isNull(5)) null else c.getString(5)
            beforeReadEnabled = c.getInt(6)
            beforeReadDueAt = if (c.isNull(7)) 0L else c.getLong(7)
            beforeReadBuried = c.getLong(8)
            beforeDueAt = dueAt
            beforeStage = stageOfExtra(curExtraRaw)
            wasDue = enabled && dueAt <= now && buried <= now
        }
        val cv = ContentValues().apply {
            put("review_due_at", nextDueAt)
            put("review_buried_until", 0)
            put("reading_buried_until", 0)
            put("updated_at", now)
        }
        val extra = runCatching { JSONObject(curExtraRaw ?: "{}") }.getOrNull() ?: JSONObject()
        val afterRaw = payload.optString("afterState", "")
        if (afterRaw.isNotBlank() && afterRaw != "{}") {
            val after = runCatching { JSONObject(afterRaw) }.getOrNull()
            if (after != null && after.length() > 0) {
                extra.put("fsrsState", after)
                if (after.has("state") && !after.isNull("state")) {
                    val nextStage = parseStageCode(after.opt("state")?.toString()?.trim()?.lowercase())
                    extra.put("stage", nextStage)
                    cv.put("review_stage", nextStage)
                }
                val dlRaw = after.opt("dayLearning")?.toString()?.trim()?.lowercase()
                cv.put("day_learning", if (dlRaw == "1" || dlRaw == "true") 1 else 0)
            }
        }
        // leech 联动（标注与可选待办暂停）：与评分同事务落库，撤销时一并还原
        val leechApply = payload.optJSONObject("leechApply")
        var addedLeechTag = false
        var leechSuspended = false
        if (leechApply != null) {
            if (leechApply.optBoolean("addLeechTag", false)) {
                val hadLeech = scalarLong(sql, "SELECT 1 FROM main.scale_node_tags WHERE nid=? AND tag='leech' LIMIT 1", arrayOf(nid.toString())) == 1L
                if (!hadLeech) {
                    sql.execSQL("INSERT OR IGNORE INTO main.scale_node_tags(nid,tag) VALUES(?,?)", arrayOf<Any>(nid, "leech"))
                    addedLeechTag = true
                }
            }
            if (leechApply.optBoolean("suspendToTodo", false)) {
                leechSuspended = true
                cv.put("review_enabled", 0)
                cv.put("reading_enabled", 1)
                cv.put("reading_due_at", leechApply.optLong("pauseDueAt", now))
                cv.put("reading_buried_until", 0)
                extra.put("readingReps", 0)
                extra.put("readingIntervalMs", 0)
                extra.put("readingPendingGrade", false)
                extra.remove("readingLastAt")
                extra.remove("todoAdjustment")
                leechApply.optJSONObject("pauseOrigin")?.let { extra.put("readingOrigin", it) }
            }
        }
        if (extra.length() > 0) cv.put("extra_json", extra.toString())
        sql.update("main.scale_nodes", cv, "nid=?", arrayOf(nid.toString()))
        sql.execSQL("DELETE FROM main.scale_node_tags WHERE nid=? AND tag='buried'", arrayOf<Any>(nid))

        val buriedParents = if (payload.optBoolean("buryDirectParents", false)) {
            val cfg = quotaConfig(db, sql, now)
            val exceptParent = payload.optString("exceptParentId", "").ifBlank { null }
            buryDirectPrereqParentsInTx(sql, cfg, loadDeckParents(sql), nid, exceptParent, now)
        } else JSONArray()

        if (wasDue && (nextDueAt > now || leechSuspended)) {
            sql.execSQL(
                "UPDATE main.scale_container_counts SET due_count = MAX(0, due_count - 1) WHERE zone='review' AND container_id=?",
                arrayOf(deckId)
            )
        }
        val beforeStateJson = payload.optString("beforeState", "").takeIf { it.isNotBlank() && it != "{}" }
            ?: runCatching { JSONObject(curExtraRaw ?: "{}").optJSONObject("fsrsState")?.toString() }.getOrNull()
            ?: "{}"
        val detailsObj = runCatching { JSONObject(payload.optString("details", "{}")) }.getOrNull() ?: JSONObject()
        if (addedLeechTag || leechSuspended || buriedParents.length() > 0) {
            detailsObj.put(
                "_scaleUndo",
                JSONObject()
                    .put("addedLeechTag", addedLeechTag)
                    .put("leechSuspended", leechSuspended)
                    .put("beforeRevEnabled", beforeRevEnabled)
                    .put("beforeReadEnabled", beforeReadEnabled)
                    .put("beforeReadDueAt", beforeReadDueAt)
                    .put("beforeReadBuried", beforeReadBuried)
                    .put("beforeExtra", curExtraRaw ?: "{}")
                    .put("buriedParents", buriedParents),
            )
        }
        val detailsJson = detailsObj.toString()
        sql.execSQL(
            """
            INSERT OR REPLACE INTO hist.hist_review_log(
                event_id,nid,node_id,deck_id,reviewed_at,rating,algorithm_version,before_state,after_state,details,undone_at,before_stage,before_due_at
            ) VALUES(?,?,?,?,?,?,?,?,?,?,NULL,?,?)
            """.trimIndent(),
            arrayOf<Any>(
                eventId, nid, id, deckId, now, rating, algVer,
                beforeStateJson, payload.optString("afterState", "{}"), detailsJson, beforeStage, beforeDueAt,
            )
        )
        sql.execSQL(
            "INSERT OR IGNORE INTO main.scale_sync_op_stream(kind,event_id,node_id,payload_json,created_at) VALUES(?,?,?,?,?)",
            arrayOf<Any>("review", eventId, id, detailsJson, now)
        )
        sql.setTransactionSuccessful()
        return JSONObject().put("ok", true).put("nid", nid).put("eventId", eventId)
            .put("nextDueAt", nextDueAt).put("beforeDueAt", beforeDueAt).put("beforeStage", beforeStage)
            .put("buriedParents", buriedParents).put("leechSuspended", leechSuspended)
    } finally {
        sql.endTransaction()
    }
}

/** 撤销一次复习评分（对齐桌面 undo）：恢复到期与 FSRS 排程，标记历史撤销并移除待同步操作。 */
internal fun ScaleStore.undoReviewGrade(db: Db, payload: JSONObject): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    val eventId = payload.getString("eventId")
    val now = System.currentTimeMillis()
    sql.beginTransaction()
    try {
        var nid = -1L
        var nodeId = ""
        var deckId = "review-deck:default"
        var beforeStage = 0
        var beforeDueAt = 0L
        var beforeState: String? = null
        var histDetails: String? = null
        sql.rawQuery(
            "SELECT nid,node_id,deck_id,before_stage,before_due_at,before_state,details FROM hist.hist_review_log WHERE event_id=? AND undone_at IS NULL",
            arrayOf(eventId)
        ).use { c ->
            check(c.moveToFirst()) { "没有可撤销的操作。" }
            nid = c.getLong(0)
            nodeId = c.getString(1)
            deckId = c.getString(2) ?: "review-deck:default"
            beforeStage = if (c.isNull(3)) 0 else c.getInt(3)
            beforeDueAt = if (c.isNull(4)) 0L else c.getLong(4)
            beforeState = if (c.isNull(5)) null else c.getString(5)
            histDetails = if (c.isNull(6)) null else c.getString(6)
        }
        val scaleUndo = histDetails?.let { runCatching { JSONObject(it).optJSONObject("_scaleUndo") }.getOrNull() }
        var curExtra: String? = null
        sql.rawQuery("SELECT extra_json FROM main.scale_nodes WHERE nid=?", arrayOf(nid.toString())).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) curExtra = c.getString(0)
        }
        val baseExtraStr = scaleUndo?.optString("beforeExtra", "")?.takeIf { it.isNotBlank() } ?: curExtra ?: "{}"
        val extra = runCatching { JSONObject(baseExtraStr) }.getOrNull() ?: JSONObject()
        val before = beforeState?.takeIf { it.isNotBlank() && it != "{}" && it != "null" }?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (before != null && before.length() > 0) extra.put("fsrsState", before)
        else if (beforeStage == 0) extra.remove("fsrsState")
        extra.put("stage", beforeStage)
        val cv = ContentValues().apply {
            put("review_due_at", beforeDueAt)
            put("review_stage", beforeStage)
            put("day_learning", before?.optInt("dayLearning", 0) ?: 0)
            if (scaleUndo != null && scaleUndo.optBoolean("leechSuspended", false)) {
                put("review_enabled", scaleUndo.optInt("beforeRevEnabled", 1))
                put("reading_enabled", scaleUndo.optInt("beforeReadEnabled", 0))
                put("reading_due_at", scaleUndo.optLong("beforeReadDueAt", 0L))
                put("reading_buried_until", scaleUndo.optLong("beforeReadBuried", 0L))
            }
            put("extra_json", extra.toString())
            put("updated_at", now)
        }
        sql.update("main.scale_nodes", cv, "nid=?", arrayOf(nid.toString()))
        if (scaleUndo != null) {
            if (scaleUndo.optBoolean("addedLeechTag", false)) {
                sql.execSQL("DELETE FROM main.scale_node_tags WHERE nid=? AND tag='leech'", arrayOf<Any>(nid))
            }
            val parents = scaleUndo.optJSONArray("buriedParents")
            if (parents != null) {
                for (i in 0 until parents.length()) {
                    val p = parents.optJSONObject(i) ?: continue
                    val pNid = p.optLong("nid", -1L)
                    val buriedAt = p.optLong("buriedAt", 0L)
                    if (pNid <= 0L || buriedAt <= 0L) continue
                    val changed = sql.compileStatement(
                        "UPDATE main.scale_nodes SET review_buried_until=0, reading_buried_until=0, updated_at=? WHERE nid=? AND review_buried_until=?",
                    ).use { st ->
                        st.bindLong(1, now); st.bindLong(2, pNid); st.bindLong(3, buriedAt)
                        st.executeUpdateDelete()
                    }
                    if (changed > 0) {
                        sql.execSQL("DELETE FROM main.scale_node_tags WHERE nid=? AND tag='buried'", arrayOf<Any>(pNid))
                    }
                }
            }
        }
        sql.execSQL("UPDATE hist.hist_review_log SET undone_at=? WHERE event_id=?", arrayOf(now, eventId))
        sql.execSQL("DELETE FROM main.scale_sync_op_stream WHERE kind='review' AND event_id=?", arrayOf(eventId))
        // 同步：与快照模式一致，只允许撤回尚未发送的评价（sent 后 sync_pending 已清）
        val pendingDeleted = sql.delete("sync_pending", "event_id=?", arrayOf(eventId))
        check(pendingDeleted == 1) { "评价已发送，无法撤销。" }
        sql.delete("review_log", "event_id=?", arrayOf(eventId))
        rebuildContainerCounts(sql, now)
        sql.setTransactionSuccessful()
        return JSONObject().put("ok", true).put("nid", nid).put("id", nodeId).put("deckId", deckId)
    } finally {
        sql.endTransaction()
    }
}

internal fun ScaleStore.fsrs6TrainingCursor(
    db: Db,
    deckId: String?,
    sinceMs: Long,
    afterSeq: Long,
    limit: Int = 2000
): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    val safeLimit = limit.coerceIn(1, 5000)
    val args = ArrayList<String>()
    // 单牌组走 hist.idx_hist_review_deck_seq(deck_id, seq) WHERE undone_at IS NULL 部分索引；
    // 全库游标用 +r.undone_at IS NULL 避免误选 deck_id 前导部分索引，直走 INTEGER PRIMARY KEY (rowid>?)，
    // 10^9 十亿级复习日志下恒为纯 O(log N + batchSize)、零 TEMP B-TREE！
    val hasDeck = !deckId.isNullOrBlank() && deckId != "__all__"
    val deckFilter = if (hasDeck) {
        args.add(deckId!!)
        "r.deck_id = ? AND "
    } else ""
    val activeCond = if (hasDeck) "r.undone_at IS NULL" else "+r.undone_at IS NULL"
    args.add(afterSeq.toString())
    args.add(sinceMs.toString())

    val rows = JSONArray()
    var lastSeq = afterSeq
    var hasMore = false
    sql.rawQuery(
        """
        SELECT r.seq, r.nid, r.node_id, r.reviewed_at, r.rating, r.algorithm_version
        FROM hist.hist_review_log r
        WHERE ${deckFilter}r.seq > ? AND r.reviewed_at >= ? AND $activeCond
        ORDER BY r.seq ASC
        LIMIT ${safeLimit + 1}
        """.trimIndent(),
        args.toTypedArray()
    ).use { c ->
        var idx = 0
        while (c.moveToNext()) {
            if (idx >= safeLimit) { hasMore = true; break }
            val seq = c.getLong(0)
            lastSeq = seq
            rows.put(
                JSONObject()
                    .put("seq", seq)
                    .put("nid", c.getLong(1))
                    .put("nodeId", c.getString(2))
                    .put("reviewedAt", c.getLong(3))
                    .put("rating", c.getInt(4))
                    .put("algorithmVersion", if (c.isNull(5)) "FSRS-6" else c.getString(5))
            )
            idx++
        }
    }
    return JSONObject()
        .put("rows", rows)
        .put("count", rows.length())
        .put("nextSeq", lastSeq)
        .put("hasMore", hasMore)
}

/**
 * FSRS-6 改参重排分批落盘（O(batchSize) 增量更新物化计数，10^8 行下绝不扫全表！）。
 */
internal fun ScaleStore.fsrs6RescheduleBatch(db: Db, updatesJson: String, refreshCounts: Boolean = true): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    val arr = JSONArray(updatesJson)
    var updated = 0
    val now = System.currentTimeMillis()
    val deckDelta = HashMap<String, Long>()
    sql.beginTransaction()
    try {
        val updStmt = sql.compileStatement("UPDATE main.scale_nodes SET review_due_at=?, updated_at=?, extra_json=? WHERE nid=?")
        updStmt.use { s ->
            for (i in 0 until arr.length()) {
                val u = arr.getJSONObject(i)
                val id = u.getString("id")
                val nextDue = u.getLong("dueAt")
                var nid = -1L
                var deckId = "review-deck:default"
                var wasDue = false
                var enabled = false
                var buried = 0L
                var extraRaw: String? = null
                sql.rawQuery(
                    "SELECT nid,COALESCE(deck_id,'review-deck:default'),review_enabled,review_due_at,review_buried_until,extra_json FROM main.scale_nodes WHERE id=?",
                    arrayOf(id)
                ).use { c ->
                    if (c.moveToFirst()) {
                        nid = c.getLong(0)
                        deckId = c.getString(1)
                        enabled = c.getInt(2) == 1
                        val oldDue = c.getLong(3)
                        buried = c.getLong(4)
                        extraRaw = if (c.isNull(5)) null else c.getString(5)
                        wasDue = enabled && oldDue <= now && buried <= now
                    }
                }
                if (nid <= 0L) continue
                // 同步 extra_json.fsrsState.dueAt，避免重排后手机端状态与到期时间不一致
                val extra = runCatching { JSONObject(extraRaw ?: "{}") }.getOrNull() ?: JSONObject()
                val fsrs = extra.optJSONObject("fsrsState") ?: extra.optJSONObject("state")
                if (fsrs != null) {
                    fsrs.put("dueAt", java.time.Instant.ofEpochMilli(nextDue).toString())
                    extra.put("fsrsState", fsrs)
                }
                s.bindLong(1, nextDue)
                s.bindLong(2, now)
                s.bindString(3, extra.toString())
                s.bindLong(4, nid)
                updated += s.executeUpdateDelete()
                if (refreshCounts) {
                    val isNowDue = enabled && nextDue <= now && buried <= now
                    if (wasDue && !isNowDue) deckDelta[deckId] = (deckDelta[deckId] ?: 0L) - 1L
                    else if (!wasDue && isNowDue) deckDelta[deckId] = (deckDelta[deckId] ?: 0L) + 1L
                }
            }
        }
        if (refreshCounts && deckDelta.isNotEmpty()) {
            val deltaStmt = sql.compileStatement(
                "UPDATE main.scale_container_counts SET due_count = MAX(0, due_count + ?) WHERE zone='review' AND container_id=?"
            )
            deltaStmt.use { ds ->
                for ((dId, delta) in deckDelta) {
                    if (delta == 0L) continue
                    ds.bindLong(1, delta)
                    ds.bindString(2, dId)
                    ds.executeUpdateDelete()
                }
            }
        }
        sql.setTransactionSuccessful()
    } finally {
        sql.endTransaction()
    }
    return JSONObject().put("updated", updated)
}

// =========================================================================
// 阶段 E5：亿万级同步（纯 seq 增量水位流 + O(log N + Δ) 对端游标，零全库 knownOpIds）
// =========================================================================
