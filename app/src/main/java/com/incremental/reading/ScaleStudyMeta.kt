package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/**
 * 大库关系型模式的轻量实时排程元数据读取（< 1 ms，绝不触发整库 library_snapshot 解析）：
 * - `studyConfigJson`: 复习/待办设置、牌组覆写与容器树
 * - `reviewLoadWindow`: 指定到期窗口内的复习负载与关联卡到期日（供负载均衡与关联错峰）
 * - `todoCardScheduleMeta`: 单卡最近待办周期日志、累计稍后次数与待办落日负载
 */

internal fun ScaleStore.studyConfigJson(db: Db): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val dbKey = sql.path ?: db.databaseName ?: ""
    val cachedPair = studyConfigCache[dbKey]
    var settingsObj: JSONObject? = cachedPair?.first
    var deckSettingsObj: JSONObject? = cachedPair?.second
    if (cachedPair == null) {
        val snapProbe = sql.rawQuery(
            "SELECT length(value), substr(value, 1, 64), substr(value, -64) FROM main.kv_store WHERE key='library_snapshot'",
            null,
        ).use { c ->
            if (!c.moveToFirst() || c.isNull(0)) ""
            else "${c.getLong(0)}:${c.getString(1) ?: ""}:${c.getString(2) ?: ""}"
        }
        if (snapProbe.isNotEmpty()) {
            val cachedRaw = runCatching {
                sql.rawQuery("SELECT value FROM main.scale_meta WHERE key='quota_settings_cache' LIMIT 1", null).use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
            val obj = cachedRaw?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (obj != null && obj.optString("probe", "") == snapProbe) {
                settingsObj = obj.optJSONObject("settings")
                deckSettingsObj = obj.optJSONObject("deckSettings")
            }
        }
        if (settingsObj == null && deckSettingsObj == null) {
            quotaConfig(db, sql, System.currentTimeMillis())
            val cachedRaw = runCatching {
                sql.rawQuery("SELECT value FROM main.scale_meta WHERE key='quota_settings_cache' LIMIT 1", null).use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
            val obj = cachedRaw?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
            settingsObj = obj?.optJSONObject("settings")
            deckSettingsObj = obj?.optJSONObject("deckSettings")
        }
        studyConfigCache[dbKey] = settingsObj to deckSettingsObj
    }

    val decks = JSONArray()
    val folders = JSONArray()
    sql.rawQuery(
        "SELECT zone, id, parent_id, title, position FROM main.scale_containers WHERE zone IN ('review','todo') ORDER BY position ASC, id ASC",
        null,
    ).use { c ->
        while (c.moveToNext()) {
            val row = JSONObject()
                .put("id", c.getString(1))
                .put("parentId", if (c.isNull(2)) JSONObject.NULL else c.getString(2))
                .put("title", c.getString(3) ?: "")
                .put("position", c.getLong(4))
            if (c.getString(0) == "review") decks.put(row) else folders.put(row)
        }
    }
    return JSONObject()
        .put("settings", settingsObj ?: JSONObject())
        .put("deckSettings", deckSettingsObj ?: JSONObject())
        .put("decks", decks)
        .put("folders", folders)
}

internal fun ScaleStore.reviewLoadWindow(db: Db, payload: JSONObject): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val nodeId = payload.optString("nodeId", "")
    val fromMs = payload.optLong("fromMs", 0L)
    val toMs = payload.optLong("toMs", 0L)
    val counts = JSONArray()
    if (toMs > fromMs) {
        ensureReviewStageReady(sql)
        sql.rawQuery(
            """
            SELECT COALESCE(NULLIF(deck_id,''),'review-deck:default'), review_due_at, COUNT(*)
            FROM main.scale_nodes
            WHERE kind='cloze' AND review_enabled=1 AND hold=0 AND review_stage=2
              AND review_due_at>=? AND review_due_at<?
            GROUP BY COALESCE(NULLIF(deck_id,''),'review-deck:default'), review_due_at
            """.trimIndent(),
            arrayOf(fromMs.toString(), toMs.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                counts.put(
                    JSONObject()
                        .put("deckId", c.getString(0))
                        .put("dueAt", c.getLong(1))
                        .put("count", c.getLong(2)),
                )
            }
        }
    }
    val relatedDueAts = JSONArray()
    if (nodeId.isNotBlank()) {
        val nid = scalarLong(sql, "SELECT nid FROM main.scale_nodes WHERE id=?", arrayOf(nodeId))
        if (nid > 0L) {
            sql.rawQuery(
                """
                SELECT peer.review_due_at
                FROM (
                    SELECT dst_nid AS peer_nid FROM main.scale_node_edges WHERE src_nid=?
                    UNION
                    SELECT src_nid AS peer_nid FROM main.scale_node_edges WHERE dst_nid=?
                    UNION SELECT nid FROM main.scale_nodes WHERE parent_id=?
                    UNION SELECT p.nid FROM main.scale_nodes n JOIN main.scale_nodes p ON p.id=n.parent_id WHERE n.nid=?
                ) e
                JOIN main.scale_nodes peer ON peer.nid = e.peer_nid
                WHERE peer.kind='cloze' AND peer.review_enabled=1 AND peer.hold=0 AND peer.review_stage=2
                  AND peer.review_due_at>=? AND peer.review_due_at<?
                """.trimIndent(),
                arrayOf(nid.toString(), nid.toString(), nodeId, nid.toString(), (fromMs - 5L * 86_400_000L).toString(), (toMs + 5L * 86_400_000L).toString()),
            ).use { c ->
                while (c.moveToNext()) relatedDueAts.put(c.getLong(0))
            }
        }
    }
    return JSONObject().put("counts", counts).put("relatedDueAts", relatedDueAts)
}

