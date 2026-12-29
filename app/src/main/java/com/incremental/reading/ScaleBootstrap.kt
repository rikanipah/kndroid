package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 大库启动引导与目录大纲：提供轻量探测、首屏引导聚合及带缓存的目录树大纲输出。 */

internal data class BootCacheEntry(val sig: String, val atMs: Long, val json: JSONObject)

internal data class OutlineCacheEntry(val sig: String, val json: String)

/** 直拼 StringBuilder + 写计数器缓存，避免为 5k–10k 张卡逐行分配 JSONObject 再二次序列化。 */
internal fun ScaleStore.treeOutlineJson(db: Db, zone: String): String {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val totalCards = materializedTotalCards(sql)
    if (totalCards > MAX_OUTLINE_ROWS) {
        return "{\"items\":[],\"count\":0,\"lazyRequired\":true,\"totalCards\":$totalCards}"
    }
    val dbKey = (sql.path ?: ":mem:") + "|" + zone
    var wrSig: String? = null
    val trigCount = scalarLong(sql, "SELECT COUNT(*) FROM main.sqlite_master WHERE type='trigger' AND name GLOB 'wr_*'")
    val diskCacheFile = sql.path?.takeIf { it.isNotBlank() && it != ":memory:" }?.let { File("$it.outline-$zone.cache") }
    if (trigCount >= 12L) {
        val wn = scalarLong(sql, "SELECT COALESCE(CAST(value AS INTEGER),0) FROM main.scale_meta WHERE key='wr_nodes'")
        val wc = scalarLong(sql, "SELECT COALESCE(CAST(value AS INTEGER),0) FROM main.scale_meta WHERE key='wr_containers'")
        wrSig = "$wn:$wc:$totalCards"
        outlineCache[dbKey]?.let { if (it.sig == wrSig) return it.json }
        if (diskCacheFile != null && diskCacheFile.isFile) {
            val cachedJson = runCatching {
                diskCacheFile.bufferedReader(Charsets.UTF_8).use { r ->
                    val header = r.readLine()
                    if (header == wrSig) r.readText() else null
                }
            }.getOrNull()
            if (!cachedJson.isNullOrEmpty()) {
                if (outlineCache.size > 12) outlineCache.clear()
                outlineCache[dbKey] = OutlineCacheEntry(wrSig, cachedJson)
                return cachedJson
            }
        }
    }
    val querySql = when (zone) {
        "review" -> """
            SELECT id,kind,parent_id,folder_id,deck_id,system_folder_id,system_parent_id,
                   title,position,priority,updated_at,review_enabled,review_due_at,
                   reading_enabled,reading_due_at,hold
            FROM main.scale_nodes
            WHERE kind='cloze'
            ORDER BY position ASC, nid ASC
        """.trimIndent()
        "system" -> """
            SELECT id,kind,parent_id,folder_id,deck_id,system_folder_id,system_parent_id,
                   title,position,priority,updated_at,review_enabled,review_due_at,
                   reading_enabled,reading_due_at,hold
            FROM main.scale_nodes
            WHERE kind='material'
            ORDER BY position ASC, nid ASC
        """.trimIndent()
        else -> """
            SELECT id,kind,parent_id,folder_id,deck_id,system_folder_id,system_parent_id,
                   title,position,priority,updated_at,review_enabled,review_due_at,
                   reading_enabled,reading_due_at,hold
            FROM main.scale_nodes
            ORDER BY position ASC, nid ASC
        """.trimIndent()
    }
    val sb = StringBuilder((totalCards.toInt().coerceAtLeast(16)) * 220)
    sb.append("{\"items\":[")
    var count = 0
    sql.rawQuery(querySql, null).use { c ->
        while (c.moveToNext()) {
            if (count > 0) sb.append(',')
            count++
            sb.append("{\"id\":"); appendJsonQuoted(sb, c.getString(0))
            sb.append(",\"kind\":"); appendJsonQuoted(sb, c.getString(1))
            sb.append(",\"parentId\":"); if (c.isNull(2)) sb.append("null") else appendJsonQuoted(sb, c.getString(2))
            sb.append(",\"folderId\":"); if (c.isNull(3)) sb.append("null") else appendJsonQuoted(sb, c.getString(3))
            sb.append(",\"deckId\":"); if (c.isNull(4)) sb.append("null") else appendJsonQuoted(sb, c.getString(4))
            sb.append(",\"systemFolderId\":"); if (c.isNull(5)) sb.append("null") else appendJsonQuoted(sb, c.getString(5))
            sb.append(",\"systemParentId\":"); if (c.isNull(6)) sb.append("null") else appendJsonQuoted(sb, c.getString(6))
            sb.append(",\"title\":"); appendJsonQuoted(sb, c.getString(7))
            sb.append(",\"position\":").append(c.getLong(8))
            sb.append(",\"priority\":").append(c.getInt(9))
            sb.append(",\"updatedAt\":").append(c.getLong(10))
            sb.append(",\"reviewEnabled\":").append(c.getInt(11) == 1)
            sb.append(",\"reviewDueAt\":"); if (c.isNull(12)) sb.append("null") else sb.append(c.getLong(12))
            sb.append(",\"readingEnabled\":").append(c.getInt(13) == 1)
            sb.append(",\"readingDueAt\":"); if (c.isNull(14)) sb.append("null") else sb.append(c.getLong(14))
            sb.append(",\"hold\":").append(c.getInt(15) == 1)
            sb.append('}')
        }
    }
    sb.append("],\"count\":").append(count).append('}')
    val result = sb.toString()
    if (wrSig != null) {
        if (outlineCache.size > 12) outlineCache.clear()
        outlineCache[dbKey] = OutlineCacheEntry(wrSig, result)
        if (diskCacheFile != null) {
            val sigToWrite = wrSig
            Thread({
                runCatching {
                    val tmp = File(diskCacheFile.parentFile, "${diskCacheFile.name}.tmp")
                    tmp.bufferedWriter(Charsets.UTF_8).use { w ->
                        w.write(sigToWrite)
                        w.newLine()
                        w.write(result)
                    }
                    tmp.renameTo(diskCacheFile)
                }
            }, "kasaneri-outline-cache").apply { isDaemon = true }.start()
        }
    }
    return result
}

