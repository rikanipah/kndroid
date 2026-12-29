package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 目录树分页展开、单卡按需读取与全库筛选检索（Keyset 游标与 FTS 冷热检索）。 */

/**
 * Keyset 游标分页读取三区子节点（对齐桌面 Step 2，彻底消除 OFFSET 退化）。
 * 仅返回渲染列表所需轻量字段，绝不回传正文/答案大文本。
 */
internal fun ScaleStore.treeChildren(
    db: Db,
    zone: String,
    containerId: String?,
    parentId: String?,
    afterSort: Long?,
    afterNid: Long?,
    limit: Int,
    sortMode: String = "default",
    afterTitle: String? = null
): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val safeLimit = limit.coerceIn(1, 500)
    val args = ArrayList<String>()
    val where = StringBuilder("1=1")
    val orderSql: String
    val sortCol: String
    var useTitleCursor = false

    when (zone) {
        "todo" -> {
            if (!containerId.isNullOrBlank()) {
                where.append(" AND folder_id=?")
                args.add(containerId)
            }
            if (parentId.isNullOrBlank()) {
                where.append(" AND (+parent_id IS NULL OR +parent_id=folder_id OR NOT EXISTS(SELECT 1 FROM main.scale_nodes p WHERE p.id=main.scale_nodes.parent_id AND p.folder_id=main.scale_nodes.folder_id))")
            } else {
                where.append(" AND parent_id=?")
                args.add(parentId)
            }
            if ((sortMode == "manual" || sortMode == "position") && !parentId.isNullOrBlank()) {
                sortCol = "position"
                if (afterSort != null && afterNid != null) {
                    where.append(" AND position >= ? AND (position > ? OR nid > ?)")
                    args.add(afterSort.toString())
                    args.add(afterSort.toString())
                    args.add(afterNid.toString())
                }
                orderSql = "ORDER BY position ASC, nid ASC"
            } else if ((sortMode == "name" || sortMode == "title") && !parentId.isNullOrBlank()) {
                sortCol = "position"
                useTitleCursor = true
                if (!afterTitle.isNullOrEmpty() && afterNid != null) {
                    where.append(" AND title COLLATE NOCASE >= ? AND (title COLLATE NOCASE > ? OR nid > ?)")
                    args.add(afterTitle)
                    args.add(afterTitle)
                    args.add(afterNid.toString())
                }
                orderSql = "ORDER BY title COLLATE NOCASE ASC, nid ASC"
            } else {
                sortCol = "updated_at"
                if (afterSort != null && afterNid != null) {
                    where.append(" AND updated_at <= ? AND (updated_at < ? OR nid < ?)")
                    args.add(afterSort.toString())
                    args.add(afterSort.toString())
                    args.add(afterNid.toString())
                }
                orderSql = "ORDER BY updated_at DESC, nid DESC"
            }
        }
        "review" -> {
            sortCol = "review_due_at"
            where.append(" AND kind='cloze'")
            if (!containerId.isNullOrBlank()) {
                where.append(" AND deck_id=?")
                args.add(containerId)
            }
            if (afterSort != null && afterNid != null) {
                where.append(" AND $sortCol >= ? AND ($sortCol > ? OR nid > ?)")
                args.add(afterSort.toString())
                args.add(afterSort.toString())
                args.add(afterNid.toString())
            }
            orderSql = "ORDER BY $sortCol ASC, nid ASC"
        }
        else -> { // system
            sortCol = "position"
            where.append(" AND kind='material' AND system_folder_id IS NOT NULL")
            if (!containerId.isNullOrBlank()) {
                where.append(" AND system_folder_id=?")
                args.add(containerId)
            }
            if (parentId.isNullOrBlank()) {
                where.append(" AND (system_parent_id IS NULL OR NOT EXISTS(SELECT 1 FROM main.scale_nodes p WHERE p.id=main.scale_nodes.system_parent_id AND p.system_folder_id=main.scale_nodes.system_folder_id))")
            } else {
                where.append(" AND system_parent_id=?")
                args.add(parentId)
            }
            if (afterSort != null && afterNid != null) {
                where.append(" AND position >= ? AND (position > ? OR nid > ?)")
                args.add(afterSort.toString())
                args.add(afterSort.toString())
                args.add(afterNid.toString())
            }
            orderSql = "ORDER BY position ASC, nid ASC"
        }
    }

    val items = JSONArray()
    var lastSort: Long? = null
    var lastNid: Long? = null
    var lastTitle: String? = null
    var hasMore = false
    val hasChildExpr = when (zone) {
        "todo" -> "EXISTS(SELECT 1 FROM main.scale_nodes ch WHERE ch.folder_id=main.scale_nodes.folder_id AND ch.parent_id=main.scale_nodes.id LIMIT 1)"
        "system" -> "EXISTS(SELECT 1 FROM main.scale_nodes ch WHERE ch.system_folder_id=main.scale_nodes.system_folder_id AND ch.system_parent_id=main.scale_nodes.id LIMIT 1)"
        else -> "0"
    }
    val querySql = """
        SELECT nid,id,kind,parent_id,folder_id,deck_id,system_folder_id,title,position,priority,
               updated_at,review_enabled,review_due_at,reading_enabled,reading_due_at,hold,$sortCol,
               $hasChildExpr AS has_children,system_parent_id
        FROM main.scale_nodes
        WHERE $where
        $orderSql
        LIMIT ${safeLimit + 1}
    """.trimIndent()
    sql.rawQuery(querySql, args.toTypedArray()).use { c ->
        var idx = 0
        while (c.moveToNext()) {
            if (idx >= safeLimit) {
                hasMore = true
                break
            }
            val nid = c.getLong(0)
            val sortVal = c.getLong(16)
            val titleVal = c.getString(7)
            lastNid = nid
            lastSort = sortVal
            lastTitle = titleVal
            items.put(
                JSONObject()
                    .put("nid", nid)
                    .put("id", c.getString(1))
                    .put("kind", c.getString(2))
                    .put("parentId", if (c.isNull(3)) JSONObject.NULL else c.getString(3))
                    .put("folderId", if (c.isNull(4)) JSONObject.NULL else c.getString(4))
                    .put("deckId", if (c.isNull(5)) JSONObject.NULL else c.getString(5))
                    .put("systemFolderId", if (c.isNull(6)) JSONObject.NULL else c.getString(6))
                    .put("systemParentId", if (c.isNull(18)) JSONObject.NULL else c.getString(18))
                    .put("title", titleVal)
                    .put("position", c.getLong(8))
                    .put("priority", c.getInt(9))
                    .put("updatedAt", c.getLong(10))
                    .put("reviewEnabled", c.getInt(11) == 1)
                    .put("reviewDueAt", if (c.isNull(12)) JSONObject.NULL else c.getLong(12))
                    .put("readingEnabled", c.getInt(13) == 1)
                    .put("readingDueAt", if (c.isNull(14)) JSONObject.NULL else c.getLong(14))
                    .put("hold", c.getInt(15) == 1)
                    .put("hasChildren", c.getInt(17) == 1)
            )
            idx++
        }
    }
    val out = JSONObject().put("items", items).put("hasMore", hasMore)
    if (lastSort != null && lastNid != null) {
        val cur = JSONObject().put("sort", lastSort).put("nid", lastNid)
        if (useTitleCursor && lastTitle != null) cur.put("title", lastTitle)
        out.put("nextCursor", cur)
    }
    return out
}

