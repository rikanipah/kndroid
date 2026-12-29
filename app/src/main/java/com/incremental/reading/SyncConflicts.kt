package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/**
 * 同步冲突真实采集、持久化存储与闭环裁决引擎（内容/结构、排程、设置三类冲突）：
 * - 捕获两端并发编辑/版本分叉、待办树父删子存结构冲突、排程分歧与设置分歧；
 * - 阅读点与其他高亮遵循相同规则，不单独计数、分栏或发起裁决；
 * - 裁决落盘委托给 SyncConflictResolution。
 */
internal object SyncConflicts {
    private const val STORE_KEY = "sync_conflicts_store"
    private val VALID_TABS = setOf("content", "schedule", "settings")

    fun list(db: Db): JSONObject {
        val text = db.getKv(STORE_KEY)
        val store = runCatching { if (text != null) JSONObject(text) else JSONObject() }.getOrElse { JSONObject() }
        val scheduleArr = store.optJSONArray("schedule") ?: JSONArray()
        for (i in 0 until scheduleArr.length()) {
            val item = scheduleArr.optJSONObject(i) ?: continue
            if (!item.has("localHistory")) {
                val nodeId = item.optString("nodeId", "")
                if (nodeId.isNotBlank()) item.put("localHistory", SyncConflictResolution.readLocalHistory(db, nodeId))
            }
        }
        val settingsArr = store.optJSONArray("settings") ?: JSONArray()
        for (i in 0 until settingsArr.length()) {
            val item = settingsArr.optJSONObject(i) ?: continue
            if (!item.has("diffs")) {
                item.put(
                    "diffs",
                    SyncConflictResolution.computeSettingsDiffs(item.optString("key", ""), item.opt("localValue"), item.opt("remoteValue")),
                )
            }
        }
        return JSONObject()
            .put("content", store.optJSONArray("content") ?: JSONArray())
            .put("schedule", scheduleArr)
            .put("settings", settingsArr)
    }

    fun count(store: JSONObject): Int {
        val objects = mutableSetOf<String>()
        for (tab in VALID_TABS) {
            val rows = store.optJSONArray(tab) ?: continue
            for (i in 0 until rows.length()) {
                val item = rows.optJSONObject(i) ?: continue
                val id = item.optString("nodeId").ifBlank { item.optString("id") }
                val key = item.optString("key")
                objects.add(when {
                    item.optString("kind") == "structure" -> "structure:" + item.optString("partition", "todo")
                    tab == "settings" -> if (key.startsWith("deckOverrides:")) "settings:$key" else "settings:global"
                    else -> "$tab:$id"
                })
            }
        }
        return objects.size
    }

    private fun saveStore(db: Db, store: JSONObject): JSONObject {
        db.setKv(STORE_KEY, store.toString())
        val cfg = db.loadSyncConfig().put("conflicts", count(store))
        db.saveSyncConfig(cfg)
        return cfg
    }

    private fun upsert(db: Db, tab: String, item: JSONObject) {
        val id = item.getString("id")
        val store = list(db)
        val arr = store.optJSONArray(tab) ?: JSONArray()
        val next = JSONArray()
        var replaced = false
        for (i in 0 until arr.length()) {
            val cur = arr.optJSONObject(i) ?: continue
            if (cur.optString("id") == id) {
                next.put(item)
                replaced = true
            } else {
                next.put(cur)
            }
        }
        if (!replaced) next.put(item)
        store.put(tab, next)
        saveStore(db, store)
    }

    private fun previewCard(title: Any?, content: Any?, answer: Any?): String {
        val parts = ArrayList<String>(3)
        val t = (title as? String).orEmpty().trim()
        val c = (content as? String).orEmpty().trim()
        val a = (answer as? String).orEmpty().trim()
        if (t.isNotEmpty()) parts.add("标题：$t")
        if (c.isNotEmpty()) parts.add(if (c.length > 240) c.take(240) + "…" else c)
        if (a.isNotEmpty()) parts.add("答案：" + if (a.length > 160) a.take(160) + "…" else a)
        return parts.joinToString("\n").ifBlank { "（空内容）" }
    }

