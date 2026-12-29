package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 独立资料库的保留期和永久清理。共用的私有原件须由跨库引用检查另行回收。 */
internal object OfflineCleanup {
    private const val field = "trashRetentionDays"
    private const val day = 86400000L
    private fun days(n: Any): Int {
        require(n is Int && n in 7..3650) { "保留天数须为 7 到 3650 的整数。" }
        return n
    }

    fun retention(root: JSONObject): Int {
        if (!root.has("settings")) return 7
        val settings = root.getJSONObject("settings")
        return if (settings.has(field)) days(settings.get(field)) else 7
    }

    fun setDays(root: JSONObject, value: Any) {
        val settings = if (root.has("settings")) root.getJSONObject("settings") else JSONObject()
        root.put("settings", settings.put(field, days(value)))
    }

    private fun filter(root: JSONObject, key: String, keep: (JSONObject) -> Boolean) {
        if (!root.has(key)) return
        val source = root.getJSONArray(key)
        val next = JSONArray()
        for (i in 0 until source.length()) {
            val row = source.getJSONObject(i)
            if (keep(row)) next.put(row)
        }
        if (key == "offlineTrash" && next.length() == 0) root.remove(key) else root.put(key, next)
    }

    private fun prune(root: JSONObject, trash: List<JSONObject>, selected: JSONObject?, now: Long): Set<String> {
        val cutoff = now - retention(root) * day
        val nodes = trash.associateBy { it.getString("id") }
        check(nodes.size == trash.size)
        val children = trash.groupBy { it.opt("parentId") as? String ?: it.opt("folderId") as? String }
        val queue = ArrayDeque<String>()
        if (selected != null) {
            val id = selected.getString("id")
            check(nodes[id]?.getLong("trashAt") == selected.getLong("deletedAt")) { "回收站内容已变化，请重新打开。" }
            queue.add(id)
        } else {
            for ((id, row) in nodes) if (row.getLong("trashAt") <= cutoff) queue.add(id)
            if (OfflineTrash.defaultEntry(root)?.getLong("trashAt")?.let { it <= cutoff } == true)
                root.remove("offlineDefaultTrashAt")
        }
        val removed = linkedSetOf<String>()
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            if (removed.add(id)) for (node in children[id].orEmpty()) queue.add(node.getString("id"))
        }
        if (removed.isEmpty()) return removed
        for (name in listOf("cards", "folders", "offlineTrash")) filter(root, name) { node ->
            val id = node.getString("id")
            check(name == "offlineTrash" || id !in removed) { "存在同编号的活动项目，已停止清理。" }
            if (node.opt("trashBatchRoot") in removed) node.remove("trashBatchRoot")
            if (node.opt("sourceId") in removed) {
                node.remove("sourceId")
                node.remove("anchor")
            }
            filter(node, "trashChildren") { it.getString("id") !in removed }
            id !in removed
        }
        for (name in listOf("logs", "readingLogs")) filter(root, name) { it.getString("nodeId") !in removed }
        filter(root, "relations") { row ->
            row.getString("parentId") !in removed && row.getString("childId") !in removed && row.opt("sourceId") !in removed
        }
        filter(root, "prerequisites") { it.getString("dependentId") !in removed && it.getString("prerequisiteId") !in removed }
        val settings = root.optJSONObject("settings")?.optJSONObject("laterFolders")
        val overrides = root.optJSONObject("deckSettings")
        for (id in removed) {
            settings?.remove(id)
            overrides?.remove(id)
        }
        return removed
    }

    fun run(db: Db, action: String, value: String, now: Long,
            capture: ((Set<String>) -> Unit)? = null): JSONObject {
        val sql = db.writableDatabase
        sql.beginTransaction()
        try {
            check(db.getKv("desktop_restore") == null && db.getKv("content_heads") == null &&
                db.getKv("sync_config")?.let { GlobalSyncIdentity.overlay(JSONObject(it)).optBoolean("enabled") } != true) {
                "只可在未绑定同步的独立资料库中清理。"
            }
            val raw = db.loadSnapshot()
            // 自动清理在每次冷启动后都会跑一遍：回收站与默认目录标记都不存在时直接返回，
            // 不解析十几 MB 的快照 JSON（实测解析一次约 1.1 秒，会卡住 JS 线程）。
            if (action == "trashCleanup" && !raw.contains("\"offlineTrash\"") && !raw.contains("\"offlineDefaultTrashAt\"")) {
                val days = Regex("\"trashDays\"\\s*:\\s*(\\d+)").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 7
                sql.setTransactionSuccessful()
                return JSONObject().put("changed", false).put("purged", 0).put("days", days)
            }
            val root = JSONObject(raw)
            val trash = OfflineTrash.rows(root)
            if (trash.isNotEmpty()) OfflineTrash.checkParents(root, trash)
            val marker = root.has("offlineDefaultTrashAt")
            val removed = when (action) {
                "trashDays" -> {
                    setDays(root, value.toIntOrNull() ?: error("请输入整数天数。"))
                    emptySet()
                }
                "trashPurge" -> prune(root, trash, JSONObject(value), now)
                "trashCleanup" -> prune(root, trash, null, now)
                else -> error("未知清理操作。")
            }
            val changed = action == "trashDays" || removed.isNotEmpty() || marker != root.has("offlineDefaultTrashAt")
            if (changed) {
                if (removed.isNotEmpty()) {
                    OfflineTrash.checkParents(root, OfflineTrash.rows(root))
                    if (capture != null) {
                        val rows = JSONArray()
                        for (node in trash) if (node.getString("id") in removed && node.has("kind")) rows.put(node)
                        capture(PortableLibrary.cardAssets(JSONObject().put("cards", rows).toString()))
                    }
                    for ((event, op) in db.pendingOps()) if (op.opt("nodeId") in removed) {
                        check(op.get("kind") in setOf("fsrs", "reading", "schedule") && op.get("id") == event)
                        check(sql.delete("sync_pending", "event_id=?", arrayOf(event)) == 1)
                    }
                    for (id in removed) sql.delete("review_log", "node_id=?", arrayOf(id))
                }
                db.saveSnapshot(root.toString())
            }
            val result = JSONObject().put("changed", changed).put("purged", removed.size).put("days", retention(root))
            sql.setTransactionSuccessful()
            return result
        } finally {
            sql.endTransaction()
        }
    }
}