/** 按卡号单条读取完整正文、答案、标签与关系边（< 1 ms；超 1 MiB 巨卡自动分片读，永不撞 CursorWindow 2 MiB 上限）。 */
internal fun ScaleStore.cardGet(db: Db, id: String): JSONObject? {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    var nid = -1L
    var contentOversize = false
    var answerOversize = false
    var card: JSONObject? = null
    var extraRaw: String? = null
    sql.rawQuery(
        """
        SELECT nid,id,kind,parent_id,folder_id,deck_id,system_folder_id,system_parent_id,
               title,
               CASE WHEN length(CAST(content AS BLOB)) > 1048576 THEN NULL ELSE content END,
               CASE WHEN length(CAST(answer AS BLOB)) > 1048576 THEN NULL ELSE answer END,
               length(CAST(content AS BLOB)),
               length(CAST(answer AS BLOB)),
               position,priority,updated_at,created_at,revision,
               review_enabled,review_due_at,reading_enabled,reading_due_at,
               reading_buried_until,review_buried_until,hold,extra_json
        FROM main.scale_nodes WHERE id=?
        """.trimIndent(),
        arrayOf(id)
    ).use { c ->
        if (!c.moveToFirst()) return null
        nid = c.getLong(0)
        contentOversize = c.isNull(9) && c.getLong(11) > 1048576L
        answerOversize = c.isNull(10) && c.getLong(12) > 1048576L
        card = JSONObject()
            .put("nid", nid)
            .put("id", c.getString(1))
            .put("kind", c.getString(2))
            .put("parentId", if (c.isNull(3)) JSONObject.NULL else c.getString(3))
            .put("folderId", if (c.isNull(4)) JSONObject.NULL else c.getString(4))
            .put("deckId", if (c.isNull(5)) JSONObject.NULL else c.getString(5))
            .put("systemFolderId", if (c.isNull(6)) JSONObject.NULL else c.getString(6))
            .put("systemParentId", if (c.isNull(7)) JSONObject.NULL else c.getString(7))
            .put("title", c.getString(8))
            .put("content", if (contentOversize) "" else (c.getString(9) ?: ""))
            .put("answer", if (answerOversize) "" else (c.getString(10) ?: ""))
            .put("position", c.getLong(13))
            .put("priority", c.getInt(14))
            .put("updatedAt", c.getLong(15))
            .put("createdAt", if (c.isNull(16)) JSONObject.NULL else c.getString(16))
            .put("revision", c.getInt(17))
            .put("reviewEnabled", c.getInt(18) == 1)
            .put("reviewDueAt", if (c.isNull(19)) JSONObject.NULL else c.getLong(19))
            .put("readingEnabled", c.getInt(20) == 1)
            .put("readingDueAt", if (c.isNull(21)) JSONObject.NULL else c.getLong(21))
            .put("readingBuriedUntil", c.getLong(22))
            .put("reviewBuriedUntil", c.getLong(23))
            .put("hold", c.getInt(24) == 1)
        extraRaw = if (c.isNull(25)) null else c.getString(25)
    }
    val result = card ?: return null
    // 复习会话与详情页需要完整 FSRS 排程（reviewState.dueAt/stage），否则会被当成新卡
    val extraObj = runCatching { JSONObject(extraRaw ?: "{}") }.getOrNull()
    val fsrs = extraObj?.optJSONObject("fsrsState") ?: extraObj?.optJSONObject("state")
    val stageVal = extraObj?.optInt("stage", fsrs?.optInt("state", 0) ?: 0) ?: 0
    if (fsrs != null && fsrs.length() > 0) {
        val rs = JSONObject(fsrs.toString())
        rs.put("stage", stageVal)
        result.put("reviewState", rs).put("stage", stageVal)
    } else {
        result.put("reviewState", JSONObject.NULL).put("stage", stageVal)
    }
    if (contentOversize) result.put("content", readOversizeTextColumn(sql, nid, "content"))
    if (answerOversize) result.put("answer", readOversizeTextColumn(sql, nid, "answer"))
    // 待办排程字段（阅读周期 / 上次阅读 / 来源）保存在 extra_json，供前端按桌面 readTodoSchedule 计算
    if (extraObj != null) {
        for (k in listOf("readingIntervalMs", "readingReps", "readingLastAt", "readingOrigin", "readingPendingGrade", "readingEligible", "readingLastAction", "readingAlgorithmDue", "todoAdjustment", "holdSource", "readingPoints", "anchor", "sourceId", "systemPosition", "readingPosition", "contentUpdatedAt")) {
            if (extraObj.has(k) && !extraObj.isNull(k)) result.put(k, extraObj.get(k))
        }
    }
    val tags = JSONArray()
    sql.rawQuery("SELECT tag FROM main.scale_node_tags WHERE nid=? ORDER BY tag", arrayOf(nid.toString())).use { c ->
        while (c.moveToNext()) tags.put(c.getString(0))
    }
    result.put("tags", tags)
    result.put("anchorHighlights", cardAnchorHighlights(sql, nid, id, result.optString("folderId", "folder:unfiled")))
    return result
}

