package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 手动备份和目录重开共用同一份业务数据，不复制配对、同步口令或待发队列。 */
internal fun Db.restoreOffline(plan: PortableLibrary.Plan) {
    val sql = writableDatabase
    sql.beginTransaction()
    try {
        check(getKv("library_snapshot") == null)
        saveSnapshot(plan.snapshot)
        // 仅独立整库导入带入历史。保留创建时间，确认新库时才恢复计时。
        val now = System.currentTimeMillis()
        val policy = LocalRetention(plan.snapshotHours)
        if (policy.snapshotHours != 24) setKv(LocalRetention.key, policy.json())
        for (version in plan.fileHistory) {
            val row = JSONObject(version.toString())
            val age = row.remove("ageMs") as Number
            check(age.toLong() in 0L until policy.duration)
            val start = now - age.toLong()
            setKv("fileHistory:$start:${java.util.UUID.randomUUID()}", row.put("retentionStart", start).toString())
        }
        for (i in 0 until plan.grades.length()) check(recordReviewOp(plan.grades.getJSONObject(i)))
        check(loadSnapshot() == plan.snapshot)
        sql.setTransactionSuccessful()
    } finally {
        sql.endTransaction()
    }
}

internal fun Db.exportReviews(): JSONArray = exportReviewsForCards(null)

private fun Db.forEachPortableReview(emit: (JSONObject) -> Unit) {
    // 附库保留撤销行；同一事件的扩展明细优先沿用旧库。非整库导出维持旧表语义。
    val source = """
        SELECT h.event_id,h.node_id,h.reviewed_at,h.rating,h.algorithm_version,h.before_state,h.after_state,
               COALESCE(r.details,h.details),h.undone_at FROM hist.hist_review_log h
        LEFT JOIN main.review_log r ON h.event_id=r.event_id ORDER BY h.seq
    """
    readableDatabase.rawQuery(source, null).use { rows ->
        while (rows.moveToNext()) {
            emit(JSONObject().put("kind", "fsrs").put("id", rows.getString(0)).put("nodeId", rows.getString(1))
                .put("reviewedAt", rows.getLong(2)).put("rating", rows.getInt(3)).put("algorithmVersion", rows.getString(4))
                .put("beforeState", rows.getString(5)).put("afterState", rows.getString(6)).put("details", rows.getString(7))
                .put("undoneAt", if (rows.isNull(8)) JSONObject.NULL else rows.getLong(8)))
        }
    }
}

// 只提供统计需要的字段。整库查询不取记忆快照，单卡查询只取本卡的评价后状态。
internal fun Db.reviewStatistics(nodeId: String): String {
    val single = nodeId.isNotEmpty()
    val stateColumn = if (single) ",after_state,algorithm_version" else ""
    val filter = if (single) " AND node_id=?" else ""
    val result = JSONObject()
    readableDatabase.rawQuery(
        "SELECT event_id,before_state,details$stateColumn FROM review_log WHERE undone_at IS NULL$filter",
        if (single) arrayOf(nodeId) else null
    ).use { rows ->
        fun obj(index: Int) = runCatching { JSONObject(rows.getString(index)) }.getOrNull()
        while (rows.moveToNext()) {
            val before = obj(1)
            val details = obj(2)
            val fact = ReviewMetrics.facts(before, details)
            if (single) {
                val after = obj(3)
                val snapshot = JSONObject()
                for (key in listOf("lastReviewAt", "cardId", "stability", "stabilityFast", "difficulty", "reps", "state")) {
                    snapshot.put(key, after?.opt(key))
                }
                fact.put("after", snapshot).put("algorithm", rows.getString(4))
            }
            result.put(rows.getString(0), fact)
        }
    }
    return result.toString()
}

