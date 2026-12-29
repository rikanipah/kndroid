package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** 关系表迁移与流式导入：快照同步重建、流式分批导入、物化计数重建与历史字段回填。 */

/** 同步完成后以整库快照为准重建关系表（不保留同步前的旧排程）。 */
internal fun ScaleStore.rebuildFromSnapshot(db: Db) {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    sql.execSQL("DELETE FROM main.scale_meta WHERE key IN (?,?,?)", arrayOf<Any>(META_SNAPSHOT_SIG, META_EDGES_SIG, "review_stage_ready"))
    invalidateProbeCache(sql.path)
    ensureMigratedIfPresent(db, sql, ignorePrior = true)
    db.getKv("library_snapshot")?.let { ScaleSnapshotExport.markClean(sql, it) }
}

/**
 * 流式分批事务导入（彻底取消 16 MiB 负载上限，每批 2,000 卡，支持数万～亿级持续写入）。
 * `deferFts = true` 时入 `fts_unindexed` 后台微批队列，前台导入零 FTS 写入放大。
 */
internal fun ScaleStore.streamImportBatch(db: Db, batchJson: String, deferFts: Boolean = true): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    val root = JSONObject(batchJson)
    val containers = root.optJSONArray("containers")
    val cards = root.optJSONArray("cards")
    val rebuildCounts = root.optBoolean("rebuildCounts", false)
    val now = System.currentTimeMillis()
    var insertedContainers = 0
    var insertedCards = 0

    sql.beginTransaction()
    try {
        if (containers != null && containers.length() > 0) {
            val cStmt = sql.compileStatement(
                "INSERT OR REPLACE INTO main.scale_containers(id,zone,parent_id,title,position,extra_json) VALUES(?,?,?,?,?,?)"
            )
            cStmt.use { s ->
                for (i in 0 until containers.length()) {
                    val c = containers.getJSONObject(i)
                    s.bindString(1, c.getString("id"))
                    s.bindString(2, c.optString("zone", "todo"))
                    if (c.isNull("parentId")) s.bindNull(3) else s.bindString(3, c.getString("parentId"))
                    s.bindString(4, c.optString("title", ""))
                    s.bindLong(5, c.optLong("position", 0L))
                    s.bindString(6, c.optString("extraJson", "{}"))
                    s.executeInsert()
                    insertedContainers++
                }
            }
        }
        if (cards != null && cards.length() > 0) {
            val nStmt = sql.compileStatement(
                """
                INSERT OR REPLACE INTO main.scale_nodes(
                    id,kind,parent_id,folder_id,deck_id,system_folder_id,system_parent_id,
                    title,content,answer,position,priority,updated_at,created_at,revision,
                    review_enabled,review_due_at,reading_enabled,reading_due_at,hold,review_stage,day_learning,extra_json
                ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """.trimIndent()
            )
            val qStmt = sql.compileStatement(
                "INSERT OR REPLACE INTO fts.fts_unindexed(nid,reason,queued_at) VALUES(?,?,?)"
            )
            nStmt.use { ns ->
                qStmt.use { qs ->
                    for (i in 0 until cards.length()) {
                        val card = cards.getJSONObject(i)
                        val id = card.getString("id")
                        val title = card.optString("title", "")
                        val content = card.optString("content", "")
                        val answer = card.optString("answer", "")
                        ns.bindString(1, id)
                        ns.bindString(2, card.optString("kind", "topic"))
                        bindNullableString(ns, 3, card, "parentId")
                        bindNullableString(ns, 4, card, "folderId")
                        bindNullableString(ns, 5, card, "deckId")
                        bindNullableString(ns, 6, card, "systemFolderId")
                        bindNullableString(ns, 7, card, "systemParentId")
                        ns.bindString(8, title)
                        ns.bindString(9, content)
                        ns.bindString(10, answer)
                        ns.bindLong(11, card.optLong("position", 0L))
                        ns.bindLong(12, card.optLong("priority", 5L))
                        ns.bindLong(13, card.optLong("updatedAt", now))
                        bindNullableString(ns, 14, card, "createdAt")
                        ns.bindLong(15, card.optLong("revision", 1L))
                        ns.bindLong(16, if (card.optBoolean("reviewEnabled", false)) 1L else 0L)
                        ns.bindLong(17, if (card.isNull("reviewDueAt")) 0L else card.optLong("reviewDueAt", 0L))
                        ns.bindLong(18, if (card.optBoolean("readingEnabled", true)) 1L else 0L)
                        ns.bindLong(19, if (card.isNull("readingDueAt")) 0L else card.optLong("readingDueAt", 0L))
                        ns.bindLong(20, if (card.optBoolean("hold", false)) 1L else 0L)
                        val exJson = cardExtraJson(card)
                        val (revSt, dayLearn) = extractReviewStageAndDayLearning(exJson)
                        ns.bindLong(21, revSt.toLong())
                        ns.bindLong(22, dayLearn.toLong())
                        ns.bindString(23, exJson)
                        val nid = ns.executeInsert()
                        if (deferFts || (content.length + answer.length) > ScaleSchema.GIANT_CARD_CHARS) {
                            qs.bindLong(1, nid)
                            qs.bindString(2, if (deferFts) "bulk" else "giant")
                            qs.bindLong(3, now)
                            qs.executeInsert()
                        } else {
                            upsertFtsRow(sql, nid, title, content, answer)
                        }
                        insertedCards++
                    }
                }
            }
        }
        if (rebuildCounts) {
            rebuildContainerCounts(sql, now)
        }
        sql.execSQL("INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES(?,?)", arrayOf(META_SNAPSHOT_SIG, STREAM_SIG))
        sql.setTransactionSuccessful()
    } finally {
        sql.endTransaction()
    }
    val hasPendingFts = ftsHasPending(sql)
    return JSONObject()
        .put("insertedContainers", insertedContainers)
        .put("insertedCards", insertedCards)
        .put("totalCards", materializedTotalCards(sql))
        .put("ftsPending", if (hasPendingFts) 1L else 0L)
        .put("hasFtsPending", hasPendingFts)
}

