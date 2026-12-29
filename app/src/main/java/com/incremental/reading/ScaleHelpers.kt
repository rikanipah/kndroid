package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** 大库通用辅助函数：字段解析、复习阶段提取、FSRS 数学辅助、FTS 增量泵与 SQL 绑定。 */

/**
 * 从快照卡 / 导入卡对象构建 `scale_nodes.extra_json`：
 * 必须保留 FSRS 排程（`fsrsState`，快照里字段名为 `state`）与 `stage`，
 * 否则复习树计数会全部退化成「新卡」。
 */
internal fun ScaleStore.cardExtraJson(card: JSONObject): String {
    val extra = JSONObject()
    // 先合并调用方显式提供的扩展字段（字符串或对象两种形态都兼容）
    val rawExtraObj = card.optJSONObject("extraJson")
        ?: card.optString("extraJson", "").takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
    if (rawExtraObj != null) {
        val keys = rawExtraObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            extra.put(k, rawExtraObj.opt(k))
        }
    }
    val fsrs = card.optJSONObject("fsrsState") ?: card.optJSONObject("state")
    if (fsrs != null && fsrs.length() > 0) extra.put("fsrsState", fsrs)
    val stageVal: Int? = when {
        card.has("stage") && !card.isNull("stage") -> parseStageCode(card.opt("stage")?.toString()?.trim()?.lowercase())
        fsrs != null && fsrs.has("state") && !fsrs.isNull("state") -> parseStageCode(fsrs.opt("state")?.toString()?.trim()?.lowercase())
        else -> null
    }
    if (stageVal != null) extra.put("stage", stageVal)
    // 保留快照中关系表没有独立列的排程/阅读/阅读点/引用锚点字段，避免重建或导出时丢失
    for (k in listOf("readingIntervalMs", "readingReps", "readingLastAt", "readingOrigin", "readingPendingGrade", "readingEligible", "readingPoints", "anchor", "sourceId", "systemPosition", "readingPosition", "contentUpdatedAt")) {
        if (card.has(k) && !card.isNull(k)) extra.put(k, card.get(k))
    }
    if (card.has("retentionSource") && !card.isNull("retentionSource")) extra.put("holdSource", card.get("retentionSource"))
    return if (extra.length() == 0) "{}" else extra.toString()
}

/** 从整库 JSON 字符串中按顶层键 O(1) 扫描提取子对象，避免为读设置反复解析 15 MB 快照。 */
internal fun ScaleStore.extractJsonObject(raw: String, key: String): JSONObject? {
    val marker = "\"$key\":"
    val idx = raw.indexOf(marker)
    if (idx < 0) return null
    var j = idx + marker.length
    while (j < raw.length && raw[j].isWhitespace()) j++
    if (j >= raw.length || raw[j] != '{') return null
    val start = j
    var depth = 0
    var inStr = false
    var esc = false
    var i = start
    while (i < raw.length) {
        val ch = raw[i]
        if (inStr) {
            if (esc) esc = false
            else if (ch == '\\') esc = true
            else if (ch == '"') inStr = false
        } else when (ch) {
            '"' -> inStr = true
            '{' -> depth++
            '}' -> {
                depth--
                if (depth == 0) return runCatching { JSONObject(raw.substring(start, i + 1)) }.getOrNull()
            }
        }
        i++
    }
    return null
}

/**
 * 轻量全量树大纲查询：仅对 <= 10,000 卡的中小库返回全量精简大纲；
 * 超过 10,000 卡直至数亿级（10^8+）强制返回 lazyRequired=true，改由按容器 Keyset 分页流式展开，杜绝 JNI/WebView OOM。
 */
/** 从 compact JSON 字符串中零分配提取标量字段值（自动跳过对象/数组值，如外层 "state":{...}）。 */
internal fun ScaleStore.fastJsonScalar(raw: String, keyToken: String): String? {
    var from = 0
    val len = raw.length
    while (true) {
        val idx = raw.indexOf(keyToken, from)
        if (idx < 0) return null
        var p = idx + keyToken.length
        while (p < len && raw[p] <= ' ') p++
        if (p >= len) return null
        val first = raw[p]
        if (first == '{' || first == '[') {
            from = p + 1
            continue
        }
        if (first == '"') {
            val end = raw.indexOf('"', p + 1)
            if (end < 0) return null
            return raw.substring(p + 1, end).trim().lowercase()
        }
        var end = p
        while (end < len && raw[end] != ',' && raw[end] != '}' && raw[end] != ']' && raw[end] > ' ') end++
        val token = raw.substring(p, end).trim().lowercase()
        if (token == "null") return null
        return token
    }
}

