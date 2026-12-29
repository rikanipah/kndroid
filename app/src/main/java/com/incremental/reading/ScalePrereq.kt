package com.incremental.reading

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/**
 * 大库关系型模式的手动先修依赖图适配层：
 * 达标判定、传递动态回锁与同日先子后父稳定拓扑排序统一委托共享 Rust 核心 `kn-domain::prerequisites`，
 * 本文件仅负责 SQLite 读写与直接先修父卡联动搁置落盘。
 */
internal data class PrereqGraph(
    val blockedNids: Set<Long>,
    val parentsByChild: Map<Long, Set<Long>>,
    val childrenByParent: Map<Long, Set<Long>>,
    val masteredNids: Set<Long>,
) {
    /** 稳定拓扑序：单次批量委托共享 Rust `prioritizePrerequisites`。 */
    fun <T> ordered(items: List<T>, nidOf: (T) -> Long): List<T> {
        if (items.size < 2 || parentsByChild.isEmpty()) return items
        val byKey = HashMap<String, T>(items.size * 2)
        val idsArr = JSONArray()
        val present = HashSet<Long>(items.size * 2)
        for (item in items) {
            val nid = nidOf(item)
            val key = nid.toString()
            present.add(nid)
            byKey[key] = item
            idsArr.put(key)
        }
        val edgesArr = JSONArray()
        for ((child, parents) in parentsByChild) {
            if (child !in present) continue
            val cKey = child.toString()
            for (parent in parents) {
                if (parent in present && parent != child) {
                    edgesArr.put(JSONObject().put("prerequisiteId", cKey).put("dependentId", parent.toString()))
                }
            }
        }
        if (edgesArr.length() == 0) return items
        val sortedIds = CoreNative.callDomain(
            "prioritizePrerequisites",
            JSONObject().put("ids", idsArr).put("edges", edgesArr),
        ) as? JSONArray ?: return items
        val out = ArrayList<T>(items.size)
        for (i in 0 until sortedIds.length()) {
            byKey[sortedIds.optString(i)]?.let { out.add(it) }
        }
        return if (out.size == items.size) out else items
    }
}

/** 固定 UTC 日切，负时间戳也向下取整。 */
internal fun ScaleStore.studyDayDiff(fromMs: Long, toMs: Long, dayStartHour: Int): Long {
    val shift = dayStartHour.coerceIn(0, 23) * 3_600_000L
    return Math.floorDiv(toMs - shift, 86_400_000L) - Math.floorDiv(fromMs - shift, 86_400_000L)
}

/** 按 UTC 学习日偏移。 */
internal fun ScaleStore.offsetStudyDayStartMs(now: Long, dayStartHour: Int, days: Int): Long =
    studyDate(now, dayStartHour).plusDays(days.toLong()).atTime(dayStartHour.coerceIn(0, 23), 0)
        .atZone(java.time.ZoneId.of("UTC")).toInstant().toEpochMilli()

internal fun ScaleStore.resolvePrereqDays(
    cfg: QuotaConfig,
    deckParents: Map<String, String?>,
    deckId: String?,
): Int {
    var cur = deckId
    val seen = HashSet<String>()
    while (cur != null && seen.add(cur)) {
        cfg.deckPrereqDays[cur]?.let { return it }
        cur = deckParents[cur]
    }
    return cfg.globalPrereqDays
}