    fun captureContentConflicts(
        db: Db,
        versions: List<ContentChecks.Version>,
        local: Map<String, Map<*, *>>,
        bases: Map<*, *>,
    ): Int {
        val known = versions.associateBy { it.id }
        val superseded = HashSet<String>()
        for (v in versions) superseded.addAll(v.parents)
        val now = System.currentTimeMillis()
        val childrenByParent = HashMap<String, MutableList<Map<*, *>>>()
        for ((_, c) in local) {
            val pid = c["parentId"] as? String ?: continue
            if (pid.isNotBlank()) childrenByParent.getOrPut(pid) { ArrayList() }.add(c)
        }
        var captured = 0
        for ((nodeId, rows) in versions.groupBy { it.node }) {
            val heads = rows.filter { it.id !in superseded }
            val card = local[nodeId]
            val liveChildren = childrenByParent[nodeId].orEmpty()
            val deleteHead = heads.firstOrNull { it.value == null }
            if (deleteHead != null && card != null && liveChildren.isNotEmpty()) {
                val childTitles = JSONArray()
                for (ch in liveChildren.take(6)) childTitles.put((ch["title"] as? String)?.ifBlank { "未命名子卡" } ?: "未命名子卡")
                upsert(
                    db,
                    "content",
                    JSONObject()
                        .put("id", "structure:$nodeId")
                        .put("kind", "structure").put("partition", "todo")
                        .put("nodeId", nodeId)
                        .put("title", (card["title"] as? String)?.ifBlank { null } ?: nodeId.take(12))
                        .put("reason", "对端删除了此父卡，但本机仍有 ${liveChildren.size} 张子卡")
                        .put("childCount", liveChildren.size)
                        .put("childTitles", childTitles)
                        .put("localTitle", card["title"] ?: "")
                        .put("localContent", card["content"] ?: "")
                        .put("localAnswer", card["answer"] ?: "")
                        .put("localSummary", previewCard(card["title"], card["content"], card["answer"]))
                        .put("remoteSummary", "（对端已删除该父卡）")
                        .put("baseHeadId", bases[nodeId] ?: "")
                        .put("remoteHeadId", deleteHead.id)
                        .put("remoteDeviceName", deleteHead.originDeviceName).put("remoteModifiedAt", deleteHead.createdAt)
                        .put("at", now),
                )
                captured++
                continue
            }
            if (heads.size > 1) {
                val remote = heads.firstOrNull { it.value != null } ?: heads[0]
                val rv = remote.value
                val branchArr = JSONArray()
                for (h in heads) {
                    val hv = h.value
                    branchArr.put(
                        JSONObject()
                            .put("versionId", h.id)
                            .put("deviceName", h.originDeviceName).put("modifiedAt", h.createdAt)
                            .put("deleted", hv == null)
                            .put("title", hv?.get("title") ?: "")
                            .put("content", hv?.get("content") ?: "")
                            .put("answer", hv?.get("answer") ?: "")
                            .put("summary", if (hv == null) "（已删除）" else previewCard(hv["title"], hv["content"], hv["answer"])),
                    )
                }
                upsert(
                    db,
                    "content",
                    JSONObject()
                        .put("id", "content:$nodeId")
                        .put("kind", "content")
                        .put("nodeId", nodeId)
                        .put("title", (card?.get("title") as? String)?.ifBlank { null } ?: (rv?.get("title") as? String) ?: nodeId.take(12))
                        .put("reason", "卡片存在 ${heads.size} 个并发版本分叉")
                        .put("localTitle", card?.get("title") ?: "")
                        .put("localContent", card?.get("content") ?: "")
                        .put("localAnswer", card?.get("answer") ?: "")
                        .put("localSummary", previewCard(card?.get("title"), card?.get("content"), card?.get("answer")))
                        .put("remoteTitle", rv?.get("title") ?: "")
                        .put("remoteContent", rv?.get("content") ?: "")
                        .put("remoteAnswer", rv?.get("answer") ?: "")
                        .put("remoteSummary", previewCard(rv?.get("title"), rv?.get("content"), rv?.get("answer")))
                        .put("branches", branchArr)
                        .put("baseHeadId", bases[nodeId] ?: "")
                        .put("remoteHeadId", remote.id)
                        .put("at", now),
                )
                captured++
                continue
            }
            val head = heads.singleOrNull() ?: continue
            val rv = head.value ?: continue
            if (card == null || rv["kind"] == "folder") continue
            val baseId = bases[nodeId] as? String
            val before = baseId?.let { known[it]?.value }
            val textKeys = listOf("title", "content", "answer")
            val localChanged = before != null && textKeys.any { card[it] != before[it] }
            val remoteChanged = before != null && textKeys.any { rv[it] != before[it] }
            val noBaseDiverged = before == null && textKeys.any { card[it] != rv[it] }
            if ((localChanged && remoteChanged) || noBaseDiverged) {
                upsert(
                    db,
                    "content",
                    JSONObject()
                        .put("id", "content:$nodeId")
                        .put("kind", "content")
                        .put("nodeId", nodeId)
                        .put("title", (card["title"] as? String)?.ifBlank { null } ?: (rv["title"] as? String) ?: nodeId.take(12))
                        .put("reason", if (noBaseDiverged) "缺少共同基线且两端正文不同" else "两端同时修改了此卡片正文")
                        .put("localTitle", card["title"] ?: "")
                        .put("localContent", card["content"] ?: "")
                        .put("localAnswer", card["answer"] ?: "")
                        .put("localSummary", previewCard(card["title"], card["content"], card["answer"]))
                        .put("remoteTitle", rv["title"] ?: "")
                        .put("remoteContent", rv["content"] ?: "")
                        .put("remoteAnswer", rv["answer"] ?: "")
                        .put("remoteSummary", previewCard(rv["title"], rv["content"], rv["answer"]))
                        .put("baseHeadId", baseId ?: "")
                        .put("remoteHeadId", head.id)
                        .put("remoteDeviceName", head.originDeviceName).put("remoteModifiedAt", head.createdAt)
                        .put("at", now),
                )
                captured++
            }
        }
        return captured
    }

