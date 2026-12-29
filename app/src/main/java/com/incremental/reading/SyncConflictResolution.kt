package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 同步冲突历史提取、设置差异提取与三类冲突（含结构双方案）真实落盘执行器。 */
internal object SyncConflictResolution {
    private const val DECISIONS_OUTBOX_KEY = "sync_decisions_outbox"
    private val SETTING_LABELS = mapOf(
        "desiredRetention" to "目标保留率",
        "maximumInterval" to "最大间隔（天）",
        "enableFuzz" to "间隔微调",
        "newCardsPerDay" to "每日新卡上限",
        "reviewsPerDay" to "每日复习上限",
        "dayStartHour" to "学习日开始时间（时）",
        "actualDayStartHour" to "实际日开始时间（时）",
        "studySettings" to "学习与牌组设置",
        "weights" to "FSRS-6 权重参数",
        "fsrsParameters" to "FSRS-6 权重参数",
    )

    fun readLocalHistory(db: Db, nodeId: String): JSONArray {
        val rows = JSONArray()
        val seen = mutableSetOf<String>()
        val sql = db.writableDatabase
        val history = runCatching { ScaleSchema.ensureAttached(sql) }.isSuccess
        val extra = if (history) """
            UNION ALL SELECT event_id,reviewed_at,rating,after_state,'fsrs',NULL FROM hist.hist_review_log
            WHERE node_id=?1 AND undone_at IS NULL
            UNION ALL SELECT event_id,reviewed_at,0,NULL,'reading',action FROM hist.hist_reading_log
            WHERE node_id=?1 AND undone_at IS NULL
        """ else ""
        runCatching {
            sql.rawQuery(
                """SELECT event_id,reviewed_at,rating,after_state,'fsrs',NULL FROM review_log
                    WHERE node_id=?1 AND undone_at IS NULL
                    $extra ORDER BY reviewed_at DESC LIMIT 24""",
                arrayOf(nodeId),
            ).use { cur ->
                while (cur.moveToNext()) {
                    if (!seen.add(cur.getString(0))) continue
                    val afterText = cur.getString(3).orEmpty()
                    val afterObj = runCatching { JSONObject(afterText) }.getOrNull()
                    rows.put(
                        JSONObject()
                            .put("at", cur.getLong(1))
                            .put("rating", cur.getInt(2))
                            .put("kind", cur.getString(4))
                            .put("action", cur.getString(5))
                            .put("stability", afterObj?.optDouble("stability", Double.NaN)?.takeIf { it.isFinite() } ?: JSONObject.NULL)
                            .put("dueAt", afterObj?.optLong("dueAt", 0L)?.takeIf { it > 0L } ?: JSONObject.NULL),
                    )
                }
            }
        }
        runCatching {
            for ((_, op) in db.pendingOps()) {
                if (op.optString("id") in seen) continue
                if (op.optString("nodeId") != nodeId) continue
                rows.put(
                    JSONObject()
                        .put("at", op.optLong("reviewedAt", op.optLong("at", 0L)))
                        .put("rating", op.optInt("rating", 0))
                        .put("kind", op.optString("kind", "fsrs"))
                        .put("pending", true),
                )
            }
        }
        return rows
    }

    fun computeSettingsDiffs(key: String, localVal: Any?, remoteVal: Any?): JSONArray {
        val diffs = JSONArray()
        fun parseObj(v: Any?): JSONObject? = when (v) {
            is JSONObject -> v
            is String -> runCatching { val s = v.trim(); if (s.startsWith("{")) JSONObject(s) else null }.getOrNull()
            else -> null
        }
        val lo = parseObj(localVal)
        val ro = parseObj(remoteVal)
        if (lo != null && ro != null) {
            val keys = LinkedHashSet<String>()
            lo.keys().forEach { keys.add(it) }
            ro.keys().forEach { keys.add(it) }
            for (k in keys) {
                val ls = lo.opt(k)?.toString() ?: "—"
                val rs = ro.opt(k)?.toString() ?: "—"
                if (ls != rs) {
                    diffs.put(JSONObject().put("key", k).put("label", SETTING_LABELS[k] ?: k).put("local", ls).put("remote", rs))
                }
            }
        }
        if (diffs.length() == 0) {
            diffs.put(
                JSONObject()
                    .put("key", key)
                    .put("label", SETTING_LABELS[key] ?: key.ifBlank { "设置项" })
                    .put("local", localVal?.toString() ?: "—")
                    .put("remote", remoteVal?.toString() ?: "—"),
            )
        }
        return diffs
    }