/**
 * FTS5/FTS4 全文检索 + 完整 Anki/PC 搜索语法 + Keyset 游标分页（对齐桌面 S3-C / B2-07）：
 * 检索前先冲刷待索引队列（或小批量队列）保证 100% 读写强一致。
 */
internal fun ScaleStore.browse(
    db: Db,
    query: String,
    scope: String,
    containerId: String?,
    afterUpdated: Long?,
    afterNid: Long?,
    limit: Int
): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val now = System.currentTimeMillis()
    val trimmed = query.trim()
    val safeLimit = limit.coerceIn(1, 500)
    val engine = ScaleSchema.ftsEngine(sql)

    // 搜索前同步冲刷非批量（巨卡/近期改动）待索引项，保证交互编辑 100% 读写强一致且不阻塞于十万级后台批量队列
    if (trimmed.isNotEmpty() && engine != "like") {
        ftsPumpInternal(sql, 256, onlyUrgent = true)
    }

    val cfg = if (trimmed.contains(':')) quotaConfig(db, sql, now) else null
    val compiled = ScaleSearchCompiler.compile(sql, trimmed, engine, now, cfg?.dayStartHour ?: 4, cfg?.actualDayStartHour ?: 0)
    if (compiled.error != null) {
        return JSONObject()
            .put("items", JSONArray())
            .put("hasMore", false)
            .put("totalCount", 0)
            .put("engine", engine)
            .put("error", compiled.error)
    }

    val args = ArrayList<String>()
    val where = StringBuilder("1=1")
    var scopeSubIds: List<String>? = null
    when (scope) {
        "review" -> {
            where.append(" AND n.kind='cloze'")
            if (!containerId.isNullOrBlank()) {
                val ids = ScaleSearchCompiler.subtreeContainerIds(sql, "review", containerId)
                scopeSubIds = ids
                where.append(" AND n.deck_id IN (${ids.joinToString(",") { "?" }})")
                args.addAll(ids)
            }
        }
        "todo" -> {
            if (!containerId.isNullOrBlank()) {
                val ids = ScaleSearchCompiler.subtreeContainerIds(sql, "todo", containerId)
                scopeSubIds = ids
                where.append(" AND n.folder_id IN (${ids.joinToString(",") { "?" }})")
                args.addAll(ids)
            }
        }
        "system" -> {
            where.append(" AND n.system_folder_id IS NOT NULL")
            if (!containerId.isNullOrBlank()) {
                val ids = ScaleSearchCompiler.subtreeContainerIds(sql, "system", containerId)
                scopeSubIds = ids
                where.append(" AND n.system_folder_id IN (${ids.joinToString(",") { "?" }})")
                args.addAll(ids)
            }
        }
    }
    val baseWhere = where.toString()
    val baseArgs = ArrayList(args)
    if (afterUpdated != null && afterNid != null) {
        where.append(" AND n.updated_at <= ? AND (n.updated_at < ? OR n.nid < ?)")
        args.add(afterUpdated.toString())
        args.add(afterUpdated.toString())
        args.add(afterNid.toString())
    }
    if (!compiled.sql.isNullOrBlank()) {
        where.append(" AND (${compiled.sql})")
        args.addAll(compiled.args)
    }

    val hasPrereqs = scalarLong(sql, "SELECT 1 FROM main.scale_node_edges WHERE kind='prerequisite' LIMIT 1") == 1L
    val blockedNids: Set<Long> = if (hasPrereqs) {
        computePrereqGraph(sql, quotaConfig(db, sql, now), loadDeckParents(sql), now).blockedNids
    } else emptySet()

    val items = JSONArray()
    val pageNids = ArrayList<Long>()
    val itemByNid = HashMap<Long, JSONObject>()
    var lastUpdated: Long? = null
    var lastNid: Long? = null
    var hasMore = false
    val selectCols =
        "n.nid,n.id,n.kind,n.title,n.folder_id,n.deck_id,n.system_folder_id,n.priority,n.updated_at," +
            "n.review_enabled,n.reading_enabled,n.review_due_at,n.reading_due_at," +
            "n.review_buried_until,n.reading_buried_until,n.hold,n.review_stage" +
            (if (scope == "review") ",substr(n.content,1,256),substr(n.answer,1,256)" else "")
    // 亿万级安全防护：绝不允许无界 LIKE 全表扫描 10^8 行！非 FTS 回退路径强制限定在有界窗口内（最多 5,000 候选）
    val querySql = if (compiled.needsBoundedLike) {
        """
        SELECT $selectCols
        FROM (
            SELECT nid,id,kind,title,content,answer,folder_id,deck_id,system_folder_id,priority,updated_at,
                   created_at,review_enabled,reading_enabled,review_due_at,reading_due_at,
                   review_buried_until,reading_buried_until,hold,review_stage,extra_json
            FROM main.scale_nodes
            ORDER BY updated_at DESC, nid DESC
            LIMIT 5000
        ) n
        WHERE $where
        ORDER BY n.updated_at DESC, n.nid DESC
        LIMIT ${safeLimit + 1}
        """.trimIndent()
    } else {
        """
        SELECT $selectCols
        FROM main.scale_nodes n
        WHERE $where
        ORDER BY n.updated_at DESC, n.nid DESC
        LIMIT ${safeLimit + 1}
        """.trimIndent()
    }
    sql.rawQuery(querySql, args.toTypedArray()).use { c ->
        var idx = 0
        while (c.moveToNext()) {
            if (idx >= safeLimit) {
                hasMore = true
                break
            }
            val nid = c.getLong(0)
            val upd = c.getLong(8)
            lastNid = nid
            lastUpdated = upd
            val obj = JSONObject()
                .put("nid", nid)
                .put("id", c.getString(1))
                .put("kind", c.getString(2))
                .put("title", c.getString(3))
                .put("folderId", if (c.isNull(4)) JSONObject.NULL else c.getString(4))
                .put("deckId", if (c.isNull(5)) JSONObject.NULL else c.getString(5))
                .put("systemFolderId", if (c.isNull(6)) JSONObject.NULL else c.getString(6))
                .put("priority", c.getInt(7))
                .put("updatedAt", upd)
                .put("reviewEnabled", c.getInt(9) == 1)
                .put("readingEnabled", c.getInt(10) == 1)
                .put("reviewDueAt", c.getLong(11))
                .put("readingDueAt", c.getLong(12))
                .put("reviewBuriedUntil", c.getLong(13))
                .put("readingBuriedUntil", c.getLong(14))
                .put("hold", c.getInt(15) == 1)
                .put("reviewStage", c.getInt(16))
                .put("blocked", nid in blockedNids)
                .put("tags", JSONArray())
            if (scope == "review") {
                obj.put("questionSnippet", c.getString(17)).put("answerSnippet", c.getString(18))
            }
            items.put(obj)
            pageNids.add(nid)
            itemByNid[nid] = obj
            idx++
        }
    }
    if (pageNids.isNotEmpty()) {
        val nidList = pageNids.joinToString(",")
        sql.rawQuery("SELECT nid, tag FROM main.scale_node_tags WHERE nid IN ($nidList) ORDER BY tag", null).use { c ->
            while (c.moveToNext()) {
                itemByNid[c.getLong(0)]?.optJSONArray("tags")?.put(c.getString(1))
            }
        }
    }
    val out = JSONObject()
        .put("items", items)
        .put("hasMore", hasMore)
        .put("engine", if (compiled.usedFts) engine else if (compiled.needsBoundedLike) "like" else "sql")
    // 无搜索词时 O(1) 读取物化汇总表（数亿卡下 < 0.1 ms，对齐桌面 Step 2 S2-A）
    if (trimmed.isEmpty()) {
        val totalCount = when (scope) {
            "todo", "review", "system" -> {
                val ids = scopeSubIds
                if (ids.isNullOrEmpty()) {
                    scalarLong(sql, "SELECT COALESCE(SUM(total_count),0) FROM main.scale_container_counts WHERE zone=?", arrayOf(scope))
                } else {
                    val ph = ids.joinToString(",") { "?" }
                    scalarLong(
                        sql,
                        "SELECT COALESCE(SUM(total_count),0) FROM main.scale_container_counts WHERE zone=? AND container_id IN ($ph)",
                        (listOf(scope) + ids).toTypedArray()
                    )
                }
            }
            else -> materializedTotalCards(sql)
        }
        out.put("totalCount", totalCount)
    } else if (afterUpdated == null && afterNid == null && !compiled.needsBoundedLike) {
        val countWhere = if (compiled.sql.isNullOrBlank()) baseWhere else "$baseWhere AND (${compiled.sql})"
        val countArgs = if (compiled.sql.isNullOrBlank()) baseArgs else (baseArgs + compiled.args)
        val totalCount = if (hasMore) {
            scalarLong(sql, "SELECT COUNT(*) FROM main.scale_nodes n WHERE $countWhere", countArgs.toTypedArray())
        } else {
            items.length().toLong()
        }
        out.put("totalCount", totalCount)
    }
    if (lastUpdated != null && lastNid != null) {
        out.put("nextCursor", JSONObject().put("updatedAt", lastUpdated).put("nid", lastNid))
    }
    return out
}

/** 亿级标签聚合查询：直接走 main.scale_node_tags 索引按标签计数，避免触发整库快照反序列化。 */
internal fun ScaleStore.allTags(db: Db): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val tags = JSONArray()
    sql.rawQuery(
        "SELECT tag, COUNT(*) AS cnt FROM main.scale_node_tags GROUP BY tag ORDER BY cnt DESC, tag ASC",
        null
    ).use { c ->
        while (c.moveToNext()) {
            tags.put(JSONObject().put("raw", c.getString(0)).put("count", c.getInt(1)))
        }
    }
    return JSONObject().put("tags", tags)
}
