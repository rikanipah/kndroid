package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 待办与复习队列头取数：严格对齐桌面七级排序、子树范围、配额继承、本地学习日与先修动态锁/拓扑序。 */

internal fun ScaleStore.todoQueueHead(db: Db, folderId: String?, limit: Int = 50): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val now = System.currentTimeMillis()
    val safeLimit = limit.coerceIn(1, 200)
    val cfg = quotaConfig(db, sql, now)
    val nextDay = offsetStudyDayStartMs(now, cfg.dayStartHour, 1)
    // 每日待办配额（对齐桌面 readingPerDay）：仅统计当日推送评价去重数，排除树上主动评价与置尾
    val effectiveLimit: Int = if (cfg.readingPerDay == null) {
        safeLimit
    } else {
        var used = 0L
        sql.rawQuery(
            """
            SELECT COUNT(DISTINCT node_id) FROM hist.hist_reading_log
            WHERE reviewed_at>=? AND reviewed_at<? AND undone_at IS NULL AND action<>'soon'
              AND (payload_json IS NULL OR payload_json NOT LIKE '%"source":"tree"%')
            """.trimIndent(),
            arrayOf(cfg.dayStart.toString(), nextDay.toString()),
        ).use { c -> if (c.moveToFirst()) used = c.getLong(0) }
        val remain = (cfg.readingPerDay - used).coerceAtLeast(0L)
        if (remain <= 0L) return JSONObject().put("items", JSONArray()).put("count", 0)
        minOf(safeLimit.toLong(), remain).toInt()
    }
    val scopeFolders = if (!folderId.isNullOrBlank() && folderId != "__all__") {
        ScaleSearchCompiler.subtreeContainerIds(sql, "todo", folderId)
    } else null
    val folderFilter = if (scopeFolders != null) {
        " AND folder_id IN (${scopeFolders.joinToString(",") { "?" }})"
    } else ""
    val bucketSql =
        """
        SELECT nid,id,kind,folder_id,title,priority,reading_due_at,updated_at,extra_json,created_at,review_stage
        FROM main.scale_nodes
        WHERE reading_enabled=1 AND hold=0 AND (kind<>'cloze' OR review_enabled=0)$folderFilter
          AND priority=? AND reading_due_at<=? AND reading_buried_until<=?
        AND kind<>'folder'
        """.trimIndent()

    data class TodoCand(
        val nid: Long, val id: String, val kind: String, val folderId: String?, val title: String,
        val priority: Int, val readingDueAt: Long, val updatedAt: Long,
        val kindRank: Int, val late: Long, val days: Long, val state: Int, val lastReadRank: Int, val created: Long,
    )
    // 同一优先度内到期时间不能决定名次。完整扫描，堆顶始终是已入选的最差项。
    val order = compareByDescending<TodoCand> { it.priority }
        .thenBy { it.kindRank }
        .thenComparator { a, b ->
            try {
                Math.multiplyExact(b.late, a.days).compareTo(Math.multiplyExact(a.late, b.days))
            } catch (_: ArithmeticException) {
                (b.late.toBigInteger() * a.days.toBigInteger()).compareTo(a.late.toBigInteger() * b.days.toBigInteger())
            }
        }
        .thenBy { it.state }
        .thenBy { it.days }
        .thenBy { it.lastReadRank }
        .thenBy { it.created }
        .thenBy { it.id }
    val cands = java.util.PriorityQueue(effectiveLimit, order.reversed())
    val lateness = HashMap<Long, Long>()
    fun lateDays(due: Long): Long {
        if (due >= cfg.dayStart) return 0L
        lateness[due]?.let { return it }
        val days = maxOf(0L, studyDayDiff(due, now, cfg.dayStartHour))
        if (lateness.size < 1024) lateness[due] = days
        return days
    }
    for (prio in 10 downTo 0) {
        if (cands.size >= effectiveLimit) break
        val qArgs = ArrayList<String>()
        if (scopeFolders != null) qArgs.addAll(scopeFolders)
        qArgs.add(prio.toString())
        qArgs.add(now.toString())
        qArgs.add(now.toString())
        sql.rawQuery(bucketSql, qArgs.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(1)
                val kind = c.getString(2) ?: "topic"
                val dueAt = if (c.isNull(6)) 0L else c.getLong(6)
                val extraRaw = if (c.isNull(8)) null else c.getString(8)
                val hasExtra = !extraRaw.isNullOrBlank() && extraRaw != "{}"
                val extraObj = if (hasExtra) runCatching { JSONObject(extraRaw) }.getOrNull() else null
                if (extraObj?.optBoolean("readingEligible", true) == false || extraObj?.optInt("readingEligible", 1) == 0) continue
                val originObj = extraObj?.optJSONObject("readingOrigin")
                val paused = c.getInt(10) > 0 || hasExtra && (extractReviewStageAndDayLearning(extraRaw).first > 0 || originObj?.optBoolean("paused", false) == true)
                val kindRank = if (kind == "cloze") (if (paused) 0 else 1) else if (kind == "material") 2 else 3
                val reps = extraObj?.optLong("readingReps", 0L) ?: 0L
                val intervalMs = extraObj?.optLong("readingIntervalMs", 0L) ?: 0L
                val sortBase = originObj?.optInt("sort", cfg.newCardSortBaseDays)?.coerceAtLeast(1) ?: cfg.newCardSortBaseDays
                var lastAction = if (reps > 0L) extraObj?.optString("readingLastAction", "")?.ifBlank { null } else null
                val adjCycle = extraObj?.optJSONObject("todoAdjustment")?.optJSONObject("cycle")
                var logDue: Long? = null
                val lastAt = extraObj?.optLong("readingLastAt", 0L) ?: 0L
                if (reps > 0L && lastAction == null && lastAt > 0L) {
                    sql.rawQuery(
                        "SELECT action, payload_json FROM hist.hist_reading_log WHERE nid=? AND reviewed_at=? AND undone_at IS NULL ORDER BY seq DESC LIMIT 1",
                        arrayOf(c.getLong(0).toString(), lastAt.toString()),
                    ).use { log ->
                        if (log.moveToFirst()) {
                            lastAction = log.getString(0)
                            logDue = runCatching { JSONObject(log.getString(1)).optJSONObject("todo")?.optJSONObject("result")?.getLong("due") }.getOrNull()
                        }
                    }
                }
                val algDue = when {
                    reps > 0L && adjCycle != null && adjCycle.optLong("due", 0L) > 0L -> adjCycle.optLong("due")
                    reps > 0L && (extraObj?.optLong("readingAlgorithmDue", 0L) ?: 0L) > 0L -> extraObj!!.optLong("readingAlgorithmDue")
                    else -> logDue ?: dueAt
                }
                val normal = lastAction == "read" || lastAction == "later"
                val days = if (normal) {
                    if (intervalMs > 0L) Math.max(1L, Math.round(intervalMs / 86_400_000.0)) else 1L
                } else {
                    sortBase.toLong()
                }
                val late = lateDays(algDue)
                val stateRank = when {
                    normal -> 2
                    else -> 1
                }
                val lastReadRank = if (lastAction == "read") 1 else 0
                val createdRaw = if (c.isNull(9)) null else c.getString(9)
                val created = createdRaw?.toLongOrNull() ?: isoMs(createdRaw)
                val candidate = TodoCand(
                    nid = c.getLong(0), id = id, kind = kind,
                    folderId = if (c.isNull(3)) null else c.getString(3), title = c.getString(4),
                    priority = c.getInt(5), readingDueAt = dueAt, updatedAt = c.getLong(7),
                    kindRank = kindRank, late = late, days = days, state = stateRank,
                    lastReadRank = lastReadRank, created = created,
                )
                if (cands.size < effectiveLimit) cands.add(candidate)
                else if (order.compare(candidate, cands.peek()) < 0) {
                    cands.poll()
                    cands.add(candidate)
                }
            }
        }
    }
    val items = JSONArray()
    for (cand in cands.sortedWith(order)) {
        items.put(
            JSONObject()
                .put("nid", cand.nid)
                .put("id", cand.id)
                .put("kind", cand.kind)
                .put("folderId", cand.folderId ?: JSONObject.NULL)
                .put("title", cand.title)
                .put("priority", cand.priority)
                .put("readingDueAt", cand.readingDueAt)
                .put("updatedAt", cand.updatedAt),
        )
    }
    return JSONObject().put("items", items).put("count", items.length())
}