// 只读取训练使用的复习历史。有效牌组、撤销、截止时间与 Anki 分段在工作线程送入训练前核对。
internal fun Db.trainingRows(libraryId: String): String {
    val result = JSONArray()
    readableDatabase.rawQuery(
        """SELECT node_id,reviewed_at,rating,before_state,details,after_state FROM review_log
           WHERE undone_at IS NULL AND node_id<>'' AND event_id<>'' AND rating IN (1,2,3,4)
             AND typeof(reviewed_at)='integer' AND reviewed_at BETWEEN 1 AND 253402207200000
             AND details IS NOT NULL AND before_state IS NOT NULL
           ORDER BY reviewed_at DESC,event_id DESC""", null
    ).use { rows ->
        while (rows.moveToNext()) {
            val difficulty = runCatching { JSONObject(rows.getString(5)).opt("difficulty") }.getOrNull()
            result.put(JSONObject().put("difficulty", difficulty).put("node_id", rows.getString(0)).put("reviewed_at", rows.getLong(1))
                .put("rating", rows.getInt(2)).put("before_state", rows.getString(3)).put("details", rows.getString(4)))
        }
    }
    return JSONObject().put("library", libraryId).put("rows", result).toString()
}

/** 仅整库备份携带仍在保留期内且能随库还原的历史。 */
internal fun Db.writePortableBackup(
    file: java.io.File,
    name: String,
    asset: (String) -> java.io.File,
    onProgress: ((Long, Long) -> Unit)? = null,
) {
    val snapshot = ScaleStore.exportDb(this) ?: loadSnapshot()
    val ids = HashSet<String>()
    var packaged = snapshot
    val owners = PortableLibrary.historyOwners(snapshot) { root ->
        val logs = root.optJSONArray("logs") ?: JSONArray()
        for (i in 0 until logs.length()) check(ids.add(logs.getJSONObject(i).getString("eventId")))
        val readings = root.optJSONArray("readingLogs") ?: return@historyOwners
        if (readings.length() > 0 && ScaleSnapshotExport.attachReadingHistory(readableDatabase, readings)) {
            packaged = root.toString()
        }
    }
    val saved = System.currentTimeMillis()
    val policy = LocalRetention.read(readableDatabase)
    val versions = JSONArray()
    val sql = readableDatabase
    sql.rawQuery("SELECT $KV_COLUMNS FROM kv_store WHERE key GLOB 'fileHistory:*' ORDER BY rowid", null).use { rows ->
        while (rows.moveToNext()) {
            val key = rows.getString(0)
            val row = JSONObject(if (rows.isNull(1)) checkNotNull(sql.readKv(key)) else rows.getString(1))
            val start = row.optLong("retentionStart", row.getLong("createdAt"))
            if (start <= saved - policy.duration || owners[row.getString("nodeId")] != row.getString("kind")) continue
            check(key.startsWith("fileHistory:$start:"))
            val version = JSONObject().put("ageMs", saved - start)
            for (field in listOf("nodeId", "kind", "title", "content", "answer", "createdAt")) version.put(field, row.get(field))
            versions.put(version)
        }
    }
    val history = if (versions.length() == 0 && policy.snapshotHours == 24) null else JSONObject().put("snapshotHours", policy.snapshotHours).put("savedAt", saved).put("versions", versions)
    // 测量和写入都重开游标，只保留 ID 索引；两遍输出摘要不同即拒绝发布。
    val stream: ((JSONObject) -> Unit) -> Unit = { emit ->
        var count = 0
        fun accept(row: JSONObject) {
            check(row.getString("id") in ids) { "复习明细与快照不一致。" }
            emit(row)
            count++
        }
        forEachPortableReview(::accept)
        if (count == 0) {
            val legacy = exportReviews()
            for (i in 0 until legacy.length()) accept(legacy.getJSONObject(i))
        }
        check(count == ids.size) { "复习明细与快照不一致。" }
    }
    PortableLibrary.writePackage(file, name, packaged, JSONArray(), history, asset, onProgress, stream) { meta, zip ->
        ArchiveShelf.export(this, saved, meta, zip)
    }
}