/** 重建物化计数表（纯 SQL 聚合，按容器 O(1) 读）。 */
internal fun ScaleStore.rebuildContainerCounts(sql: SQLiteDatabase, nowMs: Long = System.currentTimeMillis()) {
    sql.execSQL("DELETE FROM main.scale_container_counts")
    sql.execSQL(
        """
        INSERT INTO main.scale_container_counts(zone,container_id,total_count,due_count)
        SELECT 'todo', COALESCE(folder_id,'folder:unfiled'), COUNT(*),
               SUM(CASE WHEN reading_enabled=1 AND (reading_due_at IS NULL OR reading_due_at<=?) AND reading_buried_until<=? THEN 1 ELSE 0 END)
        FROM main.scale_nodes
        GROUP BY COALESCE(folder_id,'folder:unfiled')
        """.trimIndent(),
        arrayOf(nowMs, nowMs)
    )
    sql.execSQL(
        """
        INSERT INTO main.scale_container_counts(zone,container_id,total_count,due_count)
        SELECT 'review', COALESCE(deck_id,'review-deck:default'), COUNT(*),
               SUM(CASE WHEN review_enabled=1 AND (review_due_at IS NULL OR review_due_at<=?) AND review_buried_until<=? THEN 1 ELSE 0 END)
        FROM main.scale_nodes
        WHERE kind='cloze'
        GROUP BY COALESCE(deck_id,'review-deck:default')
        """.trimIndent(),
        arrayOf(nowMs, nowMs)
    )
    sql.execSQL(
        """
        INSERT INTO main.scale_container_counts(zone,container_id,total_count,due_count)
        SELECT 'system', COALESCE(system_folder_id,'system-folder:default'), COUNT(*), COUNT(*)
        FROM main.scale_nodes
        WHERE kind='material'
        GROUP BY COALESCE(system_folder_id,'system-folder:default')
        """.trimIndent()
    )
}

/**
 * 原子无损迁移旧版 `kv_store['library_snapshot']` 到关系型分表（仅在快照签名变更且尚未迁移时执行一次）。
 * 先用 128 字节 O(1) 探针命中内存缓存或 `streaming` 标记，避免每次调用反复读取数 MB 快照。
 */
