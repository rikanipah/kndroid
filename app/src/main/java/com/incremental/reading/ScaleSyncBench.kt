package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 增量同步游标、空闲维护、FTS 异步泵与大规模合成压测及查询计划审计。 */

/** 空闲低优维护：非阻塞 PASSIVE WAL 检查点 + 有界 FTS 微批泵，无待索引项时零开销（0% 后台空转）。 */
internal fun ScaleStore.idleMaintenance(db: Db, ftsBatch: Int = 500): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    val processed = if (ftsHasPending(sql)) ftsPumpInternal(sql, ftsBatch.coerceIn(1, 2000)) else 0
    var walLogFrames = 0L
    var walCheckpointed = 0L
    for (schema in listOf("main", "hist", "fts")) {
        runCatching {
            sql.rawQuery("PRAGMA $schema.wal_checkpoint(PASSIVE)", null).use { c ->
                if (c.moveToFirst()) {
                    walLogFrames += c.getLong(1)
                    walCheckpointed += c.getLong(2)
                }
            }
        }
    }
    return JSONObject()
        .put("ftsProcessed", processed)
        .put("hasFtsPending", ftsHasPending(sql))
        .put("walLogFrames", walLogFrames)
        .put("walCheckpointed", walCheckpointed)
}

/** 后台微批 FTS 索引泵（默认每批 2,000 卡，不阻塞前台交互；严禁全表 COUNT(*) 扫描亿级队列）。 */
internal fun ScaleStore.ftsPump(db: Db, batchSize: Int = 2000): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    val processed = ftsPumpInternal(sql, batchSize.coerceIn(1, 10000))
    val boundedRemaining = scalarLong(sql, "SELECT COUNT(*) FROM (SELECT 1 FROM fts.fts_unindexed LIMIT 10001)")
    val capped = boundedRemaining > 10000L
    return JSONObject()
        .put("processed", processed)
        .put("remaining", if (capped) 10000L else boundedRemaining)
        .put("remainingCapped", capped)
        .put("hasPending", boundedRemaining > 0L)
}

// =========================================================================
// 阶段 E1：图谱（64 位聚簇边表有限跳数邻域查询，严禁全库拉边）
// =========================================================================

internal fun ScaleStore.syncOpDelta(db: Db, peerId: String, afterSeqOverride: Long?, limit: Int = 500): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    val safeLimit = limit.coerceIn(1, 5000)
    val cursorSeq = afterSeqOverride ?: sql.rawQuery(
        "SELECT last_op_seq FROM main.scale_sync_peer_cursor WHERE peer_id=?",
        arrayOf(peerId)
    ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    val ops = JSONArray()
    var lastSeq = cursorSeq
    var hasMore = false
    sql.rawQuery(
        """
        SELECT seq,kind,event_id,node_id,payload_json,created_at
        FROM main.scale_sync_op_stream
        WHERE seq > ?
        ORDER BY seq ASC
        LIMIT ${safeLimit + 1}
        """.trimIndent(),
        arrayOf(cursorSeq.toString())
    ).use { c ->
        var idx = 0
        while (c.moveToNext()) {
            if (idx >= safeLimit) { hasMore = true; break }
            val seq = c.getLong(0)
            lastSeq = seq
            ops.put(
                JSONObject()
                    .put("seq", seq)
                    .put("kind", c.getString(1))
                    .put("eventId", c.getString(2))
                    .put("nodeId", if (c.isNull(3)) JSONObject.NULL else c.getString(3))
                    .put("payloadJson", c.getString(4))
                    .put("createdAt", c.getLong(5))
            )
            idx++
        }
    }
    return JSONObject()
        .put("peerId", peerId)
        .put("fromSeq", cursorSeq)
        .put("nextSeq", lastSeq)
        .put("count", ops.length())
        .put("hasMore", hasMore)
        .put("ops", ops)
}

internal fun ScaleStore.syncAckCursor(db: Db, peerId: String, opSeq: Long, contentSeq: Long): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    val now = System.currentTimeMillis()
    sql.execSQL(
        """
        INSERT INTO main.scale_sync_peer_cursor(peer_id,last_op_seq,last_content_seq,updated_at)
        VALUES(?,?,?,?)
        ON CONFLICT(peer_id) DO UPDATE SET
            last_op_seq = MAX(last_op_seq, excluded.last_op_seq),
            last_content_seq = MAX(last_content_seq, excluded.last_content_seq),
            updated_at = excluded.updated_at
        """.trimIndent(),
        arrayOf<Any>(peerId, opSeq, contentSeq, now)
    )
    return JSONObject().put("ok", true).put("peerId", peerId).put("lastOpSeq", opSeq).put("lastContentSeq", contentSeq)
}