internal fun ScaleStore.parseStageCode(raw: String?): Int = when (raw) {
    "1", "learning" -> 1
    "2", "review" -> 2
    "3", "relearning" -> 3
    else -> 0
}

internal fun ScaleStore.extractReviewStageAndDayLearning(extraRaw: String?): Pair<Int, Int> {
    if (extraRaw.isNullOrBlank() || extraRaw == "{}") return 0 to 0
    val st = parseStageCode(fastJsonScalar(extraRaw, "\"state\":") ?: fastJsonScalar(extraRaw, "\"stage\":"))
    val dl = fastJsonScalar(extraRaw, "\"dayLearning\":")
    return st to (if (dl == "1" || dl == "true") 1 else 0)
}

internal fun ScaleStore.ensureReviewStageReady(sql: SQLiteDatabase): Boolean {
    if (scalarLong(sql, "SELECT 1 FROM main.scale_meta WHERE key='review_stage_ready' AND value='1' LIMIT 1") == 1L) {
        return true
    }
    return runCatching {
        sql.beginTransaction()
        try {
            val uStmt = sql.compileStatement("UPDATE main.scale_nodes SET review_stage=?, day_learning=? WHERE nid=?")
            uStmt.use { s ->
                sql.rawQuery("SELECT nid, extra_json FROM main.scale_nodes WHERE kind='cloze' AND extra_json <> '{}'", null).use { c ->
                    while (c.moveToNext()) {
                        val (st, dl) = extractReviewStageAndDayLearning(if (c.isNull(1)) null else c.getString(1))
                        if (st != 0 || dl != 0) {
                            s.clearBindings()
                            s.bindLong(1, st.toLong())
                            s.bindLong(2, dl.toLong())
                            s.bindLong(3, c.getLong(0))
                            s.executeUpdateDelete()
                        }
                    }
                }
            }
            sql.execSQL("INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES('review_stage_ready','1')")
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
        }
        true
    }.getOrDefault(false)
}

internal fun ScaleStore.appendJsonQuoted(sb: StringBuilder, s: String) {
    sb.append('"')
    var start = 0
    val len = s.length
    for (i in 0 until len) {
        val ch = s[i]
        val esc = when (ch) {
            '"' -> "\\\""
            '\\' -> "\\\\"
            '\b' -> "\\b"
            '\u000C' -> "\\f"
            '\n' -> "\\n"
            '\r' -> "\\r"
            '\t' -> "\\t"
            else -> if (ch.code < 0x20) String.format("\\u%04x", ch.code) else null
        }
        if (esc != null) {
            if (i > start) sb.append(s, start, i)
            sb.append(esc)
            start = i + 1
        }
    }
    if (start < len) sb.append(s, start, len)
    sb.append('"')
}

/** O(1) 检查是否存在待索引 FTS 项（绝不执行全表 COUNT(*) 扫描 10^8 行 fts_unindexed）。 */
internal fun ScaleStore.ftsHasPending(sql: SQLiteDatabase): Boolean =
    sql.rawQuery("SELECT 1 FROM fts.fts_unindexed LIMIT 1", null).use { it.moveToFirst() }

/** O(1) 物化总卡数（读 scale_container_counts 汇总，10^8–10^10 行下 < 0.1 ms，绝不执行全表 COUNT(*)）。 */
internal fun ScaleStore.materializedTotalCards(sql: SQLiteDatabase): Long =
    scalarLong(sql, "SELECT COALESCE(SUM(total_count),0) FROM main.scale_container_counts WHERE zone='todo'")

internal fun ScaleStore.readOversizeTextColumn(sql: SQLiteDatabase, nid: Long, column: String): String {
    val totalChars = sql.compileStatement("SELECT length($column) FROM main.scale_nodes WHERE nid=?").use {
        it.bindLong(1, nid)
        it.simpleQueryForLong().toInt()
    }
    if (totalChars <= 0) return ""
    val sb = StringBuilder(totalChars)
    val chunkChars = 262144
    val stmt = sql.compileStatement("SELECT substr($column, ?, ?) FROM main.scale_nodes WHERE nid=?")
    stmt.use { s ->
        var pos = 1
        while (pos <= totalChars) {
            s.bindLong(1, pos.toLong())
            s.bindLong(2, chunkChars.toLong())
            s.bindLong(3, nid)
            sb.append(s.simpleQueryForString() ?: "")
            pos += chunkChars
        }
    }
    return sb.toString()
}