internal fun ScaleStore.ensureMigratedIfPresent(db: Db, sql: SQLiteDatabase, ignorePrior: Boolean = false) {
    val dbKey = sql.path ?: db.databaseName ?: ""
    if (!ignorePrior && verifiedMigrationPaths.containsKey(dbKey)) return
    val savedSig = sql.rawQuery("SELECT value FROM main.scale_meta WHERE key=?", arrayOf(META_SNAPSHOT_SIG)).use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
    if (savedSig == STREAM_SIG && scalarLong(sql, "SELECT 1 FROM main.scale_nodes LIMIT 1") == 1L) {
        verifiedMigrationPaths[dbKey] = STREAM_SIG
        return
    }

    val fastProbe = sql.rawQuery(
        "SELECT length(value), substr(value, 1, 64), substr(value, -64) FROM main.kv_store WHERE key='library_snapshot'",
        null,
    ).use { c ->
        if (!c.moveToFirst() || c.isNull(0)) null
        else "${c.getLong(0)}:${c.getString(1) ?: ""}:${c.getString(2) ?: ""}"
    } ?: return

    if (savedSig != null && fastProbeCache[dbKey] == "$savedSig|$fastProbe") {
        verifiedMigrationPaths[dbKey] = savedSig
        return
    }
    if (savedSig != null) {
        val savedFastProbe = sql.rawQuery("SELECT value FROM main.scale_meta WHERE key='snapshot_fast_probe'", null).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
        if (savedFastProbe == "$savedSig|$fastProbe") {
            fastProbeCache[dbKey] = savedFastProbe
            verifiedMigrationPaths[dbKey] = savedSig
            return
        }
    }

    val raw = db.getKv("library_snapshot")
    if (raw.isNullOrBlank()) return
    val sig = "$SNAPSHOT_SIG_VERSION:${raw.length}:${raw.hashCode()}"
    if (savedSig == sig) {
        val probeVal = "$savedSig|$fastProbe"
        fastProbeCache[dbKey] = probeVal
        verifiedMigrationPaths[dbKey] = sig
        runCatching { ensureEdgesImported(db, sql) }
        runCatching {
            sql.execSQL(
                "INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES('snapshot_fast_probe',?)",
                arrayOf(probeVal),
            )
        }
        return
    }
    // 如果已处于大库流式模式（关系表已有节点），O(1) 探测绝不扫描全表 COUNT(*)
    val hasExistingNodes = scalarLong(sql, "SELECT 1 FROM main.scale_nodes LIMIT 1") == 1L

    val snap = runCatching { JSONObject(raw) }.getOrNull() ?: return
    val now = System.currentTimeMillis()

    // 旧版流式库（v1 标记 "streaming" 且关系表已有节点）：只无损回填 extra_json，绝不重建或删除节点
    if (savedSig == "streaming" && hasExistingNodes) {
        backfillExtraFromSnapshot(sql, snap, sig)
        fastProbeCache[dbKey] = "$sig|$fastProbe"
        verifiedMigrationPaths[dbKey] = sig
        return
    }

    // 重建前保留设备端较新的排程（scale_nodes 可能比整库快照更新：手机端复习只写关系表）
    data class PriorNode(
        val extra: String?, val dueAt: Long, val readingDueAt: Long,
        val reviewEnabled: Int, val readingEnabled: Int,
        val reviewBuried: Long, val readingBuried: Long, val hold: Int,
    )
    val prior = HashMap<String, PriorNode>()
    if (hasExistingNodes) {
        sql.rawQuery(
            "SELECT id,extra_json,review_due_at,reading_due_at,review_enabled,reading_enabled,review_buried_until,reading_buried_until,hold FROM main.scale_nodes",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                prior[c.getString(0)] = PriorNode(
                    extra = if (c.isNull(1)) null else c.getString(1),
                    dueAt = if (c.isNull(2)) 0L else c.getLong(2),
                    readingDueAt = if (c.isNull(3)) 0L else c.getLong(3),
                    reviewEnabled = c.getInt(4),
                    readingEnabled = c.getInt(5),
                    reviewBuried = if (c.isNull(6)) 0L else c.getLong(6),
                    readingBuried = if (c.isNull(7)) 0L else c.getLong(7),
                    hold = c.getInt(8),
                )
            }
        }
    }

    sql.beginTransaction()
    try {
        sql.execSQL("DELETE FROM main.scale_node_edges")
        sql.execSQL("DELETE FROM main.scale_node_tags")
        sql.execSQL("DELETE FROM main.scale_nodes")
        sql.execSQL("DELETE FROM main.scale_containers")
        sql.execSQL("DELETE FROM fts.fts_unindexed")
        runCatching { sql.execSQL("DELETE FROM fts.nodes_fts") }

        val cStmt = sql.compileStatement(
            "INSERT OR REPLACE INTO main.scale_containers(id,zone,parent_id,title,position,extra_json) VALUES(?,?,?,?,?,?)"
        )
        cStmt.use { s ->
            fun insertZone(key: String, zone: String) {
                val arr = snap.optJSONArray(key) ?: return
                for (i in 0 until arr.length()) {
                    val row = arr.getJSONObject(i)
                    s.bindString(1, row.getString("id"))
                    s.bindString(2, zone)
                    bindNullableString(s, 3, row, "parentId")
                    s.bindString(4, row.optString("title", ""))
                    s.bindLong(5, row.optLong("position", 0L))
                    s.bindString(6, "{}")
                    s.executeInsert()
                }
            }
            insertZone("folders", "todo")
            insertZone("decks", "review")
            insertZone("systemFolders", "system")
        }

        val idToNid = HashMap<String, Long>()
        val cards = snap.optJSONArray("cards")
        if (cards != null && cards.length() > 0) {
            val nStmt = sql.compileStatement(
                """
                INSERT OR REPLACE INTO main.scale_nodes(
                    id,kind,parent_id,folder_id,deck_id,system_folder_id,system_parent_id,
                    title,content,answer,position,priority,updated_at,created_at,revision,
                    review_enabled,review_due_at,reading_enabled,reading_due_at,
                    reading_buried_until,review_buried_until,hold,review_stage,day_learning,extra_json
                ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """.trimIndent()
            )
            val tStmt = sql.compileStatement("INSERT OR IGNORE INTO main.scale_node_tags(nid,tag) VALUES(?,?)")
            val qStmt = sql.compileStatement("INSERT OR REPLACE INTO fts.fts_unindexed(nid,reason,queued_at) VALUES(?,?,?)")
            val bulkDefer = cards.length() > 1000
            nStmt.use { ns ->
                tStmt.use { ts ->
                    qStmt.use { qs ->
                        for (i in 0 until cards.length()) {
                            val card = cards.getJSONObject(i)
                            val id = card.getString("id")
                            val title = card.optString("title", "")
                            val content = card.optString("content", "")
                            val answer = card.optString("answer", "")
                            ns.bindString(1, id)
                            ns.bindString(2, card.optString("kind", "topic"))
                            bindNullableString(ns, 3, card, "parentId")
                            bindNullableString(ns, 4, card, "folderId")
                            bindNullableString(ns, 5, card, "deckId")
                            bindNullableString(ns, 6, card, "systemFolderId")
                            bindNullableString(ns, 7, card, "systemParentId")
                            ns.bindString(8, title)
                            ns.bindString(9, content)
                            ns.bindString(10, answer)
                            ns.bindLong(11, card.optLong("position", 0L))
                            ns.bindLong(12, card.optLong("priority", 5L))
                            ns.bindLong(13, card.optLong("updatedAt", now))
                            bindNullableString(ns, 14, card, "createdAt")
                            ns.bindLong(15, card.optLong("revision", 1L))
                            val snapExtra = cardExtraJson(card)
                            val ex = prior[id]
                            val keepExisting = !ignorePrior && ex != null && extraLastReviewMs(ex.extra) > 0L &&
                                extraLastReviewMs(ex.extra) >= extraLastReviewMs(snapExtra)
                            ns.bindLong(16, if (keepExisting) ex!!.reviewEnabled.toLong() else if (card.optBoolean("enabled", false)) 1L else 0L)
                            ns.bindLong(17, if (keepExisting) ex!!.dueAt else if (card.isNull("dueAt")) 0L else card.optLong("dueAt", 0L))
                            ns.bindLong(18, if (keepExisting) ex!!.readingEnabled.toLong() else if (card.optBoolean("readingEnabled", true)) 1L else 0L)
                            ns.bindLong(19, if (keepExisting) ex!!.readingDueAt else if (card.isNull("readingDueAt")) 0L else card.optLong("readingDueAt", 0L))
                            ns.bindLong(20, if (keepExisting) ex!!.readingBuried else card.optLong("readingBuriedUntil", 0L))
                            ns.bindLong(21, if (keepExisting) ex!!.reviewBuried else card.optLong("buriedUntil", 0L))
                            ns.bindLong(22, if (keepExisting) ex!!.hold.toLong() else if (card.has("retentionSource") && !card.isNull("retentionSource")) 1L else 0L)
                            // 保留设备端较新排程的同时，用快照里的阅读点/锚点等结构字段覆盖旧值
                            val finalExtra = if (keepExisting) {
                                val e1 = runCatching { JSONObject(ex!!.extra ?: "{}") }.getOrNull() ?: JSONObject()
                                val e2 = runCatching { JSONObject(snapExtra) }.getOrNull()
                                if (e2 != null) {
                                    for (k in listOf("readingPoints", "anchor", "sourceId", "systemPosition", "readingPosition", "contentUpdatedAt", "holdSource")) {
                                        if (e2.has(k) && !e2.isNull(k)) e1.put(k, e2.get(k))
                                    }
                                }
                                e1.toString()
                            } else snapExtra
                            val (revSt, dayLearn) = extractReviewStageAndDayLearning(finalExtra)
                            ns.bindLong(23, revSt.toLong())
                            ns.bindLong(24, dayLearn.toLong())
                            ns.bindString(25, finalExtra)
                            val nid = ns.executeInsert()
                            idToNid[id] = nid

                            val tags = card.optJSONArray("tags")
                            if (tags != null) {
                                for (j in 0 until tags.length()) {
                                    val tg = tags.optString(j, "").trim()
                                    if (tg.isNotEmpty()) {
                                        ts.bindLong(1, nid)
                                        ts.bindString(2, tg)
                                        ts.executeInsert()
                                    }
                                }
                            }
                            if (bulkDefer || (content.length + answer.length) > ScaleSchema.GIANT_CARD_CHARS) {
                                qs.bindLong(1, nid)
                                qs.bindString(2, if (bulkDefer) "migrate" else "giant")
                                qs.bindLong(3, now)
                                qs.executeInsert()
                            } else {
                                upsertFtsRow(sql, nid, title, content, answer)
                            }
                        }
                    }
                }
            }
        }

        // 迁移关系与先修到 64 位 nid 聚簇边表（快照 relations 用 parentId/childId，附带锚点等元数据）
        val eStmt = sql.compileStatement(
            "INSERT OR IGNORE INTO main.scale_node_edges(src_nid,dst_nid,kind,extra_json) VALUES(?,?,?,?)"
        )
        eStmt.use { es ->
            fun migrateEdges(key: String, kind: String, srcKeys: List<String>, dstKey: String) {
                val arr = snap.optJSONArray(key) ?: return
                for (i in 0 until arr.length()) {
                    val row = arr.getJSONObject(i)
                    val srcId = srcKeys.firstNotNullOfOrNull { k -> row.optString(k, "").takeIf { it.isNotBlank() } } ?: continue
                    val src = idToNid[srcId] ?: continue
                    val dst = idToNid[row.optString(dstKey, "")] ?: continue
                    val extra = JSONObject()
                    for (field in listOf("relatedRole", "sourceId", "anchor", "prerequisiteAnchor", "dependentAnchor", "mode", "kind")) {
                        if (row.has(field) && !row.isNull(field)) extra.put(field, row.get(field))
                    }
                    es.bindLong(1, src)
                    es.bindLong(2, dst)
                    es.bindString(3, kind)
                    es.bindString(4, if (extra.length() == 0) "{}" else extra.toString())
                    es.executeInsert()
                }
            }
            migrateEdges("relations", "related", listOf("parentId", "sourceId"), "childId")
            migrateEdges("prerequisites", "prerequisite", listOf("prerequisiteId"), "dependentId")
        }

        rebuildContainerCounts(sql, now)
        sql.execSQL("INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES(?,?)", arrayOf(META_SNAPSHOT_SIG, sig))
        sql.execSQL("INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES(?,?)", arrayOf(META_EDGES_SIG, "1"))
        sql.execSQL("INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES('review_stage_ready','1')")
        sql.setTransactionSuccessful()
        verifiedMigrationPaths[dbKey] = sig
    } finally {
        sql.endTransaction()
    }
}