/** 计算先修达标与动态回锁集合：收集端点后单次批量委托共享 Rust `computePrereqGraph`。 */
internal fun ScaleStore.computePrereqGraph(
    sql: SQLiteDatabase,
    cfg: QuotaConfig,
    deckParents: Map<String, String?>,
    now: Long,
): PrereqGraph {
    val parentsByChild = HashMap<Long, HashSet<Long>>()
    val childrenByParent = HashMap<Long, HashSet<Long>>()
    sql.rawQuery("SELECT src_nid, dst_nid FROM main.scale_node_edges WHERE kind='prerequisite'", null).use { c ->
        while (c.moveToNext()) {
            val child = c.getLong(0)
            val parent = c.getLong(1)
            if (child == parent) continue
            parentsByChild.getOrPut(child) { HashSet() }.add(parent)
            childrenByParent.getOrPut(parent) { HashSet() }.add(child)
        }
    }
    if (parentsByChild.isEmpty()) {
        return PrereqGraph(emptySet(), emptyMap(), emptyMap(), emptySet())
    }

    val allEndpoints = HashSet<Long>(parentsByChild.size + childrenByParent.size)
    allEndpoints.addAll(parentsByChild.keys)
    allEndpoints.addAll(childrenByParent.keys)
    val validCloze = HashSet<Long>()
    val cardsArr = JSONArray()
    val stageReady = ensureReviewStageReady(sql)

    for (chunk in allEndpoints.chunked(400)) {
        val list = chunk.joinToString(",")
        sql.rawQuery(
            """
            SELECT nid, kind, COALESCE(NULLIF(deck_id,''),'review-deck:default'),
                   review_enabled, review_due_at, review_buried_until, hold, review_stage, extra_json
            FROM main.scale_nodes
            WHERE nid IN ($list)
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val nid = c.getLong(0)
                if (c.getString(1) != "cloze") continue
                validCloze.add(nid)
                if (nid !in parentsByChild) continue
                val extraRaw = if (c.isNull(8)) null else c.getString(8)
                val hasExtra = !extraRaw.isNullOrBlank() && extraRaw != "{}"
                val stage = if (stageReady) c.getInt(7) else extractReviewStageAndDayLearning(extraRaw).first
                val lastReviewAt = if (hasExtra) isoMs(fastJsonScalar(extraRaw!!, "\"lastReviewAt\":")) else 0L
                val finalDays = if (hasExtra) fastJsonScalar(extraRaw!!, "\"finalIntervalDays\":")?.toDoubleOrNull() else null
                val scheduledDays = if (hasExtra) fastJsonScalar(extraRaw!!, "\"scheduledDays\":")?.toDoubleOrNull() else null
                val stateDueMs = if (hasExtra) isoMs(fastJsonScalar(extraRaw!!, "\"dueAt\":")) else 0L
                val cardObj = JSONObject()
                    .put("id", nid.toString())
                    .put("kind", "cloze")
                    .put("reviewEnabled", c.getInt(3) == 1)
                    .put("hasState", hasExtra)
                    .put("hold", c.getInt(6) == 1)
                    .put("buriedUntil", c.getLong(5))
                    .put("stage", stage)
                    .put("dueAt", if (c.isNull(4)) 0L else c.getLong(4))
                    .put("lastReviewAt", if (lastReviewAt > 0L) lastReviewAt else JSONObject.NULL)
                    .put("finalIntervalDays", finalDays ?: JSONObject.NULL)
                    .put("scheduledDays", scheduledDays ?: JSONObject.NULL)
                    .put("stateDueAt", if (stateDueMs > 0L) stateDueMs else JSONObject.NULL)
                    .put("reviewDaysThreshold", resolvePrereqDays(cfg, deckParents, c.getString(2)).toDouble())
                cardsArr.put(cardObj)
            }
        }
    }

    val cleanParents = HashMap<Long, HashSet<Long>>()
    val cleanChildren = HashMap<Long, HashSet<Long>>()
    val edgesArr = JSONArray()
    for ((child, parents) in parentsByChild) {
        if (child !in validCloze) continue
        val cKey = child.toString()
        for (parent in parents) {
            if (parent !in validCloze) continue
            cleanParents.getOrPut(child) { HashSet() }.add(parent)
            cleanChildren.getOrPut(parent) { HashSet() }.add(child)
            edgesArr.put(JSONObject().put("prerequisiteId", cKey).put("dependentId", parent.toString()))
        }
    }
    if (edgesArr.length() == 0) {
        return PrereqGraph(emptySet(), emptyMap(), emptyMap(), emptySet())
    }

    val rustOut = CoreNative.callDomain(
        "computePrereqGraph",
        JSONObject()
            .put("nowMs", now)
            .put("dayStartHour", cfg.dayStartHour.coerceIn(0, 23))
            .put("tz", java.time.ZoneId.of("UTC").id)
            .put("edges", edgesArr)
            .put("cards", cardsArr)
            .put("presentIds", JSONArray()),
    ) as? JSONObject

    val mastered = HashSet<Long>()
    val blocked = HashSet<Long>()
    rustOut?.optJSONArray("masteredIds")?.let { arr ->
        for (i in 0 until arr.length()) arr.optString(i).toLongOrNull()?.let { mastered.add(it) }
    }
    rustOut?.optJSONArray("blockedIds")?.let { arr ->
        for (i in 0 until arr.length()) arr.optString(i).toLongOrNull()?.let { blocked.add(it) }
    }
    return PrereqGraph(blocked, cleanParents, cleanChildren, mastered)
}

/**
 * 评价已达标先修子卡后，按全局三开关搁置其已解锁且下学习日前到期的直接先修父卡（不反向、不向上级联）。
 * 须在调用方 SQLite 事务内执行，返回本次被搁置父卡快照供撤销精准恢复。
 */
internal fun ScaleStore.buryDirectPrereqParentsInTx(
    sql: SQLiteDatabase,
    cfg: QuotaConfig,
    deckParents: Map<String, String?>,
    childNid: Long,
    exceptParentId: String?,
    now: Long,
): JSONArray {
    val buried = JSONArray()
    if (!cfg.buryNew && !cfg.buryReview && !cfg.buryLearning) return buried
    val graph = computePrereqGraph(sql, cfg, deckParents, now)
    if (childNid !in graph.masteredNids) return buried
    val directParents = graph.parentsByChild[childNid].orEmpty()
    if (directParents.isEmpty()) return buried

    val until = offsetStudyDayStartMs(now, cfg.dayStartHour, 1)
    val stageReady = ensureReviewStageReady(sql)
    val parentList = directParents.joinToString(",")
    sql.rawQuery(
        """
        SELECT nid, id, review_enabled, review_due_at, review_buried_until, hold, review_stage, extra_json, revision
        FROM main.scale_nodes
        WHERE nid IN ($parentList) AND kind='cloze' AND review_enabled=1 AND hold=0
          AND review_due_at < ? AND review_buried_until <= ?
        ORDER BY review_due_at ASC, nid ASC
        """.trimIndent(),
        arrayOf(until.toString(), now.toString()),
    ).use { c ->
        while (c.moveToNext()) {
            val pNid = c.getLong(0)
            val pId = c.getString(1)
            if (pId == exceptParentId || pNid in graph.blockedNids) continue
            val stage = if (stageReady) c.getInt(6) else extractReviewStageAndDayLearning(if (c.isNull(7)) null else c.getString(7)).first
            val enabled = when (stage) {
                0 -> cfg.buryNew
                2 -> cfg.buryReview
                1, 3 -> cfg.buryLearning
                else -> false
            }
            if (!enabled) continue
            val prevRev = c.getInt(8)
            val prevDue = if (c.isNull(3)) 0L else c.getLong(3)
            val cv = ContentValues().apply {
                put("review_buried_until", until)
                put("reading_buried_until", until)
                put("revision", prevRev + 1)
                put("updated_at", now)
            }
            sql.update("main.scale_nodes", cv, "nid=?", arrayOf(pNid.toString()))
            sql.execSQL("INSERT OR IGNORE INTO main.scale_node_tags(nid,tag) VALUES(?,?)", arrayOf<Any>(pNid, "buried"))
            buried.put(
                JSONObject()
                    .put("id", pId)
                    .put("nid", pNid)
                    .put("dueAt", prevDue)
                    .put("buriedAt", until)
                    .put("revision", prevRev),
            )
        }
    }
    return buried
}