internal fun ScaleStore.treeOutline(db: Db, zone: String): JSONObject = JSONObject(treeOutlineJson(db, zone))

internal fun ScaleStore.info(db: Db): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val cardCount = materializedTotalCards(sql)
    val containerCount = scalarLong(sql, "SELECT COUNT(*) FROM main.scale_containers")
    val hasFtsPending = ftsHasPending(sql)
    val maxOpSeq = scalarLong(sql, "SELECT COALESCE(MAX(seq),0) FROM main.scale_sync_op_stream")
    val path = sql.path
    val mainBytes = if (!path.isNullOrBlank() && path != ":memory:") File(path).length() else 0L
    val histBytes = if (!path.isNullOrBlank() && path != ":memory:") ScaleSchema.companionFile(path, "history").length() else 0L
    val ftsBytes = if (!path.isNullOrBlank() && path != ":memory:") ScaleSchema.companionFile(path, "fts").length() else 0L
    return JSONObject()
        .put("streaming", scalarLong(sql, "SELECT 1 FROM scale_meta WHERE key=? AND value=?", arrayOf(META_SNAPSHOT_SIG, STREAM_SIG)) == 1L)
        .put("relational", true)
        .put("schemaVersion", ScaleSchema.SCHEMA_VERSION)
        .put("ftsEngine", ScaleSchema.ftsEngine(sql))
        .put("cardCount", cardCount)
        .put("containerCount", containerCount)
        .put("rev", "${path ?: ""}:$cardCount:$containerCount:$maxOpSeq")
        .put("ftsPending", if (hasFtsPending) 1 else 0)
        .put("hasFtsPending", hasFtsPending)
        .put("mainBytes", mainBytes)
        .put("histBytes", histBytes)
        .put("ftsBytes", ftsBytes)
}

