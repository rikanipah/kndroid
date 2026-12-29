package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** 关系型库导出：以整库快照为骨架拼接最新节点、容器、关系与历史，供统计与同步对账。 */
internal object ScaleSnapshotExport {
    /**
     * 分段缓存：按 ScaleSchema 的写入计数器判断哪一段需要重建。
     * 同一进程内重复导出（统计/卡片信息/同步对账）时，未变化的段落直接复用上次拼好的 JSON，
     * 只有真正被改动的表才重新查询拼接（增量导出）。
     */
    private class Cache(val path: String?, val entries: Map<String, Pair<String, String>>)

    @Volatile private var cache: Cache? = null

    /** 最近一次完整导出的结果：库路径与全部写入计数未变（且快照未被外部改写）时直接复用，零重建。 */
    @Volatile private var fullCache: Triple<String?, String, String>? = null

    fun invalidateCache(path: String? = null) {
        if (path == null) {
            cache = null
            fullCache = null
        } else {
            if (cache?.path == path) cache = null
            if (fullCache?.first == path) fullCache = null
        }
    }

    private fun jsonVal(v: Any?): String = when (v) {
        null, JSONObject.NULL -> "null"
        is String -> JSONObject.quote(v)
        else -> v.toString()
    }

    private fun jsonNum(raw: String?, key: String): String? {
        if (raw == null) return null
        val marker = "\"" + key + "\":"
        val i = raw.indexOf(marker)
        if (i < 0) return null
        var j = i + marker.length
        while (j < raw.length && raw[j].isWhitespace()) j++
        val start = j
        if (j < raw.length && (raw[j] == '-' || raw[j] == '+')) j++
        while (j < raw.length && (raw[j].isDigit() || raw[j] == '.' || raw[j] == 'e' || raw[j] == 'E')) j++
        if (j == start) return null
        val v = raw.substring(start, j)
        return if (v == "-" || v == "+") null else v
    }

    private fun q(s: String?) = JSONObject.quote(s ?: "")

