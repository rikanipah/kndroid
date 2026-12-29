package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** 只投递已核对的删除版本。卡片由普通同步接收，不预先写入本地。 */
internal object BoundTrash {
    private const val stale = "删除版本已变化，请重新同步并打开回收站。"
    private const val desktop = "请在桌面还原此项，再同步。"

    private fun eligible(trash: JSONObject, id: String, row: JSONObject): Boolean {
        val card = row.optJSONObject("card") ?: return false
        return row.optString("kind") in setOf("cloze", "topic", "material") &&
            card.optString("id") == id && card.has("folderId") && row.has("seed") &&
            row.optBoolean("hasLiveParent", true) && !trash.has(row.optString("parentId")) &&
            !trash.has(card.optString("folderId"))
    }

    private fun groups(trash: JSONObject) = trash.keys().asSequence().map { it as String }
        .groupBy { trash.getJSONObject(it).optString("trashBatchRoot", it) }

    private fun batch(trash: JSONObject, ids: List<String>) =
        digest(ids.map { trash.getJSONObject(it).getString("version") })

    private fun allowed(trash: JSONObject, id: String, ids: List<String>): Boolean {
        val root = trash.getJSONObject(id)
        if (id !in ids || id == "folder:unfiled" || trash.has(root.optString("parentId"))) return false
        val members = ids.toSet()
        return ids.all { node ->
            val row = trash.getJSONObject(node)
            val card = row.optJSONObject("card") ?: return@all false
            card.optString("id") == node && row.optBoolean("hasLiveParent", true) &&
                row.getLong("deletedAt") == root.getLong("deletedAt") &&
                (node == id || row.optString("parentId") in members) &&
                (row.getString("kind") == "folder" ||
                    (row.has("seed") && card.has("folderId") &&
                        (!trash.has(card.optString("folderId")) || card.optString("folderId") in members)))
        }
    }

    fun selection(binding: JSONObject, selected: JSONObject): List<String> {
        val trash = binding.getJSONObject("trash")
        val id = selected.getString("id")
        val ids = checkNotNull(groups(trash)[id]) { stale }
        val row = trash.getJSONObject(id)
        check(row.getString("version") == selected.getString("version") &&
            row.getLong("deletedAt") == selected.getLong("deletedAt") && allowed(trash, id, ids)) { stale }
        if (ids.size > 1 || row.getString("kind") == "folder" || selected.has("batch"))
            check(batch(trash, ids) == selected.optString("batch")) { stale }
        return ids
    }

    fun list(binding: JSONObject): JSONObject {
        val trash = binding.optJSONObject("trash") ?: JSONObject()
        val rows = JSONArray()
        val groups = groups(trash)
        for (id in trash.keys().asSequence().map { it as String }.sortedByDescending { trash.getJSONObject(it).getLong("deletedAt") }) {
            val row = trash.getJSONObject(id)
            val ids = groups[id].orEmpty()
            val branch = ids.size > 1 || row.getString("kind") == "folder"
            rows.put(JSONObject().apply {
                if (branch && ids.isNotEmpty()) put("batch", batch(trash, ids)).put("count", ids.size)
            }.put("id", id).put("kind", row.getString("kind"))
                .put("title", row.optJSONObject("card")?.optString("title", "") ?: "")
                .put("deletedAt", row.getLong("deletedAt")).put("version", row.getString("version"))
                .put("canRestore", if (branch) allowed(trash, id, ids) else ids.isNotEmpty() && eligible(trash, id, row)))
        }
        return JSONObject().put("bound", true).put("items", rows)
    }

    // 每次确认只读一次快照，避免按成员反复解析整库阅读记录。
    fun histories(db: Db, nodes: List<String>): Map<String, String> {
        val events = nodes.associateWith { mutableListOf<String>() }
        for ((node, ids) in events) {
            db.readableDatabase.rawQuery("SELECT event_id,undone_at FROM review_log WHERE node_id=?", arrayOf(node)).use { rows ->
                while (rows.moveToNext()) {
                    check(rows.isNull(1)) { desktop }
                    ids.add(rows.getString(0))
                }
            }
        }
        val logs = JSONObject(db.loadSnapshot()).optJSONArray("readingLogs") ?: JSONArray()
        for (i in 0 until logs.length()) {
            val log = logs.getJSONObject(i)
            val ids = events[log.getString("nodeId")] ?: continue
            check(log.isNull("undoneAt")) { desktop }
            ids.add(log.getString("eventId"))
        }
        return events.mapValues { digest(it.value) }
    }