internal fun ScaleStore.extraLastReviewMs(extraRaw: String?): Long {
    if (extraRaw.isNullOrBlank() || extraRaw == "{}") return 0L
    val obj = runCatching { JSONObject(extraRaw) }.getOrNull() ?: return 0L
    val fsrs = obj.optJSONObject("fsrsState") ?: obj.optJSONObject("state") ?: obj
    return isoMs(fsrs.optString("lastReviewAt", ""))
}

internal fun ScaleStore.isoMs(raw: String?): Long {
    if (raw.isNullOrBlank()) return 0L
    val len = raw.length
    if (len >= 20 && raw[4] == '-' && raw[7] == '-' && (raw[10] == 'T' || raw[10] == 't') &&
        raw[13] == ':' && raw[16] == ':' && (raw[len - 1] == 'Z' || raw[len - 1] == 'z')
    ) {
        fun d2(i: Int): Int {
            val a = raw[i].code - 48
            val b = raw[i + 1].code - 48
            return if (a in 0..9 && b in 0..9) a * 10 + b else -1
        }
        val yHi = d2(0); val yLo = d2(2)
        val mo = d2(5); val da = d2(8)
        val hh = d2(11); val mm = d2(14); val ss = d2(17)
        if (yHi >= 0 && yLo >= 0 && mo in 1..12 && da in 1..31 && hh in 0..23 && mm in 0..59 && ss in 0..59) {
            var ms = 0
            var ok = true
            if (len > 20) {
                if (raw[19] != '.') ok = false
                else {
                    var mult = 100
                    for (k in 20 until len - 1) {
                        val dg = raw[k].code - 48
                        if (dg !in 0..9) { ok = false; break }
                        if (mult > 0) { ms += dg * mult; mult /= 10 }
                    }
                }
            }
            if (ok) {
                var y = yHi * 100 + yLo
                val m = if (mo <= 2) { y -= 1; mo + 9 } else mo - 3
                val era = y / 400
                val yoe = y - era * 400
                val doy = (153 * m + 2) / 5 + da - 1
                val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
                val epochDays = era * 146097L + doe - 719468L
                return ((epochDays * 86_400L + hh * 3_600L + mm * 60L + ss) * 1000L) + ms
            }
        }
    }
    raw.toLongOrNull()?.let { return it }
    return runCatching { java.time.Instant.parse(raw.uppercase()).toEpochMilli() }.getOrNull() ?: 0L
}

internal fun ScaleStore.utcDaysBetween(fromMs: Long, toMs: Long): Long {
    val a = Math.floorDiv(fromMs, 86_400_000L)
    val b = Math.floorDiv(toMs, 86_400_000L)
    return b - a
}

internal fun ScaleStore.fsrsRetrievability(stability: Double, elapsedDays: Double, w20: Double): Double {
    if (stability <= 0.0) return 0.0
    val decay = -w20
    val factor = Math.exp(Math.log(0.9) / decay) - 1.0
    return Math.pow(1.0 + elapsedDays / stability * factor, decay)
}

internal fun ScaleStore.stableHash(value: String, dayIndex: Int): Int {
    var h = -2128831035 xor dayIndex
    for (ch in value) {
        h = h xor ch.code
        h *= 16777619
    }
    return h
}

internal fun <T> ScaleStore.interleaveIds(review: List<T>, fresh: List<T>): List<T> {
    if (fresh.isEmpty()) return review
    if (review.isEmpty()) return fresh
    val result = ArrayList<T>(review.size + fresh.size)
    val ratio = (review.size + 1).toDouble() / (fresh.size + 1).toDouble()
    var i = 0
    var j = 0
    while (i < review.size || j < fresh.size) {
        if (j >= fresh.size) { result.add(review[i++]); continue }
        if (i >= review.size) { result.add(fresh[j++]); continue }
        if ((j + 1) * ratio < i + 1) result.add(fresh[j++]) else result.add(review[i++])
    }
    return result
}

internal fun ScaleStore.stageOfExtra(extraRaw: String?): Int {
    if (extraRaw.isNullOrBlank() || extraRaw == "{}") return 0
    val obj = runCatching { JSONObject(extraRaw) }.getOrNull() ?: return 0
    val fsrs = obj.optJSONObject("fsrsState") ?: obj.optJSONObject("state")
    return if (obj.has("stage") && !obj.isNull("stage")) obj.optInt("stage", 0)
    else (fsrs?.optInt("state", 0) ?: 0)
}