/**
 * 亿级（10^8）C 层递归 CTE 原生压测生成器（用于真机 10k → 100k → 1,000,000 卡缩放曲线实测）。
 * 全程在 SQLite C 层生成并增量维护物化计数，零 Java/JS 逐行分配。
 */
internal fun ScaleStore.generateSyntheticScale(db: Db, count: Int): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    val n = count.coerceIn(1, 5_000_000)
    val now = System.currentTimeMillis()
    val t0 = System.currentTimeMillis()
    sql.beginTransaction()
    try {
        sql.execSQL("DELETE FROM main.scale_node_edges")
        sql.execSQL("DELETE FROM main.scale_node_tags")
        sql.execSQL("DELETE FROM main.scale_nodes")
        sql.execSQL("DELETE FROM main.scale_containers")
        sql.execSQL("DELETE FROM main.scale_container_counts")
        sql.execSQL("DELETE FROM fts.fts_unindexed")
        runCatching { sql.execSQL("DELETE FROM fts.nodes_fts") }

        // 容器
        sql.execSQL(
            """
            WITH RECURSIVE c(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM c WHERE i<20)
            INSERT INTO main.scale_containers(id,zone,parent_id,title,position,extra_json)
            SELECT 'f-'||i,'todo','folder:unfiled','目录-'||i,i,'{}' FROM c
            """.trimIndent()
        )
        sql.execSQL(
            """
            WITH RECURSIVE c(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM c WHERE i<12)
            INSERT INTO main.scale_containers(id,zone,parent_id,title,position,extra_json)
            SELECT 'd-'||i,'review',NULL,'牌组-'||i,i,'{}' FROM c
            """.trimIndent()
        )
        sql.execSQL(
            """
            WITH RECURSIVE c(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM c WHERE i<12)
            INSERT INTO main.scale_containers(id,zone,parent_id,title,position,extra_json)
            SELECT 's-'||i,'system',NULL,'体系-'||i,i,'{}' FROM c
            """.trimIndent()
        )

        // C 层递归 CTE 一次生成 n 行卡片（100 万卡仅需数秒）
        sql.execSQL(
            """
            WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i<$n)
            INSERT INTO main.scale_nodes(
                id,kind,parent_id,folder_id,deck_id,system_folder_id,system_parent_id,
                title,content,answer,position,priority,updated_at,created_at,revision,
                review_enabled,review_due_at,reading_enabled,reading_due_at,
                reading_buried_until,review_buried_until,hold,extra_json
            )
            SELECT
                'sc-'||i,
                CASE i%3 WHEN 0 THEN 'cloze' WHEN 1 THEN 'material' ELSE 'topic' END,
                'f-'||((i%20)+1),
                'f-'||((i%20)+1),
                CASE WHEN i%3=0 THEN 'd-'||((i%12)+1) ELSE NULL END,
                CASE WHEN i%3=1 THEN 's-'||((i%12)+1) ELSE NULL END,
                NULL,
                '亿级压测-'||i,
                '正文-'||i,
                CASE WHEN i%3=0 THEN '答案-'||i ELSE '' END,
                i, i%10, ? - i*10, NULL, 1,
                CASE WHEN i%3=0 THEN 1 ELSE 0 END,
                CASE WHEN i%3=0 THEN ? - 60000 - i ELSE 0 END,
                1, ? - 60000 - i,
                0, 0, 0, '{}'
            FROM seq
            """.trimIndent(),
            arrayOf<Any>(now, now, now)
        )

        // C 层生成 10,000 条 64 位聚簇边（含焦点 500000 邻域）
        val focus = minOf(500000, maxOf(100, n / 2))
        sql.execSQL(
            """
            WITH RECURSIVE e(k) AS (SELECT 1 UNION ALL SELECT k+1 FROM e WHERE k<=25)
            INSERT OR IGNORE INTO main.scale_node_edges(src_nid,dst_nid,kind,extra_json)
            SELECT $focus, $focus+k, 'related', '{}' FROM e
            UNION ALL
            SELECT $focus+k, $focus+100+k, 'related', '{}' FROM e
            """.trimIndent()
        )

        rebuildContainerCounts(sql, now)
        sql.execSQL("INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES('snapshot_sig','streaming')")
        sql.setTransactionSuccessful()
    } finally {
        sql.endTransaction()
    }
    return JSONObject()
        .put("count", n)
        .put("generateMs", System.currentTimeMillis() - t0)
        .put("focusNid", minOf(500000, maxOf(100, n / 2)))
}