    fun recordScheduleConflict(
        db: Db,
        nodeId: String,
        title: String,
        reason: String,
        localOpId: String = "",
        remoteOpId: String = "",
        localSummary: String = "",
        remoteSummary: String = "",
        remoteHistory: JSONArray? = null,
    ) {
        val pair = if (localOpId.isNotBlank() && remoteOpId.isNotBlank()) {
            listOf(localOpId, remoteOpId).sorted()
        } else emptyList()
        val entry = JSONObject()
            .put("id", "schedule:$nodeId:${pair.joinToString("|").ifBlank { "latest" }}")
            .put("nodeId", nodeId)
            .put("title", title.ifBlank { nodeId.take(12) })
            .put("reason", reason)
            .put("pair", JSONArray(pair))
            .put("localOpId", localOpId)
            .put("remoteOpId", remoteOpId)
            .put("localSummary", localSummary)
            .put("remoteSummary", remoteSummary)
            .put("localHistory", SyncConflictResolution.readLocalHistory(db, nodeId))
            .put("at", System.currentTimeMillis())
        if (remoteHistory != null) entry.put("remoteHistory", remoteHistory)
        upsert(db, "schedule", entry)
    }

    fun recordSettingsConflict(
        db: Db,
        key: String,
        title: String,
        reason: String,
        localValue: Any?,
        remoteValue: Any?,
    ) {
        upsert(
            db,
            "settings",
            JSONObject()
                .put("id", "settings:$key")
                .put("key", key)
                .put("title", title)
                .put("reason", reason)
                .put("localValue", localValue ?: JSONObject.NULL)
                .put("remoteValue", remoteValue ?: JSONObject.NULL)
                .put("diffs", SyncConflictResolution.computeSettingsDiffs(key, localValue, remoteValue))
                .put("at", System.currentTimeMillis()),
        )
    }

    fun pruneSchedulePairs(db: Db, resolvedPairs: Set<String>) {
        val store = list(db)
        val arr = store.optJSONArray("schedule") ?: return
        val next = JSONArray()
        var removed = 0
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val pairKey = item.optJSONArray("pair")?.toString()
            if (pairKey != null && pairKey in resolvedPairs) removed++ else next.put(item)
        }
        if (removed > 0) {
            store.put("schedule", next)
            saveStore(db, store)
        }
    }

    fun pruneCleanContent(db: Db, syncedNodes: Set<String>) {
        if (syncedNodes.isEmpty()) return
        val store = list(db)
        val arr = store.optJSONArray("content") ?: return
        val next = JSONArray()
        var removed = 0
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("nodeId") in syncedNodes) removed++ else next.put(item)
        }
        if (removed > 0) {
            store.put("content", next)
            saveStore(db, store)
        }
    }

    fun resolve(db: Db, body: JSONObject): Pair<JSONObject, JSONObject> {
        val tab = body.optString("tab", "").trim()
        val id = body.optString("id", "").trim()
        val choice = body.optString("choice", "").trim()
        val branchIndex = body.optInt("branchIndex", -1)
        require(tab in VALID_TABS && id.isNotBlank() && choice in setOf("local", "remote", "keepChildren", "deleteBranch")) {
            "无效的冲突裁决参数。"
        }
        val store = list(db)
        val arr = store.optJSONArray(tab) ?: JSONArray()
        var target: JSONObject? = null
        val next = JSONArray()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("id") == id) target = item else next.put(item)
        }
        val item = target ?: error("冲突条目不存在或已处理。")

        when (tab) {
            "content" -> {
                if (item.optString("kind") == "structure" || choice in setOf("keepChildren", "deleteBranch")) {
                    SyncConflictResolution.applyStructure(db, item, choice)
                } else {
                    SyncConflictResolution.applyContent(db, item, choice, branchIndex)
                }
            }
            "schedule" -> SyncConflictResolution.applySchedule(db, item, choice)
            "settings" -> SyncConflictResolution.applySettings(db, item, choice)
        }

        store.put(tab, next)
        val cfg = saveStore(db, store)
        return cfg to store
    }

    internal fun editSnapshot(db: Db, rebuildScale: Boolean = false, mutate: (JSONObject) -> Boolean): Boolean {
        val sql = db.writableDatabase
        if (rebuildScale) ScaleSchema.ensureAttached(sql)
        sql.beginTransaction()
        try {
            val docText = if (rebuildScale) ScaleStore.exportDb(db) ?: db.loadSnapshot() else db.loadSnapshot()
            val root = JSONObject(docText)
            val changed = mutate(root)
            if (changed) {
                db.saveSnapshot(root.toString())
                if (rebuildScale) ScaleStore.rebuildFromSnapshot(db)
            }
            sql.setTransactionSuccessful()
            return changed
        } finally {
            sql.endTransaction()
        }
    }
}
