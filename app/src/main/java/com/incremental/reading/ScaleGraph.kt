package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 卡片关系图谱写入与邻域查询：批量更新关联/先修边并按跳数返回局部子图。 */

internal fun ScaleStore.edgeUpsertBatch(db: Db, edgesJson: String): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val arr = JSONArray(edgesJson)
    var inserted = 0
    sql.beginTransaction()
    try {
        val lookup = sql.compileStatement("SELECT nid FROM main.scale_nodes WHERE id=?")
        val ins = sql.compileStatement(
            "INSERT OR REPLACE INTO main.scale_node_edges(src_nid,dst_nid,kind,extra_json) VALUES(?,?,?,?)"
        )
        lookup.use { l ->
            ins.use { s ->
                for (i in 0 until arr.length()) {
                    val e = arr.getJSONObject(i)
                    val srcNid = runCatching { l.bindString(1, e.getString("sourceId")); l.simpleQueryForLong() }.getOrNull() ?: continue
                    val dstNid = runCatching { l.bindString(1, e.getString("targetId")); l.simpleQueryForLong() }.getOrNull() ?: continue
                    if (srcNid == dstNid) continue
                    s.bindLong(1, srcNid)
                    s.bindLong(2, dstNid)
                    s.bindString(3, e.optString("kind", "related"))
                    s.bindString(4, e.optString("extraJson", "{}"))
                    s.executeInsert()
                    inserted++
                }
            }
        }
        sql.setTransactionSuccessful()
    } finally {
        sql.endTransaction()
    }
    return JSONObject().put("inserted", inserted)
}

/**
 * 按焦点卡执行 1–2 跳有界 BFS 邻域查询（< 30 ms，绝不扫描全库边表）。
 */
internal fun ScaleStore.graphNeighborhood(
    db: Db,
    focusCardId: String?,
    hops: Int = 2,
    maxNodes: Int = 120,
    maxEdges: Int = 250
): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val safeHops = hops.coerceIn(1, 2)
    val safeNodes = maxNodes.coerceIn(1, 500)
    val safeEdges = maxEdges.coerceIn(1, 1500)

    var startNid = -1L
    if (!focusCardId.isNullOrBlank()) {
        sql.rawQuery("SELECT nid FROM main.scale_nodes WHERE id=? AND kind='material'", arrayOf(focusCardId)).use { c ->
            if (c.moveToFirst()) startNid = c.getLong(0)
        }
    }
    if (focusCardId.isNullOrBlank()) {
        sql.rawQuery("SELECT nid FROM main.scale_nodes WHERE kind='material' LIMIT 1", null).use { c ->
            if (c.moveToFirst()) startNid = c.getLong(0)
        }
    }
    if (startNid <= 0L) {
        return JSONObject().put("nodes", JSONArray()).put("edges", JSONArray()).put("truncated", false)
    }

    val visited = LinkedHashSet<Long>()
    val edgeList = ArrayList<Triple<Long, Long, String>>()
    val edgeDedup = HashSet<String>()
    var frontier = listOf(startNid)
    visited.add(startNid)
    var truncated = false

    for (hop in 0 until safeHops) {
        if (frontier.isEmpty() || visited.size >= safeNodes || edgeList.size >= safeEdges) break
        val nextFrontier = ArrayList<Long>()
        val placeholders = frontier.joinToString(",") { "?" }
        val args = frontier.map { it.toString() }.toTypedArray()

        // 四路分别按当前层索引展开，先过滤卡型再计入节点和边上限。
        val queries = listOf(
            """SELECT p.nid,n.nid,'nested' FROM main.scale_nodes n JOIN main.scale_nodes p ON p.id=n.system_parent_id
               WHERE n.nid IN ($placeholders) AND p.kind='material'""",
            """SELECT p.nid,n.nid,'nested' FROM main.scale_nodes p CROSS JOIN main.scale_nodes n
               WHERE p.nid IN ($placeholders) AND n.kind='material' AND n.system_folder_id IS NOT NULL AND n.system_parent_id=p.id""",
            """SELECT e.src_nid,e.dst_nid,'related' FROM main.scale_node_edges e JOIN main.scale_nodes n ON n.nid=e.dst_nid
               WHERE e.src_nid IN ($placeholders) AND e.kind='related' AND n.kind='material'""",
            """SELECT e.src_nid,e.dst_nid,'related' FROM main.scale_node_edges e JOIN main.scale_nodes n ON n.nid=e.src_nid
               WHERE e.dst_nid IN ($placeholders) AND e.kind='related' AND n.kind='material'"""
        )
        for (query in queries) {
            sql.rawQuery("$query LIMIT ${safeEdges + 1}", args).use { c ->
                while (c.moveToNext()) {
                    val s = c.getLong(0)
                    val d = c.getLong(1)
                    val kind = c.getString(2)
                    if (s == d || !edgeDedup.add("$s:$d:$kind")) continue
                    if (edgeList.size >= safeEdges) { truncated = true; break }
                    val peer = if (s in visited) d else s
                    if (peer !in visited) {
                        if (visited.size >= safeNodes) { truncated = true; continue }
                        visited.add(peer)
                        nextFrontier.add(peer)
                    }
                    edgeList.add(Triple(s, d, kind))
                }
            }
        }
        frontier = nextFrontier
    }

    val degree = HashMap<Long, Int>()
    for ((s, d) in edgeList) {
        degree[s] = (degree[s] ?: 0) + 1
        degree[d] = (degree[d] ?: 0) + 1
    }
    val nidToId = HashMap<Long, String>(visited.size * 2)
    val nodesArr = JSONArray()
    val nodePh = visited.joinToString(",") { "?" }
    val nodeArgs = visited.map { it.toString() }.toTypedArray()
    sql.rawQuery(
        "SELECT nid,id,kind,title,priority,system_folder_id,deck_id FROM main.scale_nodes WHERE nid IN ($nodePh)",
        nodeArgs
    ).use { c ->
        while (c.moveToNext()) {
            val nid = c.getLong(0)
            val id = c.getString(1)
            nidToId[nid] = id
            nodesArr.put(
                JSONObject()
                    .put("nid", nid).put("degree", degree[nid] ?: 0)
                    .put("id", id)
                    .put("kind", c.getString(2))
                    .put("title", c.getString(3))
                    .put("priority", c.getInt(4))
                    .put("folderId", if (c.isNull(5)) JSONObject.NULL else c.getString(5))
                    .put("deckId", if (c.isNull(6)) JSONObject.NULL else c.getString(6))
            )
        }
    }
    val edgesArr = JSONArray()
    for ((s, d, k) in edgeList) {
        val sid = nidToId[s] ?: continue
        val did = nidToId[d] ?: continue
        edgesArr.put(JSONObject().put("source", sid).put("target", did).put("sourceId", sid).put("targetId", did).put("kind", k))
    }
    return JSONObject()
        .put("centerId", nidToId[startNid] ?: JSONObject.NULL)
        .put("focusId", nidToId[startNid] ?: JSONObject.NULL)
        .put("nodes", nodesArr)
        .put("edges", edgesArr)
        .put("truncated", truncated)
}

// =========================================================================
// 阶段 E2：待办（索引直取队头 + 单行增量评分落盘 + 冷库追加）
// =========================================================================