internal data class QueueCand(
    val nid: Long, val id: String, val deckId: String, val title: String,
    val priority: Int, val dueAt: Long, val stage: Int, val dayLearning: Int,
    val retrievability: Double, val difficulty: Double, val lastReviewAt: Long,
    val scheduledDays: Int, val finalIntervalDays: Int, val algorithmDays: Int, val algorithmDueAt: Long,
    val reps: Int, val learningStep: Int, val createdAt: Long, val prereqLocked: Boolean,
)

/**
 * 复习队头（对齐桌面 buildQueue / orderCandidates 的配额、先修动态锁、同日先子后父拓扑与本地学习日口径）。
 */
internal fun ScaleStore.reviewQueueHead(db: Db, deckId: String?, limit: Int = 50): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val now = System.currentTimeMillis()
    val safeLimit = limit.coerceIn(1, 200)
    val cfg = quotaConfig(db, sql, now)
    val deckParents = loadDeckParents(sql)
    val deckTitles = loadDeckTitles(sql)
    val slotState = computeSlots(cfg, deckParents, quotaUsage(sql, cfg.dayStart))
    val slotN = HashMap(slotState.slotNew)
    val slotR = HashMap(slotState.slotReview)
    val horizon = cfg.horizon
    val scopeDecks = if (!deckId.isNullOrBlank() && deckId != "__all__") {
        ScaleSearchCompiler.subtreeContainerIds(sql, "review", deckId)
    } else null
    val args = ArrayList<String>()
    val where = StringBuilder("n.kind='cloze' AND n.review_enabled=1 AND n.hold=0")
    if (scopeDecks != null) {
        where.append(" AND n.deck_id IN (${scopeDecks.joinToString(",") { "?" }})")
        args.addAll(scopeDecks)
    }
    where.append(" AND n.review_buried_until<=? AND n.review_due_at<=?")
    args.add(now.toString())
    args.add(horizon.toString())
    val stageColReady = ensureReviewStageReady(sql)
    val graph = computePrereqGraph(sql, cfg, deckParents, now)
    val w20Cache = HashMap<String, Double>()
    val urgentLearning = ArrayList<QueueCand>()
    val learnAhead = ArrayList<QueueCand>()
    val interday = ArrayList<QueueCand>()
    val reviews = ArrayList<QueueCand>()
    val fresh = ArrayList<QueueCand>()
    val chainCache = HashMap<String, List<String>>()
    fun chainKeys(deck: String): List<String> = chainCache.getOrPut(deck) {
        val out = ArrayList<String>()
        if (scopeDecks == null) out.add("")
        var cur: String? = deck
        val seen = HashSet<String>()
        while (cur != null && seen.add(cur)) { out.add(cur); cur = deckParents[cur] }
        if (out.isEmpty()) out.add("")
        out
    }
    fun consumeReview(deck: String): Boolean {
        val keys = chainKeys(deck)
        for (k in keys) if ((slotR[k] ?: INF) <= 0) return false
        for (k in keys) {
            val r = slotR[k] ?: INF
            if (r < INF) slotR[k] = r - 1
            if (!cfg.ignoreReviewLimit) {
                val n = slotN[k] ?: INF
                val nr = slotR[k] ?: INF
                if (nr < INF) slotN[k] = minOf(n, nr)
            }
        }
        return true
    }
    fun consumeNew(deck: String): Boolean {
        val keys = chainKeys(deck)
        for (k in keys) {
            if ((slotN[k] ?: INF) <= 0) return false
            if (!cfg.ignoreReviewLimit && (slotR[k] ?: INF) <= 0) return false
        }
        for (k in keys) {
            val n = slotN[k] ?: INF
            if (n < INF) slotN[k] = n - 1
            if (!cfg.ignoreReviewLimit) {
                val r = slotR[k] ?: INF
                if (r < INF) slotR[k] = r - 1
            }
        }
        return true
    }
    val needEase = cfg.reviewOrder == "ease" || cfg.reviewOrder == "easeDesc"
    val needIntervals = cfg.reviewOrder == "intervals" || cfg.reviewOrder == "intervalsDesc" || cfg.reviewOrder == "relative"
    val needCreated = cfg.reviewOrder == "added" || cfg.reviewOrder == "addedDesc" ||
        cfg.newCardGatherOrder == "lowest" || cfg.newCardGatherOrder == "highest"
    val present = HashSet<Long>()
    // 先过滤锁、范围、配额，再按各阶段已接纳的卡数截窗。
    fun collect(stages: Set<Int>?, cap: Int, missing: List<Long>? = null) {
        val filter = when {
            missing != null -> "AND n.nid IN (${missing.joinToString(",")})"
            stageColReady && stages != null -> "AND n.review_stage IN (${stages.joinToString(",")})"
            else -> ""
        }
        var taken = 0
        sql.rawQuery(
            """
            SELECT n.nid,n.id,COALESCE(NULLIF(n.deck_id,''),'review-deck:default'),n.title,n.priority,n.review_due_at,
                   n.extra_json,n.created_at,n.review_stage,n.day_learning
            FROM main.scale_nodes n
            WHERE $where $filter
            ORDER BY n.review_due_at ASC, n.nid ASC
            """.trimIndent(),
            args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                val nid = c.getLong(0)
                if (nid in graph.blockedNids || nid in present) continue
                val dueAt = if (c.isNull(5)) 0L else c.getLong(5)
                val extraRaw = if (c.isNull(6)) null else c.getString(6)
                val hasExtra = !extraRaw.isNullOrBlank() && extraRaw != "{}"
                val (stage, dayLearning) = if (stageColReady) c.getInt(8) to c.getInt(9)
                else if (hasExtra) extractReviewStageAndDayLearning(extraRaw) else 0 to 0
                if (stage == 0 || stage == 2 || dayLearning == 1) { if (dueAt > now) continue } else if (dueAt > horizon) continue
                if (stages != null && stage !in stages) continue
                val deck = c.getString(2) ?: "review-deck:default"
                if (stage == 0 && !consumeNew(deck)) continue
                if ((stage == 2 || (stage != 0 && dayLearning == 1)) && !consumeReview(deck)) continue
                val parseReviewFields = hasExtra && stage == 2
                val stability = if (parseReviewFields) fastJsonScalar(extraRaw!!, "\"stability\":")?.toDoubleOrNull() ?: 0.0 else 0.0
                val lastReviewAt = if (parseReviewFields) isoMs(fastJsonScalar(extraRaw!!, "\"lastReviewAt\":")) else 0L
                val retrievability = when {
                    stage == 0 -> 1.0
                    stage == 1 || stage == 3 -> -1.0
                    stability > 0.0 && lastReviewAt > 0L -> {
                        val w20 = w20Cache.getOrPut(deck) { resolveW20(cfg, deckParents, deck) }
                        val elapsed = maxOf(0L, studyDayDiff(lastReviewAt, now, cfg.dayStartHour)).toDouble()
                        fsrsRetrievability(stability, elapsed, w20)
                    }
                    else -> 0.0
                }
                val needLearnFields = hasExtra && (stage == 1 || stage == 3)
                val cand = QueueCand(
                    nid = nid, id = c.getString(1), deckId = deck, title = c.getString(3),
                    priority = c.getInt(4), dueAt = dueAt, stage = stage, dayLearning = dayLearning,
                    retrievability = retrievability,
                    difficulty = if (parseReviewFields && needEase) fastJsonScalar(extraRaw!!, "\"difficulty\":")?.toDoubleOrNull() ?: 0.0 else 0.0,
                    lastReviewAt = lastReviewAt,
                    scheduledDays = if (parseReviewFields && needIntervals) fastJsonScalar(extraRaw!!, "\"scheduledDays\":")?.toIntOrNull() ?: 0 else 0,
                    finalIntervalDays = if (parseReviewFields && needIntervals) fastJsonScalar(extraRaw!!, "\"finalIntervalDays\":")?.toIntOrNull() ?: 0 else 0,
                    algorithmDays = if (parseReviewFields && needIntervals) fastJsonScalar(extraRaw!!, "\"algorithmRoundedDays\":")?.toIntOrNull() ?: 0 else 0,
                    algorithmDueAt = if (parseReviewFields && needIntervals) isoMs(fastJsonScalar(extraRaw!!, "\"algorithmDueAt\":")) else 0L,
                    reps = if (needLearnFields) fastJsonScalar(extraRaw!!, "\"reps\":")?.toIntOrNull() ?: 0 else 0,
                    learningStep = if (needLearnFields) fastJsonScalar(extraRaw!!, "\"learningStep\":")?.toIntOrNull() ?: 0 else 0,
                    createdAt = if (needCreated && !c.isNull(7)) isoMs(c.getString(7)) else 0L,
                    prereqLocked = false,
                )
                when {
                    stage == 0 -> fresh.add(cand)
                    stage == 2 -> reviews.add(cand)
                    dayLearning == 1 -> interday.add(cand)
                    dueAt <= now -> urgentLearning.add(cand)
                    else -> learnAhead.add(cand)
                }
                present.add(nid)
                if (++taken >= cap) break
            }
        }
    }
    collect(setOf(1, 3), 500)
    collect(setOf(2), if (cfg.reviewOrder in setOf("due", "dueThenDeck")) 500 else 2000)
    collect(setOf(0), 500)
    if (graph.childrenByParent.isNotEmpty()) {
        val missing = linkedSetOf<Long>()
        val walk = ArrayDeque(present)
        while (walk.isNotEmpty()) {
            for (child in graph.childrenByParent[walk.removeLast()].orEmpty()) {
                if (child !in present && missing.add(child)) walk.addLast(child)
            }
        }
        for (chunk in missing.chunked(400)) collect(null, Int.MAX_VALUE, chunk)
    }
    val needDisperseRank = interday.isNotEmpty() || (fresh.isNotEmpty() && cfg.newCardGatherOrder !in setOf("deck", "deckThenRandom", "lowest", "highest", "random") && cfg.newOrder != "random")
    val rank: Map<Long, Int> = if (needDisperseRank) {
        val candidates = urgentLearning + interday + learnAhead + reviews + fresh
        val ordered = if (cfg.disperse) dispersedReviewOrder(candidates, deckParents)
            else candidates.sortedWith(compareBy({ it.retrievability }, { it.id }))
        ordered.withIndex().associate { it.value.nid to it.index }
    } else emptyMap()
    if (interday.size > 1) interday.sortBy { rank[it.nid] }

    val dayIndex = (studyDate(now, cfg.dayStartHour).toEpochDay() - 18262L).toInt()
    val hashCache = HashMap<String, Int>()
    fun hsh(id: String) = hashCache.getOrPut(id) { stableHash(id, dayIndex) xor Int.MIN_VALUE }
    val pathCache = HashMap<String, String>()
    fun pathOf(deck: String): String = pathCache.getOrPut(deck) {
        val parts = ArrayList<String>()
        var cur: String? = deck
        val seen = HashSet<String>()
        while (cur != null && seen.add(cur)) {
            deckTitles[cur]?.let { parts.add(0, it) }
            cur = deckParents[cur]
        }
        parts.joinToString("/")
    }
    fun intervalOf(c: QueueCand): Long {
        if (c.finalIntervalDays > 0) return c.finalIntervalDays.toLong()
        if (c.scheduledDays > 0) return c.scheduledDays.toLong()
        val d = if (c.lastReviewAt > 0L) studyDayDiff(c.lastReviewAt, c.dueAt, cfg.dayStartHour) else 1L
        return if (d > 0) d else 1L
    }
    fun relativeOverdue(c: QueueCand): Double {
        if (c.algorithmDays > 0 && c.algorithmDueAt > 0L) {
            return maxOf(0L, studyDayDiff(c.algorithmDueAt, now, cfg.dayStartHour)).toDouble() / c.algorithmDays.toDouble()
        }
        val days = intervalOf(c).toDouble().coerceAtLeast(1.0)
        val elapsed = if (c.lastReviewAt > 0L) maxOf(0L, studyDayDiff(c.lastReviewAt, now, cfg.dayStartHour)).toDouble()
        else maxOf(0.0, studyDayDiff(c.dueAt, now, cfg.dayStartHour).toDouble() + days)
        return elapsed / days
    }
    val reviewCmp: Comparator<QueueCand> = when (cfg.reviewOrder) {
        "due" -> compareBy<QueueCand>({ it.dueAt }, { hsh(it.id) })
        "dueThenDeck" -> compareBy<QueueCand>({ it.dueAt }, { pathOf(it.deckId) }, { hsh(it.id) })
        "deckThenDue" -> compareBy<QueueCand>({ pathOf(it.deckId) }, { it.dueAt }, { hsh(it.id) })
        "intervals" -> compareBy<QueueCand>({ intervalOf(it) }, { hsh(it.id) })
        "intervalsDesc" -> compareByDescending<QueueCand> { intervalOf(it) }.thenBy { hsh(it.id) }
        "ease" -> compareByDescending<QueueCand> { it.difficulty }.thenBy { hsh(it.id) }
        "easeDesc" -> compareBy<QueueCand> { it.difficulty }.thenBy { hsh(it.id) }
        "retrievability" -> compareBy<QueueCand>({ it.retrievability }, { hsh(it.id) })
        "retrievabilityDesc" -> compareByDescending<QueueCand> { it.retrievability }.thenBy { hsh(it.id) }
        "added" -> compareBy<QueueCand>({ it.createdAt }, { hsh(it.id) })
        "addedDesc" -> compareByDescending<QueueCand> { it.createdAt }.thenBy { hsh(it.id) }
        "random" -> compareBy<QueueCand> { hsh(it.id) }
        "relative" -> compareByDescending<QueueCand> { relativeOverdue(it) }.thenBy { hsh(it.id) }
        else -> compareBy<QueueCand>({ it.retrievability }, { hsh(it.id) })
    }
    reviews.sortWith(reviewCmp)
    val freshCmp: Comparator<QueueCand> = when (cfg.newCardGatherOrder) {
        "deck" -> compareBy<QueueCand>({ pathOf(it.deckId) }, { it.id })
        "deckThenRandom" -> compareBy<QueueCand>({ pathOf(it.deckId) }, { hsh(it.id) })
        "lowest" -> compareBy<QueueCand>({ it.createdAt }, { it.id })
        "highest" -> compareByDescending<QueueCand> { it.createdAt }.thenBy { it.id }
        "random" -> compareBy<QueueCand> { hsh(it.id) }
        else -> if (cfg.newOrder == "random") compareBy<QueueCand> { hsh(it.id) }
        else compareBy<QueueCand> { rank[it.nid] }
    }
    fresh.sortWith(freshCmp)
    val learnCmp = compareBy<QueueCand>({ if (it.reps == 0) 1 else 0 }, { it.dueAt }, { it.learningStep }, { it.id })
    urgentLearning.sortWith(learnCmp)
    learnAhead.sortWith(learnCmp)

    val reviewGroup: List<QueueCand> = when (cfg.interdayLearningMix) {
        "before" -> interday + reviews
        "after" -> reviews + interday
        else -> interleaveIds(reviews, interday)
    }
    val dueNowOrdered: List<QueueCand> = when (cfg.newReviewOrder) {
        "newFirst" -> urgentLearning + fresh + reviewGroup
        "reviewFirst" -> urgentLearning + reviewGroup + fresh
        else -> urgentLearning + interleaveIds(reviewGroup, fresh)
    }
    // 同日必先出先修子卡、再出先修父卡（对齐桌面 prioritizePrerequisites）
    val combined: List<QueueCand> = graph.ordered(dueNowOrdered + learnAhead) { it.nid }
    val items = JSONArray()
    for (cand in combined.take(safeLimit)) {
        items.put(
            JSONObject()
                .put("nid", cand.nid)
                .put("id", cand.id)
                .put("deckId", cand.deckId)
                .put("title", cand.title)
                .put("priority", cand.priority)
                .put("reviewDueAt", cand.dueAt)
                .put("stage", cand.stage)
                .put("dayLearning", cand.dayLearning)
                .put("prereqLocked", false),
        )
    }
    val resolvedTitle = if (deckId.isNullOrBlank() || deckId == "__all__") "全部牌组" else deckTitles[deckId] ?: ""
    return JSONObject()
        .put("items", items)
        .put("count", items.length())
        .put("urgentCount", urgentLearning.size)
        .put("dueNowCount", dueNowOrdered.size)
        .put("deckTitle", resolvedTitle)
        .put(
            "counts",
            JSONObject()
                .put("new", fresh.size)
                .put("learning", urgentLearning.size + interday.size)
                .put("review", reviews.size),
        )
}