    fun applyStructure(db: Db, item: JSONObject, choice: String) {
        val nodeId = item.optString("nodeId", "")
        val remoteHeadId = item.optString("remoteHeadId", "")
        if (nodeId.isBlank()) return
        if (choice == "keepChildren" || choice == "deleteBranch") {
            SyncConflicts.editSnapshot(db, rebuildScale = true) { root ->
                val cards = root.optJSONArray("cards") ?: return@editSnapshot false
                var targetParentId: Any = JSONObject.NULL
                for (i in 0 until cards.length()) {
                    val c = cards.getJSONObject(i)
                    if (c.optString("id") == nodeId) {
                        targetParentId = if (c.isNull("parentId")) JSONObject.NULL else c.opt("parentId") ?: JSONObject.NULL
                        break
                    }
                }
                val removeIds = HashSet<String>().apply { add(nodeId) }
                if (choice == "deleteBranch") {
                    var grew = true
                    while (grew) {
                        grew = false
                        for (i in 0 until cards.length()) {
                            val c = cards.getJSONObject(i)
                            val cid = c.optString("id")
                            val pid = c.optString("parentId")
                            if (pid in removeIds && removeIds.add(cid)) grew = true
                        }
                    }
                }
                val nextCards = JSONArray()
                for (i in 0 until cards.length()) {
                    val c = cards.getJSONObject(i)
                    val cid = c.optString("id")
                    if (cid in removeIds) continue
                    if (choice == "keepChildren" && c.optString("parentId") == nodeId) {
                        c.put("parentId", targetParentId)
                        c.put("revision", c.optInt("revision", 1) + 1)
                    }
                    nextCards.put(c)
                }
                root.put("cards", nextCards)
                true
            }
        }
        if (remoteHeadId.length == 64) {
            val heads = runCatching { JSONObject(db.getKv("content_heads") ?: "{}") }.getOrElse { JSONObject() }
            heads.put(nodeId, remoteHeadId)
            db.setKv("content_heads", heads.toString())
        }
    }

    fun applyContent(db: Db, item: JSONObject, choice: String, branchIndex: Int) {
        val nodeId = item.optString("nodeId", "")
        val branches = item.optJSONArray("branches")
        val chosenBranch = if (branches != null && branchIndex in 0 until branches.length()) branches.optJSONObject(branchIndex) else null
        val remoteHeadId = chosenBranch?.optString("versionId")?.ifBlank { null } ?: item.optString("remoteHeadId", "")
        if (nodeId.isBlank()) return
        if (choice == "remote") {
            val rTitle = chosenBranch?.optString("title") ?: item.optString("remoteTitle")
            val rContent = chosenBranch?.optString("content") ?: item.optString("remoteContent")
            val rAnswer = chosenBranch?.optString("answer") ?: item.optString("remoteAnswer")
            SyncConflicts.editSnapshot(db, rebuildScale = true) { root ->
                val cards = root.optJSONArray("cards") ?: return@editSnapshot false
                for (i in 0 until cards.length()) {
                    val c = cards.getJSONObject(i)
                    if (c.optString("id") != nodeId) continue
                    c.put("title", rTitle.ifEmpty { c.optString("title") })
                    c.put("content", rContent)
                    c.put("answer", rAnswer)
                    c.put("revision", c.optInt("revision", 1) + 1)
                    return@editSnapshot true
                }
                false
            }
        }
        if (remoteHeadId.length == 64) {
            val heads = runCatching { JSONObject(db.getKv("content_heads") ?: "{}") }.getOrElse { JSONObject() }
            heads.put(nodeId, remoteHeadId)
            db.setKv("content_heads", heads.toString())
        }
    }

    fun applySchedule(db: Db, item: JSONObject, choice: String) {
        val pair = item.optJSONArray("pair")
        val chosenOp = if (choice == "local") item.optString("localOpId", "") else item.optString("remoteOpId", "")
        if (pair != null && pair.length() == 2 && chosenOp.isNotBlank()) {
            val outbox = runCatching { JSONArray(db.getKv(DECISIONS_OUTBOX_KEY) ?: "[]") }.getOrElse { JSONArray() }
            outbox.put(JSONObject().put("pair", pair).put("operationId", chosenOp).put("at", System.currentTimeMillis()).put("round", 1))
            db.setKv(DECISIONS_OUTBOX_KEY, outbox.toString())
        }
    }

    fun applySettings(db: Db, item: JSONObject, choice: String) {
        if (choice != "remote") return
        val key = item.optString("key", "")
        if (key.isBlank() || !item.has("remoteValue")) return
        SyncConflicts.editSnapshot(db, rebuildScale = true) { root ->
            val settings = root.optJSONObject("settings") ?: JSONObject().also { root.put("settings", it) }
            settings.put(key, item.get("remoteValue"))
            true
        }
    }
}