internal fun ScaleStore.todoCardScheduleMeta(db: Db, payload: JSONObject): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val nodeId = payload.getString("nodeId")
    val lastReadAt = payload.optLong("lastReadAt", -1L)
    val loadFrom = payload.optLong("fromMs", 0L)
    val loadTo = payload.optLong("toMs", 0L)
    val out = JSONObject()
    val nid = scalarLong(sql, "SELECT nid FROM main.scale_nodes WHERE id=?", arrayOf(nodeId))

    if (nid > 0L && lastReadAt > 0L) {
        sql.rawQuery(
            """
            SELECT event_id, reviewed_at, action, payload_json
            FROM hist.hist_reading_log
            WHERE nid=? AND reviewed_at=? AND undone_at IS NULL
            ORDER BY seq DESC LIMIT 1
            """.trimIndent(),
            arrayOf(nid.toString(), lastReadAt.toString()),
        ).use { c ->
            if (c.moveToFirst()) {
                val payloadRaw = if (c.isNull(3)) "{}" else c.getString(3)
                val todoObj = runCatching { JSONObject(payloadRaw).opt("todo") }.getOrNull()
                out.put(
                    "lastEvent",
                    JSONObject()
                        .put("eventId", c.getString(0))
                        .put("reviewedAt", c.getLong(1))
                        .put("action", c.getString(2))
                        .put("todo", if (todoObj != null && todoObj !== JSONObject.NULL) todoObj else JSONObject.NULL),
                )
            }
        }
    }
    var laterCount = 0L
    if (nid > 0L) {
        sql.rawQuery(
            "SELECT COUNT(*) FROM hist.hist_reading_log WHERE nid=? AND action='later' AND undone_at IS NULL",
            arrayOf(nid.toString()),
        ).use { c -> if (c.moveToFirst()) laterCount = c.getLong(0) }
    }
    out.put("laterCount", laterCount)

    val loads = JSONArray()
    if (loadTo > loadFrom) {
        sql.rawQuery(
            """
            SELECT reading_due_at, COUNT(*)
            FROM main.scale_nodes
            WHERE reading_enabled=1 AND hold=0 AND (kind<>'cloze' OR review_enabled=0)
              AND id<>? AND reading_due_at>=? AND reading_due_at<?
            GROUP BY reading_due_at
            """.trimIndent(),
            arrayOf(nodeId, loadFrom.toString(), loadTo.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                loads.put(JSONObject().put("due", c.getLong(0)).put("count", c.getLong(1)))
            }
        }
    }
    out.put("readingLoads", loads)
    return out
}