// =========================================================================
// 阶段 E4：FSRS-6 优化参数（冷库流式游标抽样 + 分批事务改参重排，严守零 FSRS-7）
// =========================================================================

internal fun ScaleStore.ftsPumpInternal(sql: SQLiteDatabase, limit: Int, onlyUrgent: Boolean = false): Int {
    val engine = ScaleSchema.ftsEngine(sql)
    if (engine == "like") {
        sql.execSQL("DELETE FROM fts.fts_unindexed")
        return 0
    }
    data class Row(val nid: Long, val title: String?, val content: String?, val answer: String?)
    val rows = ArrayList<Row>()
    val filterSql = if (onlyUrgent) "WHERE u.reason <> 'bulk'" else ""
    sql.rawQuery(
        """
        SELECT u.nid, n.title,
               CASE WHEN length(CAST(n.content AS BLOB)) > 524288 THEN substr(n.content, 1, 262144) ELSE n.content END,
               CASE WHEN length(CAST(n.answer AS BLOB)) > 524288 THEN substr(n.answer, 1, 262144) ELSE n.answer END
        FROM fts.fts_unindexed u
        LEFT JOIN main.scale_nodes n ON n.nid = u.nid
        $filterSql
        ORDER BY u.queued_at ASC, u.nid ASC
        LIMIT ?
        """.trimIndent(),
        arrayOf(limit.toString())
    ).use { c ->
        while (c.moveToNext()) {
            rows.add(
                Row(
                    c.getLong(0),
                    if (c.isNull(1)) null else c.getString(1),
                    if (c.isNull(2)) null else c.getString(2),
                    if (c.isNull(3)) null else c.getString(3)
                )
            )
        }
    }
    if (rows.isEmpty()) return 0
    sql.beginTransaction()
    try {
        val delFts = sql.compileStatement("DELETE FROM fts.nodes_fts WHERE rowid=?")
        val insFts = sql.compileStatement("INSERT INTO fts.nodes_fts(rowid,title,content,answer) VALUES(?,?,?,?)")
        val delQueue = sql.compileStatement("DELETE FROM fts.fts_unindexed WHERE nid=?")
        delFts.use { df ->
            insFts.use { inf ->
                delQueue.use { dq ->
                    for (row in rows) {
                        df.bindLong(1, row.nid)
                        df.executeUpdateDelete()
                        if (row.title != null) {
                            inf.bindLong(1, row.nid)
                            inf.bindString(2, row.title)
                            inf.bindString(3, row.content ?: "")
                            inf.bindString(4, row.answer ?: "")
                            inf.executeInsert()
                        }
                        dq.bindLong(1, row.nid)
                        dq.executeUpdateDelete()
                    }
                }
            }
        }
        sql.setTransactionSuccessful()
    } finally {
        sql.endTransaction()
    }
    return rows.size
}

internal fun ScaleStore.deleteFtsRow(sql: SQLiteDatabase, nid: Long) {
    if (ScaleSchema.ftsEngine(sql) == "like") return
    sql.execSQL("DELETE FROM fts.nodes_fts WHERE rowid=?", arrayOf(nid))
}

internal fun ScaleStore.upsertFtsRow(sql: SQLiteDatabase, nid: Long, title: String, content: String, answer: String) {
    if (ScaleSchema.ftsEngine(sql) == "like") return
    sql.execSQL("DELETE FROM fts.nodes_fts WHERE rowid=?", arrayOf(nid))
    sql.execSQL(
        "INSERT INTO fts.nodes_fts(rowid,title,content,answer) VALUES(?,?,?,?)",
        arrayOf<Any>(nid, title, content, answer)
    )
}

internal fun ScaleStore.escapeFtsQuery(raw: String): String {
    val safe = raw.replace("\"", "\"\"")
    return "\"$safe\""
}

internal fun ScaleStore.scalarLong(sql: SQLiteDatabase, query: String, args: Array<String>? = null): Long =
    sql.rawQuery(query, args).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

internal fun ScaleStore.bindNullableString(stmt: android.database.sqlite.SQLiteStatement, idx: Int, obj: JSONObject, key: String) {
    if (obj.isNull(key)) stmt.bindNull(idx) else stmt.bindString(idx, obj.getString(key))
}