    /** 读取写入计数器快照（key → value）；计数器不存在（尚未建触发器）时返回空表。 */
    private fun readCounters(sql: SQLiteDatabase): Map<String, String> {
        val out = HashMap<String, String>()
        sql.rawQuery(
            "SELECT key, value FROM main.scale_meta WHERE key LIKE 'wr_%' ORDER BY key",
            null,
        ).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getString(1)
        }
        runCatching {
            sql.rawQuery(
                "SELECT COUNT(*) FROM main.sqlite_master WHERE type='trigger' AND name LIKE 'wr_%'",
                null,
            ).use { c ->
                if (c.moveToFirst()) out["wr_triggers"] = c.getLong(0).toString()
            }
        }
        // hist 库无法建跨库触发器（SQLite 限制）：用（条数, 最大 seq, 已撤销条数）作为日志段的轻量指纹。
        runCatching {
            sql.rawQuery(
                "SELECT COUNT(*), COALESCE(MAX(seq),0), COALESCE(SUM(CASE WHEN undone_at IS NULL THEN 0 ELSE 1 END),0) FROM hist.hist_review_log",
                null,
            ).use { c ->
                if (c.moveToFirst()) out["fp_review_log"] = "${c.getLong(0)}:${c.getLong(1)}:${c.getLong(2)}"
            }
        }
        runCatching {
            sql.rawQuery(
                "SELECT COUNT(*), COALESCE(MAX(seq),0), COALESCE(SUM(CASE WHEN undone_at IS NULL THEN 0 ELSE 1 END),0) FROM hist.hist_reading_log",
                null,
            ).use { c ->
                if (c.moveToFirst()) out["fp_reading_log"] = "${c.getLong(0)}:${c.getLong(1)}:${c.getLong(2)}"
            }
        }
        return out
    }

    private fun buildContainers(sql: SQLiteDatabase): String {
        val foldersSb = StringBuilder("[")
        val decksSb = StringBuilder("[")
        val systemSb = StringBuilder("[")
        var fFirst = true; var dFirst = true; var sFirst = true
        sql.rawQuery(
            "SELECT id,zone,parent_id,title,position FROM main.scale_containers ORDER BY zone,position,cid",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val sb = when (c.getString(1)) {
                    "todo" -> foldersSb; "review" -> decksSb; else -> systemSb
                }
                val first = when (c.getString(1)) { "todo" -> fFirst; "review" -> dFirst; else -> sFirst }
                if (!first) sb.append(',')
                when (c.getString(1)) { "todo" -> fFirst = false; "review" -> dFirst = false; else -> sFirst = false }
                sb.append("{\"id\":").append(q(c.getString(0)))
                    .append(",\"parentId\":").append(if (c.isNull(2)) "null" else q(c.getString(2)))
                    .append(",\"title\":").append(q(c.getString(3)))
                    .append(",\"position\":").append(c.getLong(4)).append('}')
            }
        }
        foldersSb.append(']'); decksSb.append(']'); systemSb.append(']')
        return foldersSb.toString() + "\u0000" + decksSb.toString() + "\u0000" + systemSb.toString()
    }

    private fun buildCards(sql: SQLiteDatabase): String {
        val tagsByNid = HashMap<Long, StringBuilder>()
        sql.rawQuery("SELECT nid,tag FROM main.scale_node_tags ORDER BY nid,tag", null).use { c ->
            while (c.moveToNext()) {
                val sb = tagsByNid.getOrPut(c.getLong(0)) { StringBuilder("[") }
                if (sb.length > 1) sb.append(',')
                sb.append(q(c.getString(1)))
            }
        }
        val cardsSb = StringBuilder("[")
        var cFirst = true
        sql.rawQuery(
            """
            SELECT nid,id,kind,parent_id,folder_id,deck_id,system_folder_id,system_parent_id,
                   title,content,answer,position,priority,updated_at,created_at,revision,
                   review_enabled,review_due_at,reading_enabled,reading_due_at,
                   reading_buried_until,review_buried_until,extra_json
            FROM main.scale_nodes ORDER BY nid
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val nid = c.getLong(0)
                val content = if (c.isNull(9)) ScaleStore.readOversizeTextColumn(sql, nid, "content") else c.getString(9) ?: ""
                val answer = if (c.isNull(10)) ScaleStore.readOversizeTextColumn(sql, nid, "answer") else c.getString(10) ?: ""
                val extraRaw = if (c.isNull(22)) null else c.getString(22)
                val extra = if (extraRaw.isNullOrBlank() || extraRaw == "{}") null else runCatching { JSONObject(extraRaw) }.getOrNull()
                val fsrs = extra?.optJSONObject("fsrsState") ?: extra?.optJSONObject("state")
                val stage = if (extra != null && extra.has("stage") && !extra.isNull("stage")) extra.optInt("stage", 0)
                else (fsrs?.optInt("state", 0) ?: 0)
                if (!cFirst) cardsSb.append(',')
                cFirst = false
                cardsSb.append("{\"id\":").append(q(c.getString(1)))
                    .append(",\"kind\":").append(q(c.getString(2)))
                    .append(",\"title\":").append(q(c.getString(8)))
                    .append(",\"position\":").append(c.getLong(11))
                    .append(",\"revision\":").append(c.getInt(15))
                    .append(",\"priority\":").append(c.getInt(12))
                    .append(",\"deckId\":").append(if (c.isNull(5)) q("review-deck:default") else q(c.getString(5)))
                    .append(",\"stage\":").append(stage)
                    .append(",\"dueAt\":").append(if (c.isNull(17)) 0L else c.getLong(17))
                    .append(",\"buriedUntil\":").append(c.getLong(21))
                    .append(",\"algorithmVersion\":").append(q(extra?.optString("algorithmVersion", "")?.takeIf { it.isNotBlank() } ?: fsrs?.optString("algorithmVersion", "")?.takeIf { it.isNotBlank() } ?: "ts-fsrs/6.0.0:FSRS-6"))
                    .append(",\"lapses\":").append(fsrs?.optInt("lapses", 0) ?: 0)
                    .append(",\"readingDueAt\":").append(if (c.isNull(19)) "null" else c.getLong(19).toString())
                    .append(",\"readingReps\":").append(extra?.optLong("readingReps", 0L) ?: 0L)
                    .append(",\"readingIntervalMs\":").append(extra?.optLong("readingIntervalMs", 0L) ?: 0L)
                    .append(",\"readingLastAt\":").append(if (extra != null && extra.has("readingLastAt") && !extra.isNull("readingLastAt")) extra.opt("readingLastAt")?.toString() ?: "null" else "null")
                    .append(",\"readingBuriedUntil\":").append(c.getLong(20))
                    .append(",\"readingPosition\":").append(extra?.optLong("readingPosition", 0L) ?: 0L)
                    .append(",\"systemFolderId\":").append(if (c.isNull(6)) "null" else q(c.getString(6)))
                    .append(",\"systemParentId\":").append(if (c.isNull(7)) "null" else q(c.getString(7)))
                    .append(",\"parentId\":").append(if (c.isNull(3)) "null" else q(c.getString(3)))
                    .append(",\"folderId\":").append(if (c.isNull(4)) q("folder:unfiled") else q(c.getString(4)))
                    .append(",\"createdAt\":").append(if (c.isNull(14)) "null" else q(c.getString(14)))
                    .append(",\"updatedAt\":").append(c.getLong(13))
                    .append(",\"contentUpdatedAt\":").append(extra?.optLong("contentUpdatedAt", c.getLong(13)) ?: c.getLong(13))
                    .append(",\"enabled\":").append(c.getInt(16) == 1)
                    .append(",\"readingEnabled\":").append(c.getInt(18) == 1)
                    .append(",\"reviewEligible\":").append(extra?.optBoolean("readingEligible", true) ?: true)
                    .append(",\"state\":").append(if (fsrs != null) fsrs.toString() else "{}")
                if (extra != null) {
                    for (k in listOf("readingOrigin", "readingPendingGrade", "readingPoints", "anchor", "sourceId", "systemPosition")) {
                        if (extra.has(k) && !extra.isNull(k)) cardsSb.append(',').append(q(k)).append(':').append(jsonVal(extra.get(k)))
                    }
                }
                if (extra != null && extra.has("holdSource") && !extra.isNull("holdSource")) {
                    cardsSb.append(",\"retentionSource\":").append(jsonVal(extra.get("holdSource")))
                }
                cardsSb.append(",\"tags\":").append(tagsByNid[nid]?.append(']')?.toString() ?: "[]")
                cardsSb.append(",\"content\":").append(q(content))
                    .append(",\"answer\":").append(q(answer)).append('}')
            }
        }
        cardsSb.append(']')
        return cardsSb.toString()
    }

    private fun buildEdges(sql: SQLiteDatabase): String {
        val relSb = StringBuilder("[")
        val preSb = StringBuilder("[")
        var rFirst = true; var pFirst = true
        sql.rawQuery(
            """
            SELECT s.id, d.id, e.kind, e.extra_json
            FROM main.scale_node_edges e
            JOIN main.scale_nodes s ON s.nid = e.src_nid
            JOIN main.scale_nodes d ON d.nid = e.dst_nid
            ORDER BY e.src_nid, e.dst_nid, e.kind
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val src = c.getString(0); val dst = c.getString(1)
                val kind = c.getString(2) ?: "related"
                val ex = runCatching { JSONObject(c.getString(3) ?: "{}") }.getOrNull() ?: JSONObject()
                if (kind == "prerequisite") {
                    if (!pFirst) preSb.append(',')
                    pFirst = false
                    preSb.append("{\"prerequisiteId\":").append(q(src)).append(",\"dependentId\":").append(q(dst))
                    for (f in listOf("prerequisiteAnchor", "dependentAnchor", "mode")) {
                        if (ex.has(f) && !ex.isNull(f)) preSb.append(',').append(q(f)).append(':').append(jsonVal(ex.get(f)))
                    }
                    preSb.append('}')
                } else {
                    if (!rFirst) relSb.append(',')
                    rFirst = false
                    relSb.append("{\"parentId\":").append(q(src)).append(",\"childId\":").append(q(dst))
                        .append(",\"kind\":").append(q(ex.optString("kind", "related").ifBlank { "related" }))
                    for (f in listOf("relatedRole", "sourceId", "anchor")) {
                        if (ex.has(f) && !ex.isNull(f)) relSb.append(',').append(q(f)).append(':').append(jsonVal(ex.get(f)))
                        else if (f == "anchor" && ex.has("sourceId") && !ex.isNull("sourceId")) relSb.append(",\"anchor\":null")
                    }
                    relSb.append('}')
                }
            }
        }
        relSb.append(']'); preSb.append(']')
        return relSb.toString() + "\u0000" + preSb.toString()
    }

    private fun buildLogs(sql: SQLiteDatabase): String {
        val logsSb = StringBuilder("[")
        sql.rawQuery(
            "SELECT event_id,node_id,reviewed_at,rating,undone_at,before_stage,before_state,details FROM hist.hist_review_log ORDER BY seq",
            null,
        ).use { c ->
            var first = true
            while (c.moveToNext()) {
                if (!first) logsSb.append(',')
                first = false
                val beforeRaw = if (c.isNull(6)) null else c.getString(6)
                val detailsRaw = if (c.isNull(7)) null else c.getString(7)
                if (detailsRaw?.contains("\"anki\"") == true) {
                    val log = ReviewMetrics.snapshot(beforeRaw, detailsRaw, if (c.isNull(5)) null else c.getInt(5))
                        .put("eventId", c.getString(0)).put("nodeId", c.getString(1))
                        .put("reviewedAt", c.getLong(2)).put("rating", c.getInt(3))
                        .put("undoneAt", if (c.isNull(4)) JSONObject.NULL else c.getLong(4))
                    logsSb.append(log.toString())
                    continue
                }
                val dayLearning = if (beforeRaw != null && beforeRaw.contains("\"dayLearning\":1")) 1 else 0
                val stateFromBefore = jsonNum(beforeRaw, "state")
                val beforeStage = stateFromBefore?.toIntOrNull() ?: if (c.isNull(5)) 0 else c.getInt(5)
                val ivl = jsonNum(beforeRaw, "finalIntervalDays") ?: jsonNum(beforeRaw, "scheduledDays")
                val dur = jsonNum(detailsRaw, "durationMs")
                logsSb.append("{\"eventId\":").append(q(c.getString(0)))
                    .append(",\"nodeId\":").append(q(c.getString(1)))
                    .append(",\"reviewedAt\":").append(c.getLong(2))
                    .append(",\"rating\":").append(c.getInt(3))
                    .append(",\"undoneAt\":").append(if (c.isNull(4)) "null" else c.getLong(4).toString())
                    .append(",\"beforeStage\":").append(beforeStage)
                    .append(",\"beforeDayLearning\":").append(dayLearning)
                    .append(",\"lastInterval\":").append(ivl ?: "0")
                if (ReviewMetrics.shortRepeat(detailsRaw)) logsSb.append(",\"shortTermRepeat\":true")
                if (ivl != null) logsSb.append(",\"ivl\":").append(ivl)
                if (dur != null) logsSb.append(",\"dur\":").append(dur)
                logsSb.append('}')
            }
        }
        logsSb.append(']')
        return logsSb.toString()
    }

    fun attachReadingHistory(sql: SQLiteDatabase, logs: org.json.JSONArray): Boolean {
        val byId = (0 until logs.length()).map { logs.getJSONObject(it) }.associateBy { it.getString("eventId") }
        check(byId.size == logs.length())
        var changed = false
        buildReadingLogs(sql) { id, payload ->
            val row = checkNotNull(byId[id])
            if (!row.has("todo") && (payload.has("beforeState") || payload.has("afterState"))) {
                for (key in listOf("beforeState", "afterState")) row.put(key, payload.get(key) as String)
                changed = true
            }
        }
        return changed
    }

    private fun buildReadingLogs(sql: SQLiteDatabase, inspect: ((String, JSONObject) -> Unit)? = null): String {
        val rlSb = StringBuilder("[")
        sql.rawQuery(
            "SELECT event_id,node_id,reviewed_at,action,payload_json,undone_at FROM hist.hist_reading_log ORDER BY seq",
            null,
        ).use { c ->
            var first = true
            while (c.moveToNext()) {
                if (!first) rlSb.append(',')
                first = false
                rlSb.append("{\"eventId\":").append(q(c.getString(0)))
                    .append(",\"nodeId\":").append(q(c.getString(1)))
                    .append(",\"reviewedAt\":").append(c.getLong(2))
                    .append(",\"action\":").append(q(c.getString(3)))
                    .append(",\"undoneAt\":").append(if (c.isNull(5)) "null" else c.getLong(5).toString())
                val payloadRaw = c.getString(4)
                if (inspect != null && payloadRaw != null) inspect(c.getString(0), JSONObject(payloadRaw))
                if (payloadRaw != null && payloadRaw.contains("\"todo\"")) {
                    val todo = runCatching { JSONObject(payloadRaw).opt("todo") }.getOrNull()
                    if (todo != null && todo !== JSONObject.NULL) rlSb.append(",\"todo\":").append(todo.toString())
                }
                rlSb.append('}')
            }
        }
        rlSb.append(']')
        return rlSb.toString()
    }

    private fun readMeta(sql: SQLiteDatabase, key: String): String? =
        sql.rawQuery("SELECT value FROM main.scale_meta WHERE key=? LIMIT 1", arrayOf(key)).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }

    private fun writeMeta(sql: SQLiteDatabase, key: String, value: String) {
        sql.execSQL("INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES(?,?)", arrayOf<Any>(key, value))
    }

    /** 关系表与 library_snapshot 刚对齐时登记当前写入计数器，避免下次冷启动同步重复导出整库。 */
    fun markClean(sql: SQLiteDatabase, snapshot: String) {
        val seq = readCounters(sql)
        val countersReady = (seq["wr_triggers"]?.toIntOrNull() ?: 0) >= 12 && seq.containsKey("fp_review_log")
        if (!countersReady) return
        val seqSig = seq.entries.joinToString("|") { it.key + "=" + it.value }
        val sig = seqSig + "#" + snapshot.length + ":" + snapshot.hashCode()
        runCatching { writeMeta(sql, "last_export_sig", sig) }
        fullCache = Triple(sql.path, seqSig, snapshot)
    }

    /**
     * 以整库快照 JSON 为骨架、用关系表最新数据替换容器/卡片/关系/先修/历史数组：
     * 让统计、卡片信息、关联树以及快照级结构操作看到手机端最新的排程与历史。
     * 纯字符串拼接 + 顶层数组替换，避免 15 MB 快照整树解析/序列化。
     * 段落按写入计数器增量重建：未改动的表复用上次结果，重复导出只剩替换扫描。
     */
    fun export(db: Db, maxCards: Int = Int.MAX_VALUE): String? {
        val sql = db.writableDatabase
        ScaleSchema.ensureAttached(sql)
        val info = ScaleStore.info(db)
        if (info.optLong("cardCount", 0L) > maxCards) return null
        val seq = readCounters(sql)
        val path = sql.path
        // 只有触发器齐全、日志指纹也拿到时才启用缓存，否则宁可每次重建，避免读到陈旧结果。
        val countersReady = (seq["wr_triggers"]?.toIntOrNull() ?: 0) >= 12 && seq.containsKey("fp_review_log")
        val seqSig = seq.entries.joinToString("|") { it.key + "=" + it.value }
        if (countersReady) {
            fullCache?.let { if (it.first == path && it.second == seqSig) return it.third }
        }
        val raw = db.getKv("library_snapshot") ?: return null
        val signature = seqSig + "#" + raw.length + ":" + raw.hashCode()
        if (countersReady) {
            val savedSig = runCatching { readMeta(sql, "last_export_sig") }.getOrNull()
            if (savedSig == signature) {
                fullCache = Triple(path, seqSig, raw)
                return raw
            }
        }
        val hit = cache?.takeIf { it.path == path }?.entries ?: emptyMap()
        val fresh = HashMap<String, Pair<String, String>>()

        // 每段只依赖自己那几张表的写入计数；未变的段落直接复用上次结果。
        fun cached(name: String, vararg deps: String, build: () -> String): String {
            if (!countersReady) return build()
            val key = deps.joinToString(",") { "$it=${seq[it] ?: ""}" }
            val old = hit[name]
            if (old != null && old.first == key) return old.second
            val json = build()
            fresh[name] = key to json
            return json
        }

        val containersJson = cached("containers", "wr_containers") { buildContainers(sql) }
        val (foldersJson, restContainers) = containersJson.split("\u0000", limit = 2).let { it[0] to it[1] }
        val (decksJson, systemJson) = restContainers.split("\u0000", limit = 2).let { it[0] to it[1] }
        val edgesJson = cached("edges", "wr_edges", "wr_nodes") { buildEdges(sql) }
        val (relJson, preJson) = edgesJson.split("\u0000", limit = 2).let { it[0] to it[1] }
        val cardsJson = cached("cards", "wr_nodes", "wr_tags") { buildCards(sql) }
        val logsJson = cached("logs", "fp_review_log") { buildLogs(sql) }
        val readingLogsJson = cached("readingLogs", "fp_reading_log") { buildReadingLogs(sql) }

        // 顶层数组替换（从后往前替换避免偏移）
        val replacements = listOf(
            "folders" to foldersJson,
            "decks" to decksJson,
            "systemFolders" to systemJson,
            "cards" to cardsJson,
            "relations" to relJson,
            "prerequisites" to preJson,
            "logs" to logsJson,
            "readingLogs" to readingLogsJson,
        )
        // 快照库的旧历史可能还没有迁入 hist，空关系表不能抹掉这些记录。
        val active = replacements.filterNot { (key, value) ->
            (key == "logs" || key == "readingLogs") && value == "[]" && raw.contains("\"" + key + "\"")
        }
        // 找出各顶层键的位置并按位置倒序替换
        val spans = ArrayList<Triple<Int, Int, String>>()
        for ((key, json) in active) {
            val marker = "\"$key\":["
            val idx = raw.indexOf(marker)
            if (idx < 0) continue
            val start = idx + key.length + 3
            // 字符串感知扫描匹配 ']'
            var depth = 0; var inStr = false; var esc = false; var i = start
            while (i < raw.length) {
                val ch = raw[i]
                if (inStr) {
                    if (esc) esc = false else if (ch == '\\') esc = true else if (ch == '"') inStr = false
                } else when (ch) {
                    '"' -> inStr = true
                    '[' -> depth++
                    ']' -> { depth--; if (depth == 0) break }
                }
                i++
            }
            if (i < raw.length) spans.add(Triple(start, i + 1, json))
        }
        spans.sortByDescending { it.first }
        val sb = StringBuilder(raw)
        for ((start, end, json) in spans) sb.replace(start, end, json)
        // 旧版骨架可能缺数组或带空格，不能把关系库变更静默丢掉。
        if (spans.size != active.size) {
            val root = JSONObject(raw)
            for ((key, json) in active) root.put(key, org.json.JSONArray(json))
            return root.toString()
        }
        if (countersReady) {
            cache = Cache(path, hit + fresh)
            val result = sb.toString()
            val resultSig = seqSig + "#" + result.length + ":" + result.hashCode()
            runCatching { writeMeta(sql, "last_export_sig", resultSig) }
            fullCache = Triple(path, seqSig, result)
            return result
        }
        return sb.toString()
    }
}