/** 先修子卡列表（对齐桌面 againDependents）：当前先修父卡的直接先修子卡中已评价过的启用检测卡。 */
internal fun ScaleStore.prereqDependents(db: Db, id: String?): JSONObject {
    val sql = db.writableDatabase
    ScaleSchema.ensureAttached(sql)
    ensureMigratedIfPresent(db, sql)
    val items = JSONArray()
    if (id.isNullOrBlank()) return JSONObject().put("items", items).put("count", 0)
    // scale_node_edges 约定：src_nid = 先修子卡（prerequisite），dst_nid = 先修父卡（dependent）
    sql.rawQuery(
        """
        SELECT child.id, child.title, child.revision, child.review_due_at, child.extra_json
        FROM main.scale_nodes parent
        JOIN main.scale_node_edges e ON e.dst_nid = parent.nid AND e.kind='prerequisite'
        JOIN main.scale_nodes child ON child.nid = e.src_nid
        WHERE parent.id=? AND child.kind='cloze' AND child.review_enabled=1 AND child.hold=0
        ORDER BY child.position ASC, child.id ASC
        LIMIT 50
        """.trimIndent(),
        arrayOf(id),
    ).use { c ->
        while (c.moveToNext()) {
            val extraRaw = if (c.isNull(4)) null else c.getString(4)
            val obj = if (extraRaw.isNullOrBlank() || extraRaw == "{}") null else runCatching { JSONObject(extraRaw) }.getOrNull()
            val fsrs = obj?.optJSONObject("fsrsState") ?: obj?.optJSONObject("state")
            if (fsrs == null || fsrs.optString("lastReviewAt", "").isBlank()) continue
            items.put(
                JSONObject()
                    .put("id", c.getString(0))
                    .put("title", c.getString(1) ?: "")
                    .put("revision", c.getInt(2))
                    .put("dueAt", if (c.isNull(3)) 0L else c.getLong(3)),
            )
        }
    }
    return JSONObject().put("items", items).put("count", items.length())
}