/** 单卡的索引级锚点高亮查询（< 0.2 ms，消除 serializeScaleCardDetail 扫描整库快照）。 */
internal fun cardAnchorHighlights(
    sql: android.database.sqlite.SQLiteDatabase,
    nid: Long,
    cardId: String,
    folderId: String,
): JSONArray {
    val items = JSONArray()
    fun pushAnchor(anchor: JSONObject?, kind: String, relation: String, targetId: String, targetTitle: String, targetKind: String) {
        if (anchor == null) return
        val quote = anchor.optString("quote", "")
        if (quote.isBlank()) return
        val section = if (anchor.optString("section", "") == "answer") "answer" else "question"
        val ranges = anchor.optJSONArray("ranges")
        val first = if (ranges != null && ranges.length() > 0) ranges.optJSONObject(0) else null
        val start = when {
            first != null && first.has("start") -> first.optInt("start", 0)
            anchor.has("start") -> anchor.optInt("start", 0)
            else -> 0
        }
        val end = if (first != null && first.has("end")) first.optInt("end", start + quote.length) else start + quote.length
        items.put(
            JSONObject()
                .put("section", section)
                .put("start", start)
                .put("end", end)
                .put("quote", quote)
                .put("kind", kind)
                .put("targetId", targetId)
                .put("targetTitle", targetTitle.ifBlank { "未命名" })
                .put("targetKind", targetKind)
                .put("relation", relation),
        )
    }
    // 1. 直接子卡锚点（走 idx_scale_nodes_todo(folder_id, parent_id, ...)）
    sql.rawQuery(
        "SELECT id, kind, title, extra_json FROM main.scale_nodes WHERE folder_id=? AND parent_id=? LIMIT 200",
        arrayOf(folderId, cardId),
    ).use { c ->
        while (c.moveToNext()) {
            val extraRaw = if (c.isNull(3)) null else c.getString(3)
            if (extraRaw.isNullOrBlank() || !extraRaw.contains("anchor")) continue
            val ex = runCatching { JSONObject(extraRaw) }.getOrNull() ?: continue
            if (ex.optString("sourceId", "") != cardId) continue
            val anchor = ex.optJSONObject("anchor") ?: continue
            val childKind = c.getString(1) ?: "topic"
            val rawHighlight = anchor.optString("highlight", "")
            val kind = when {
                rawHighlight in listOf("topic", "extract", "cloze") -> rawHighlight
                childKind == "material" -> "extract"
                else -> childKind
            }
            pushAnchor(anchor, kind, "memory", c.getString(0), c.getString(2) ?: "", childKind)
        }
    }
    // 2. 出边（src_nid = nid）：related 锚点与 prerequisiteAnchor
    sql.rawQuery(
        """
        SELECT e.kind, e.extra_json, dst.id, dst.kind, dst.title
        FROM main.scale_node_edges e
        JOIN main.scale_nodes dst ON dst.nid = e.dst_nid
        WHERE e.src_nid=? AND e.extra_json IS NOT NULL AND e.extra_json<>'' AND e.extra_json<>'{}'
        LIMIT 200
        """.trimIndent(),
        arrayOf(nid.toString()),
    ).use { c ->
        while (c.moveToNext()) {
            val eKind = c.getString(0) ?: ""
            val ex = runCatching { JSONObject(c.getString(1)) }.getOrNull() ?: continue
            val dstId = c.getString(2); val dstKind = c.getString(3) ?: "topic"; val dstTitle = c.getString(4) ?: ""
            if (eKind == "related" && ex.optString("sourceId", "") == cardId) {
                pushAnchor(ex.optJSONObject("anchor"), "related", "related", dstId, dstTitle, dstKind)
            } else if (eKind == "prerequisite") {
                pushAnchor(ex.optJSONObject("prerequisiteAnchor"), "prerequisite", "prerequisite", dstId, dstTitle, dstKind)
            }
        }
    }
    // 3. 入边（dst_nid = nid）：related 锚点与 dependentAnchor
    sql.rawQuery(
        """
        SELECT e.kind, e.extra_json, src.id, src.kind, src.title
        FROM main.scale_node_edges e
        JOIN main.scale_nodes src ON src.nid = e.src_nid
        WHERE e.dst_nid=? AND e.extra_json IS NOT NULL AND e.extra_json<>'' AND e.extra_json<>'{}'
        LIMIT 200
        """.trimIndent(),
        arrayOf(nid.toString()),
    ).use { c ->
        while (c.moveToNext()) {
            val eKind = c.getString(0) ?: ""
            val ex = runCatching { JSONObject(c.getString(1)) }.getOrNull() ?: continue
            val srcId = c.getString(2); val srcKind = c.getString(3) ?: "topic"; val srcTitle = c.getString(4) ?: ""
            if (eKind == "related" && ex.optString("sourceId", "") == cardId) {
                pushAnchor(ex.optJSONObject("anchor"), "related", "related", srcId, srcTitle, srcKind)
            } else if (eKind == "prerequisite") {
                pushAnchor(ex.optJSONObject("dependentAnchor"), "prerequisite", "prerequisite", srcId, srcTitle, srcKind)
            }
        }
    }
    return items
}