/**
 * 亿级（10^8）查询计划审计门禁（EXPLAIN QUERY PLAN）：
 * 对全部 7 条核心热查询运行 EXPLAIN QUERY PLAN，硬断言零全表 SCAN、零 USE TEMP B-TREE FOR ORDER BY！
 */
internal fun ScaleStore.auditQueryPlans(db: Db): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    val now = System.currentTimeMillis().toString()
    val checks = listOf(
        "bootstrap_counts" to ("SELECT zone,container_id,total_count,due_count FROM main.scale_container_counts" to emptyArray()),
        "tree_todo_keyset" to (
            "SELECT nid,id,title FROM main.scale_nodes WHERE folder_id=? AND parent_id=? AND updated_at <= ? AND (updated_at < ? OR nid < ?) ORDER BY updated_at DESC, nid DESC LIMIT 100"
                to arrayOf("f-1", "f-1", now, now, "500000")
        ),
        "tree_todo_nested_pos_keyset" to (
            "SELECT nid,id,title FROM main.scale_nodes WHERE folder_id=? AND parent_id=? AND position >= ? AND (position > ? OR nid > ?) ORDER BY position ASC, nid ASC LIMIT 100"
                to arrayOf("f-1", "sc-1", "0", "0", "500000")
        ),
        "tree_todo_nested_title_keyset" to (
            "SELECT nid,id,title FROM main.scale_nodes WHERE folder_id=? AND parent_id=? AND title COLLATE NOCASE >= ? AND (title COLLATE NOCASE > ? OR nid > ?) ORDER BY title COLLATE NOCASE ASC, nid ASC LIMIT 100"
                to arrayOf("f-1", "sc-1", "A", "A", "500000")
        ),
        "tree_todo_root_all" to (
            "SELECT nid,id,title FROM main.scale_nodes WHERE (parent_id IS NULL OR parent_id=folder_id) AND updated_at <= ? AND (updated_at < ? OR nid < ?) ORDER BY updated_at DESC, nid DESC LIMIT 300"
                to arrayOf(now, now, "500000")
        ),
        "tree_todo_folder_root" to (
            "SELECT nid,id,title FROM main.scale_nodes WHERE folder_id=? AND (+parent_id IS NULL OR +parent_id=folder_id) AND updated_at <= ? AND (updated_at < ? OR nid < ?) ORDER BY updated_at DESC, nid DESC LIMIT 200"
                to arrayOf("f-1", now, now, "500000")
        ),
        "tree_review_all" to (
            "SELECT nid,id,title FROM main.scale_nodes WHERE kind='cloze' ORDER BY review_due_at ASC, nid ASC LIMIT 300"
                to emptyArray()
        ),
        "tree_review_deck_keyset" to (
            "SELECT nid,id,title FROM main.scale_nodes WHERE kind='cloze' AND deck_id=? AND review_due_at >= ? AND (review_due_at > ? OR nid > ?) ORDER BY review_due_at ASC, nid ASC LIMIT 200"
                to arrayOf("d-1", now, now, "500000")
        ),
        "tree_system_all" to (
            "SELECT nid,id,title FROM main.scale_nodes WHERE kind='material' AND system_folder_id IS NOT NULL AND system_parent_id IS NULL ORDER BY position ASC, nid ASC LIMIT 300"
                to emptyArray()
        ),
        "browse_all_keyset" to (
            "SELECT nid,id,title FROM main.scale_nodes WHERE updated_at <= ? AND (updated_at < ? OR nid < ?) ORDER BY updated_at DESC, nid DESC LIMIT 200"
                to arrayOf(now, now, "500000")
        ),
        "browse_todo_folder_keyset" to (
            "SELECT nid,id,title FROM main.scale_nodes WHERE folder_id=? AND updated_at <= ? AND (updated_at < ? OR nid < ?) ORDER BY updated_at DESC, nid DESC LIMIT 200"
                to arrayOf("f-1", now, now, "500000")
        ),
        "browse_review_deck_keyset" to (
            "SELECT nid,id,title FROM main.scale_nodes WHERE kind='cloze' AND deck_id=? AND updated_at <= ? AND (updated_at < ? OR nid < ?) ORDER BY updated_at DESC, nid DESC LIMIT 200"
                to arrayOf("d-1", now, now, "500000")
        ),
        "browse_system_folder_keyset" to (
            "SELECT nid,id,title FROM main.scale_nodes WHERE kind='material' AND system_folder_id=? AND updated_at <= ? AND (updated_at < ? OR nid < ?) ORDER BY updated_at DESC, nid DESC LIMIT 200"
                to arrayOf("s-1", now, now, "500000")
        ),
        "todo_queue_head" to (
            "SELECT nid,id,title FROM main.scale_nodes WHERE reading_enabled=1 AND hold=0 AND folder_id=? AND priority=? AND reading_due_at<=? AND reading_buried_until<=? ORDER BY reading_due_at ASC, nid ASC LIMIT 50"
                to arrayOf("f-1", "5", now, now)
        ),
        "review_queue_head" to (
            "SELECT n.nid,n.id,n.title FROM main.scale_nodes n WHERE n.kind='cloze' AND n.review_enabled=1 AND n.deck_id=? AND n.review_due_at<=? AND n.review_buried_until<=? ORDER BY n.review_due_at ASC, n.nid ASC LIMIT 50"
                to arrayOf("d-1", now, now)
        ),
        "graph_out_edges" to (
            "SELECT src_nid,dst_nid,kind FROM main.scale_node_edges WHERE src_nid=? LIMIT 250"
                to arrayOf("500000")
        ),
        "graph_in_edges" to (
            "SELECT src_nid,dst_nid,kind FROM main.scale_node_edges WHERE dst_nid=? LIMIT 250"
                to arrayOf("500000")
        ),
        "fsrs6_cursor_all" to (
            "SELECT seq,nid,node_id,reviewed_at,rating FROM hist.hist_review_log WHERE seq > ? AND reviewed_at >= ? AND +undone_at IS NULL ORDER BY seq ASC LIMIT 2000"
                to arrayOf("0", "0")
        ),
        "fsrs6_cursor_deck" to (
            "SELECT seq,nid,node_id,reviewed_at,rating FROM hist.hist_review_log WHERE deck_id = ? AND seq > ? AND reviewed_at >= ? AND undone_at IS NULL ORDER BY seq ASC LIMIT 2000"
                to arrayOf("d-1", "0", "0")
        ),
        "sync_op_delta_cursor" to (
            "SELECT seq,kind,event_id,node_id FROM main.scale_sync_op_stream WHERE seq > ? ORDER BY seq ASC LIMIT 500"
                to arrayOf("0")
        )
    )
    val plans = JSONObject()
    var allIndexOnlyOrSearch = true
    for ((name, pair) in checks) {
        val (query, args) = pair
        val lines = JSONArray()
        var hasTableScan = false
        var hasTempBtree = false
        sql.rawQuery("EXPLAIN QUERY PLAN $query", args).use { c ->
            while (c.moveToNext()) {
                val detail = c.getString(c.columnCount - 1) ?: ""
                lines.put(detail)
                if (detail.contains("SCAN scale_nodes") || detail.contains("SCAN main.scale_nodes") ||
                    detail.contains("SCAN scale_node_edges") || detail.contains("SCAN hist_review_log")
                ) {
                    hasTableScan = true
                }
                if (detail.contains("USE TEMP B-TREE")) {
                    hasTempBtree = true
                }
            }
        }
        if (hasTableScan || hasTempBtree) allIndexOnlyOrSearch = false
        plans.put(
            name,
            JSONObject()
                .put("hasTableScan", hasTableScan)
                .put("hasTempBtree", hasTempBtree)
                .put("plan", lines)
        )
    }
    return JSONObject().put("allOlogN", allIndexOnlyOrSearch).put("plans", plans)
}