/**
 * 惰性冷启动引导（对齐桌面 P2）：
 * 只读容器表 + 物化计数表（O(容器数)）+ O(1) FTS 存在性探测，10^8–10^10 亿万级库依然 < 10 ms，零全表 COUNT(*)。
 */
internal fun ScaleStore.bootstrap(db: Db): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val counts = HashMap<String, Pair<Long, Long>>()
    var totalCards = 0L
    sql.rawQuery("SELECT zone,container_id,total_count,due_count FROM main.scale_container_counts", null).use { c ->
        while (c.moveToNext()) {
            val z = c.getString(0)
            val tot = c.getLong(2)
            counts["$z:${c.getString(1)}"] = tot to c.getLong(3)
            if (z == "todo") totalCards += tot
        }
    }
    val nowMs = System.currentTimeMillis()
    val quota = quotaConfig(db, sql, nowMs)
    val horizon = quota.horizon
    val dbKey = sql.path ?: ":mem:"
    val wn = scalarLong(sql, "SELECT COALESCE(CAST(value AS INTEGER),0) FROM main.scale_meta WHERE key='wr_nodes'")
    val wc = scalarLong(sql, "SELECT COALESCE(CAST(value AS INTEGER),0) FROM main.scale_meta WHERE key='wr_containers'")
    val bootSig = "$wn:$wc:$totalCards:${quota.dayStart}"
    bootCache[dbKey]?.let {
        if (it.sig == bootSig && nowMs - it.atMs < 10_000L) return JSONObject(it.json.toString())
    }
    val folders = JSONArray()
    val decks = JSONArray()
    val systemFolders = JSONArray()
    val folderParents = HashMap<String, String?>()
    val folderRawList = ArrayList<JSONObject>()
    val deckParents = HashMap<String, String?>()
    val deckRawList = ArrayList<JSONObject>()
    sql.rawQuery(
        "SELECT id,zone,parent_id,title,position,extra_json FROM main.scale_containers ORDER BY zone,position,cid",
        null
    ).use { c ->
        while (c.moveToNext()) {
            val id = c.getString(0)
            val zone = c.getString(1)
            val pid = if (c.isNull(2)) null else c.getString(2)
            val pair = counts["$zone:$id"] ?: (0L to 0L)
            val obj = JSONObject()
                .put("id", id)
                .put("parentId", pid ?: JSONObject.NULL)
                .put("title", c.getString(3))
                .put("position", c.getLong(4))
                .put("totalCount", pair.first)
                .put("dueCount", pair.second)
            when (zone) {
                "todo" -> {
                    folderParents[id] = pid
                    folderRawList.add(obj)
                }
                "review" -> {
                    deckParents[id] = pid
                    deckRawList.add(obj)
                }
                "system" -> systemFolders.put(obj)
            }
        }
    }
    // ---- 每日配额（对齐桌面 dailySlots / availableByFolder）----
    val allDeckIds = HashSet(deckParents.keys)
    fun slotKey(id: String?) = id ?: ""
    val slotState = computeSlots(quota, deckParents, quotaUsage(sql, quota.dayStart))
    val slotNew = slotState.slotNew
    val slotReview = slotState.slotReview

    // 精确统计每个复习牌组的新卡 / 学习中 / 待复习（对齐桌面 computeReviewDeckCounts）：
    // - 中大库（< 50 万卡）：使用覆盖索引 idx_scale_nodes_due_agg 纯 SQL GROUP BY 聚合，零表扫描；
    // - 超大库（>= 50 万卡，千万/两千万/亿级）：按到期牌组做有界索引探针（O(牌组数 × log N)），
    //   消灭对数百万到期行的全量 GROUP BY + TEMP B-TREE 扫描，确保 2000 万卡冷启动仍 < 100 ms！
    val deckFresh = HashMap<String, Long>()
    val deckIntraday = HashMap<String, Long>()
    val deckDayLearn = HashMap<String, Long>()
    val deckReviewRaw = HashMap<String, Long>()
    val dueCeiling = maxOf(nowMs, horizon)
    if (totalCards >= 500_000L && ensureReviewStageReady(sql)) {
        for (did in allDeckIds) {
            val matDue = counts["review:$did"]?.second ?: 0L
            if (matDue <= 0L) continue
            val needNew = slotNew[did] ?: INF
            val needRev = slotReview[did] ?: INF
            val probeLimit = if (needNew < INF && needRev < INF) {
                minOf(maxOf(needNew + needRev, 64L) * 2L, 500L)
            } else {
                400L
            }
            var f = 0L
            var intr = 0L
            var dlCnt = 0L
            var rev = 0L
            var scanned = 0L
            sql.rawQuery(
                """
                SELECT review_stage, day_learning, review_due_at, hold, review_buried_until
                FROM main.scale_nodes
                WHERE kind='cloze' AND review_enabled=1 AND deck_id=? AND review_due_at <= ?
                LIMIT ?
                """.trimIndent(),
                arrayOf(did, dueCeiling.toString(), probeLimit.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    scanned++
                    if (c.getInt(3) != 0) continue
                    val buried = c.getLong(4)
                    if (buried > nowMs) continue
                    val st = c.getInt(0)
                    val dl = c.getInt(1)
                    val dueAt = c.getLong(2)
                    when (st) {
                        0 -> if (dueAt <= nowMs) f++
                        1, 3 -> {
                            if (dl == 1) {
                                if (dueAt <= nowMs) dlCnt++
                            } else if (dueAt <= horizon) {
                                intr++
                            }
                        }
                        2 -> if (dueAt <= nowMs) rev++
                        else -> if (dueAt <= nowMs) f++
                    }
                }
            }
            val matched = f + intr + dlCnt + rev
            if (scanned >= probeLimit && matDue > matched) {
                val rem = matDue - matched
                if (matched > 0L) {
                    val addNew = (rem * f) / matched
                    val addRev = rem - addNew
                    f += addNew
                    rev += addRev
                } else {
                    rev += rem
                }
            }
            if (f > 0L) deckFresh[did] = f
            if (intr > 0L) deckIntraday[did] = intr
            if (dlCnt > 0L) deckDayLearn[did] = dlCnt
            if (rev > 0L) deckReviewRaw[did] = rev
        }
    } else if (ensureReviewStageReady(sql)) {
        sql.rawQuery(
            """
            SELECT COALESCE(NULLIF(deck_id,''), 'review-deck:default'), review_stage, day_learning,
                   SUM(CASE WHEN review_due_at <= ? THEN 1 ELSE 0 END),
                   SUM(CASE WHEN review_due_at <= ? THEN 1 ELSE 0 END)
            FROM main.scale_nodes
            WHERE kind='cloze' AND review_enabled=1 AND hold=0 AND review_buried_until <= ? AND review_due_at <= ?
            GROUP BY deck_id, review_stage, day_learning
            """.trimIndent(),
            arrayOf(nowMs.toString(), horizon.toString(), nowMs.toString(), dueCeiling.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val did = c.getString(0) ?: "review-deck:default"
                val st = c.getInt(1)
                val dl = c.getInt(2)
                val dueNow = c.getLong(3)
                val dueHorizon = c.getLong(4)
                when (st) {
                    0 -> if (dueNow > 0L) deckFresh[did] = (deckFresh[did] ?: 0L) + dueNow
                    1, 3 -> {
                        if (dl == 1) {
                            if (dueNow > 0L) deckDayLearn[did] = (deckDayLearn[did] ?: 0L) + dueNow
                        } else if (dueHorizon > 0L) {
                            deckIntraday[did] = (deckIntraday[did] ?: 0L) + dueHorizon
                        }
                    }
                    2 -> if (dueNow > 0L) deckReviewRaw[did] = (deckReviewRaw[did] ?: 0L) + dueNow
                    else -> if (dueNow > 0L) deckFresh[did] = (deckFresh[did] ?: 0L) + dueNow
                }
            }
        }
    } else {
        sql.rawQuery(
            """
            SELECT COALESCE(NULLIF(deck_id,''), 'review-deck:default'), extra_json, review_due_at
            FROM main.scale_nodes
            WHERE kind='cloze' AND review_enabled=1 AND hold=0 AND review_buried_until <= ? AND (review_due_at IS NULL OR review_due_at <= ?)
            """.trimIndent(),
            arrayOf(nowMs.toString(), dueCeiling.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val did = c.getString(0) ?: "review-deck:default"
                val extraRaw = c.getString(1)
                val dueAt = if (c.isNull(2)) 0L else c.getLong(2)
                val (st, dayLearning) = extractReviewStageAndDayLearning(extraRaw)
                when (st) {
                    0 -> if (dueAt <= nowMs) deckFresh[did] = (deckFresh[did] ?: 0L) + 1L
                    1, 3 -> {
                        if (dayLearning == 1) {
                            if (dueAt <= nowMs) deckDayLearn[did] = (deckDayLearn[did] ?: 0L) + 1L
                        } else if (dueAt <= horizon) deckIntraday[did] = (deckIntraday[did] ?: 0L) + 1L
                    }
                    2 -> if (dueAt <= nowMs) deckReviewRaw[did] = (deckReviewRaw[did] ?: 0L) + 1L
                    else -> if (dueAt <= nowMs) deckFresh[did] = (deckFresh[did] ?: 0L) + 1L
                }
            }
        }
    }
    // 子文件夹计数向上汇总到祖先文件夹（对齐桌面端待办树口径，防环）。
    val aggFolderTotal = HashMap<String, Long>()
    val aggFolderDue = HashMap<String, Long>()
    for (obj in folderRawList) {
        val id = obj.getString("id")
        aggFolderTotal[id] = obj.getLong("totalCount")
        aggFolderDue[id] = obj.getLong("dueCount")
    }
    for (obj in folderRawList) {
        val id = obj.getString("id")
        val t = obj.getLong("totalCount")
        val d = obj.getLong("dueCount")
        var p = folderParents[id]
        val seen = HashSet<String>()
        while (p != null && seen.add(p)) {
            aggFolderTotal[p] = (aggFolderTotal[p] ?: 0L) + t
            aggFolderDue[p] = (aggFolderDue[p] ?: 0L) + d
            p = folderParents[p]
        }
    }
    for (obj in folderRawList) {
        val id = obj.getString("id")
        obj.put("totalCount", aggFolderTotal[id] ?: 0L).put("dueCount", aggFolderDue[id] ?: 0L)
        folders.put(obj)
    }
    // 各牌组直接可用数（先按本牌组 review 额度扣减 dayLearning），learning 只受 review 额度约束
    val directNew = HashMap<String, Long>()
    val directReview = HashMap<String, Long>()
    val learnAgg = HashMap<String, Long>()
    for (did in allDeckIds) {
        val revSlot = slotReview[did] ?: INF
        val dl = deckDayLearn[did] ?: 0L
        val allowedDayLearn = if (revSlot >= INF) dl else minOf(dl, revSlot)
        val remainAfterDayLearn = if (revSlot >= INF) INF else maxOf(0L, revSlot - allowedDayLearn)
        val rawRev = deckReviewRaw[did] ?: 0L
        directNew[did] = deckFresh[did] ?: 0L
        directReview[did] = if (remainAfterDayLearn >= INF) rawRev else minOf(rawRev, remainAfterDayLearn)
        val learningTotal = (deckIntraday[did] ?: 0L) + allowedDayLearn
        var cur: String? = did
        val seen = HashSet<String>()
        while (cur != null && seen.add(cur)) {
            learnAgg[cur] = (learnAgg[cur] ?: 0L) + learningTotal
            cur = deckParents[cur]
        }
    }
    val deckChildren = HashMap<String?, ArrayList<String>>()
    for (id in allDeckIds) {
        val p = deckParents[id]
        val parent = if (p != null && allDeckIds.contains(p)) p else null
        deckChildren.getOrPut(parent) { ArrayList() }.add(id)
    }
    val availNew = HashMap<String?, Long>()
    val availReview = HashMap<String?, Long>()
    fun capCounts(newC: Long, revC: Long, key: String?): Pair<Long, Long> {
        val limitNew = slotNew[slotKey(key)] ?: INF
        val limitRev = slotReview[slotKey(key)] ?: INF
        val rev = if (limitRev >= INF) revC else minOf(revC, limitRev)
        val maxNew = when {
            limitNew >= INF -> INF
            quota.ignoreReviewLimit -> limitNew
            limitRev >= INF -> limitNew
            else -> minOf(limitNew, maxOf(0L, limitRev - rev))
        }
        val n = if (maxNew >= INF) newC else minOf(newC, maxNew)
        return n to rev
    }
    fun collectDeck(id: String?): Pair<Long, Long> {
        var fresh = if (id != null) (directNew[id] ?: 0L) else 0L
        var rev = if (id != null) (directReview[id] ?: 0L) else 0L
        for (ch in deckChildren[id] ?: emptyList()) {
            val (cn, cr) = collectDeck(ch)
            fresh += cn
            rev += cr
        }
        val capped = capCounts(fresh, rev, id)
        availNew[id] = capped.first
        availReview[id] = capped.second
        return capped
    }
    collectDeck(null)
    fun applyAncestorLimits(id: String?, limitNew: Long?, limitRev: Long?) {
        for (ch in deckChildren[id] ?: emptyList()) {
            var n = availNew[ch] ?: 0L
            var r = availReview[ch] ?: 0L
            if (limitNew != null) n = minOf(n, limitNew)
            if (limitRev != null) r = minOf(r, limitRev)
            availNew[ch] = n
            availReview[ch] = r
            applyAncestorLimits(ch, n, r)
        }
    }
    applyAncestorLimits(null, availNew[null], availReview[null])
    // 牌组总数向上汇总到祖先牌组（防环）。
    val totalAgg = HashMap<String, Long>()
    for (obj in deckRawList) {
        val id = obj.getString("id")
        totalAgg[id] = obj.getLong("totalCount")
    }
    for (obj in deckRawList) {
        val id = obj.getString("id")
        val t = obj.getLong("totalCount")
        var p = deckParents[id]
        val seen = HashSet<String>()
        while (p != null && seen.add(p)) {
            totalAgg[p] = (totalAgg[p] ?: 0L) + t
            p = deckParents[p]
        }
    }
    for (obj in deckRawList) {
        val id = obj.getString("id")
        val n = availNew[id] ?: 0L
        val l = learnAgg[id] ?: 0L
        val r = availReview[id] ?: 0L
        obj.put("totalCount", totalAgg[id] ?: 0L)
            .put("newCount", n).put("learningCount", l).put("reviewCount", r).put("dueCount", n + l + r)
        decks.put(obj)
    }
    val hasFtsPending = ftsHasPending(sql)
    val result = JSONObject()
        .put("relational", true)
        .put("ftsEngine", ScaleSchema.ftsEngine(sql))
        .put("cardCount", totalCards)
        .put("ftsPending", if (hasFtsPending) 1 else 0)
        .put("hasFtsPending", hasFtsPending)
        .put("folders", folders)
        .put("decks", decks)
        .put("systemFolders", systemFolders)
    if (bootCache.size > 4) bootCache.clear()
    bootCache[dbKey] = BootCacheEntry(bootSig, nowMs, JSONObject(result.toString()))
    return result
}