    fun digest(ids: List<String>): String {
        val json = ids.sorted().joinToString(",", "[", "]", transform = ContentChecks::quote)
        return MessageDigest.getInstance("SHA-256").digest(json.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    fun restoreBranch(db: Db, binding: JSONObject, selected: JSONObject, versions: List<ContentChecks.Version>,
                      send: (JSONObject) -> JSONObject) {
        val ids = selection(binding, selected)
        val heads = ContentChecks.heads(versions).groupBy { it.node }
        val history by lazy { histories(db, ids) }
        val known = versions.associateBy { it.id }
        val items = JSONArray()
        for (id in ids) {
            val row = binding.getJSONObject("trash").getJSONObject(id)
            val version = row.getString("version")
            val head = checkNotNull(heads[id]?.singleOrNull()) { stale }
            if (head.value != null && head.parents == listOf(version)) continue
            check(head.value == null && head.id == version) { stale }
            val original = checkNotNull(known[head.parents.singleOrNull()]) { desktop }
            DesktopTrash.recover(original, row, row.getJSONObject("card").optString("folderId"), emptySet())
            items.put(JSONObject().put("id", id).put("version", version).put("historyDigest", history.getValue(id)))
        }
        if (items.length() == 0) return
        check(items.length() == ids.size) { stale }
        val node = selected.getString("id")
        val result = send(JSONObject().put("node", node).put("deletedAt", selected.getLong("deletedAt")).put("items", items))
        check(result.optString("restored") == node && result.optInt("count") == ids.size) { stale }
    }

    fun request(db: Db, binding: JSONObject, selected: JSONObject, versions: List<ContentChecks.Version>,
                send: (JSONObject) -> JSONObject): String {
        val id = selected.getString("id")
        val trash = checkNotNull(binding.optJSONObject("trash")) { stale }
        val row = checkNotNull(trash.optJSONObject(id)) { stale }
        val version = row.getString("version")
        check(version == selected.getString("version") && row.getLong("deletedAt") == selected.getLong("deletedAt")) { stale }
        check(eligible(trash, id, row)) { desktop }
        val head = checkNotNull(ContentChecks.heads(versions).singleOrNull { it.node == id }) { stale }
        if (head.value != null && head.parents == listOf(version)) return head.id
        check(head.id == version && head.value == null) { stale }
        val parent = checkNotNull(head.parents.singleOrNull()) { desktop }
        val original = versions.single { it.id == parent }
        val card = row.getJSONObject("card")
        DesktopTrash.recover(original, row, card.getString("folderId"), emptySet())
        val deletion = JSONObject().put("nodeId", id).put("id", version).put("parents", JSONArray().put(parent))
            .put("value", JSONObject.NULL).put("createdAt", row.getLong("deletedAt"))
        val digest = histories(db, listOf(id)).getValue(id)
        val result = send(JSONObject().put("deletion", deletion).put("restore", true)
            .put("historyDigest", digest).put("includeReason", true))
        check(result.optString("nodeId") == id && result.optString("deletionId") == version &&
            result.optString("status") == "applied" && result.optString("historyDigest") == digest &&
            result.optString("headId").matches(Regex("[0-9a-f]{64}")) && result.optString("headId") != version) {
            when (result.optString("reason")) {
                "editing" -> "桌面正在编辑，请结束编辑后重试。"
                "history_changed", "history_undone", "schedule_conflict" -> "学习记录已变化或存在冲突，请在桌面核对。"
                else -> "桌面未确认还原，请同步后在桌面核对。"
            }
        }
        return result.getString("headId")
    }
}