/**
 * 一次性补导关系/先修边：旧版迁移把 relations 的 parentId/childId 误写成 sourceId/targetId 导致边表为空。
 * 只重建边表，不触碰节点与排程；完成后写入标记，后续零开销。
 */
internal fun ScaleStore.ensureEdgesImported(db: Db, sql: SQLiteDatabase) {
    if (scalarLong(sql, "SELECT 1 FROM main.scale_meta WHERE key='$META_EDGES_SIG' LIMIT 1") == 1L) return
    val raw = db.getKv("library_snapshot") ?: return
    val snap = runCatching { JSONObject(raw) }.getOrNull() ?: return
    val idToNid = HashMap<String, Long>()
    sql.rawQuery("SELECT id,nid FROM main.scale_nodes", null).use { c ->
        while (c.moveToNext()) idToNid[c.getString(0)] = c.getLong(1)
    }
    if (idToNid.isEmpty()) return
    sql.beginTransaction()
    try {
        sql.execSQL("DELETE FROM main.scale_node_edges")
        val eStmt = sql.compileStatement(
            "INSERT OR IGNORE INTO main.scale_node_edges(src_nid,dst_nid,kind,extra_json) VALUES(?,?,?,?)"
        )
        eStmt.use { es ->
            fun migrateEdges(key: String, kind: String, srcKeys: List<String>, dstKey: String) {
                val arr = snap.optJSONArray(key) ?: return
                for (i in 0 until arr.length()) {
                    val row = arr.getJSONObject(i)
                    val srcId = srcKeys.firstNotNullOfOrNull { k -> row.optString(k, "").takeIf { it.isNotBlank() } } ?: continue
                    val src = idToNid[srcId] ?: continue
                    val dst = idToNid[row.optString(dstKey, "")] ?: continue
                    val extra = JSONObject()
                    for (field in listOf("relatedRole", "sourceId", "anchor", "prerequisiteAnchor", "dependentAnchor", "mode", "kind")) {
                        if (row.has(field) && !row.isNull(field)) extra.put(field, row.get(field))
                    }
                    es.bindLong(1, src)
                    es.bindLong(2, dst)
                    es.bindString(3, kind)
                    es.bindString(4, if (extra.length() == 0) "{}" else extra.toString())
                    es.executeInsert()
                }
            }
            migrateEdges("relations", "related", listOf("parentId", "sourceId"), "childId")
            migrateEdges("prerequisites", "prerequisite", listOf("prerequisiteId"), "dependentId")
        }
        sql.execSQL("INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES(?,?)", arrayOf(META_EDGES_SIG, "1"))
        sql.setTransactionSuccessful()
    } finally {
        sql.endTransaction()
    }
}

/** 旧版流式库无损回填：仅补写仍为空 `{}` 的 `scale_nodes.extra_json`，不删除、不重建任何节点。 */
internal fun ScaleStore.backfillExtraFromSnapshot(sql: SQLiteDatabase, snap: JSONObject, sig: String) {
    val cards = snap.optJSONArray("cards") ?: return
    sql.beginTransaction()
    try {
        val uStmt = sql.compileStatement(
            "UPDATE main.scale_nodes SET extra_json=? WHERE id=? AND (extra_json IS NULL OR extra_json='' OR extra_json='{}')"
        )
        uStmt.use { us ->
            for (i in 0 until cards.length()) {
                val card = cards.optJSONObject(i) ?: continue
                val id = card.optString("id", "")
                if (id.isEmpty()) continue
                val extra = cardExtraJson(card)
                if (extra == "{}") continue
                us.clearBindings()
                us.bindString(1, extra)
                us.bindString(2, id)
                us.executeUpdateDelete()
            }
        }
        sql.execSQL("INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES(?,?)", arrayOf(META_SNAPSHOT_SIG, sig))
        sql.setTransactionSuccessful()
    } finally {
        sql.endTransaction()
    }
}
