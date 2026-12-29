package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 只沿待办直接父级枚举，确认、发送和本机提交使用相同版本集合。 */
internal object BranchDelete {
    private const val stale = "整枝成员或版本已变化，请先同步后重新选择。"
    private const val blocked = "此范围包含保护项、来源、体系卡或关联，请在桌面核对。"
    private const val uncertain = "桌面删除结果未核对，请重试同一整枝或在桌面核对。"

    private data class Scope(val nodes: Map<String, JSONObject>, val roots: List<String>,
                             val owner: Map<String, String>)

    private fun ids(array: JSONArray): Set<String> {
        val ids = (0 until array.length()).map { array.getString(it) }.toSet()
        check(ids.isNotEmpty() && ids.size == array.length()) { stale }
        return ids
    }

    private fun members(root: JSONObject, selected: Set<String>, exact: Boolean): Scope {
        check("folder:unfiled" !in selected) { "默认文件夹请在桌面处理。" }
        val parents = mutableMapOf<String, String>()
        val rows = linkedMapOf<String, JSONObject>()
        val children = mutableMapOf<String, MutableList<String>>()
        for (key in listOf("folders", "cards")) {
            val all = root.getJSONArray(key)
            for (i in 0 until all.length()) {
                val row = all.getJSONObject(i)
                val node = row.getString("id")
                check(rows.put(node, row) == null) { stale }
                val parent = row.opt("parentId") as? String ?: row.opt("folderId") as? String ?: continue
                parents[node] = parent
                children.getOrPut(parent) { mutableListOf() }.add(node)
            }
        }
        val result = linkedMapOf<String, JSONObject>()
        val queue = ArrayDeque<String>()
        if (exact) {
            check(selected.all { rows[it]?.optString("kind") in setOf("topic", "cloze") }) { blocked }
            check(selected.all { node -> children[node].orEmpty().all { it in selected } }) {
                "选中的父卡还有未勾选的下级，请补选下级或从父卡菜单整枝删除。"
            }
        }
        val roots = selected.filter { parents[it] !in selected }.sorted()
        val owner = mutableMapOf<String, String>()
        for (id in roots) {
            queue.add(id)
            owner[id] = id
        }
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val row = checkNotNull(rows[node]) { stale }
            check(result.put(node, row) == null) { stale }
            check(row.optString("kind", "folder") in setOf("folder", "topic", "cloze") &&
                row.isNull("sourceId") && row.isNull("anchor") && !row.optBoolean("readingPointsProtected") &&
                (row.contentFields()["tags"] as? List<*>)?.contains("hold") != true) { blocked }
            for (child in children[node].orEmpty()) {
                check(owner.put(child, owner.getValue(node)) == null) { stale }
                queue.add(child)
            }
        }
        for (row in rows.values) check(listOf("sourceId", "systemParentId").none {
            (row.opt(it) as? String) in result
        }) { blocked }
        for (key in listOf("relations", "prerequisites")) {
            check(runCatching { NewCards.checkReferences(root.getJSONArray(key), result.keys) }.isSuccess) { blocked }
        }
        check(result.keys.containsAll(selected) && (!exact || result.keys == selected)) { stale }
        return Scope(result, roots, owner)
    }

    fun previewBatch(db: Db, selected: JSONArray): JSONObject {
        if (db.getKv("desktop_restore") == null) return JSONObject().put("bound", false)
        val scope = members(JSONObject(db.loadSnapshot()), ids(selected), true)
        val heads = JSONObject(checkNotNull(db.getKv("content_heads")) { stale })
        return JSONObject().put("bound", true).put("selected", selected).put("count", scope.nodes.size)
            .put("branches", scope.roots.size)
            .put("batch", BoundTrash.digest(scope.nodes.keys.map { heads.getString(it) }))
    }

    fun preview(db: Db, id: String): JSONObject {
        if (db.getKv("desktop_restore") == null) return JSONObject().put("bound", false)
        val nodes = members(JSONObject(db.loadSnapshot()), setOf(id), false).nodes
        val root = nodes.getValue(id)
        if (nodes.size == 1 && root.optString("kind") in setOf("topic", "cloze")) return BoundDelete.preview(db, id)
        val heads = JSONObject(checkNotNull(db.getKv("content_heads")) { stale })
        return JSONObject().put("id", id).put("title", root.getString("title")).put("bound", true)
            .put("count", nodes.size).put("batch", BoundTrash.digest(nodes.keys.map { heads.getString(it) }))
    }

    fun apply(db: Db, selected: JSONObject, client: SyncClient, send: (JSONObject) -> JSONObject,
              ensureAsset: (String) -> Unit) {
        val selection = selected.optJSONArray("selected")
        val snapshot = db.loadSnapshot()
        val root = JSONObject(snapshot)
        val scope = if (selection != null) members(root, ids(selection), true)
            else members(root, setOf(selected.getString("id")), false)
        val nodes = scope.nodes
        val id = scope.roots.first()
        if (selection == null) check(nodes.getValue(id).getString("title") == selected.getString("title")) { stale }
        else check(scope.roots.size == selected.getInt("branches")) { stale }
        val raw = checkNotNull(db.getKv("desktop_restore")) { stale }
        val binding = JSONObject(raw)
        val trash = binding.optJSONObject("trash") ?: JSONObject()
        val bases = checkNotNull(db.getKv("content_heads")) { stale }
        val heads = JSONObject(bases)
        check(db.pendingOps().isEmpty()) { "请先同步待发记录。" }
        check(nodes.size == selected.getInt("count") &&
            BoundTrash.digest(nodes.keys.map { heads.getString(it) }) == selected.getString("batch")) { stale }
        val versions = client.pullContentVersions()
        val latest = ContentChecks.heads(versions).filter { it.node in nodes }
        check(latest.map { it.node }.toSet() == nodes.keys && latest.size == nodes.size) { stale }
        val retry = latest.all { it.value == null && it.parents == listOf(heads.getString(it.node)) }
        check(retry || latest.all { it.id == heads.getString(it.node) && it.value != null }) { stale }
        val deleted = if (retry) latest.mapTo(hashSetOf()) { it.id } else emptySet()
        val before = db.prepareContent(versions.filterNot { it.id in deleted }, false, ensureAsset)
        check(before.snapshot == snapshot && before.bases == bases &&
            before.plans.all { !it.insert && !it.update && heads.optString(it.head.node) == it.head.id }) { stale }
        val plans = before.plans.associateBy { it.head.node }
        val histories = BoundTrash.histories(db, nodes.keys.toList())
        val items = JSONArray()
        for ((node, card) in nodes) {
            val old = plans.getValue(node).head
            val value = checkNotNull(old.value) { stale }
            check(!trash.has(node)) { stale }
            val row = JSONObject().put("card", card).put("kind", value["kind"])
                .put("parentId", value["parentId"] ?: JSONObject.NULL)
            if (value["kind"] != "folder") row.put("seed", JSONObject(checkNotNull(value["todoStart"] as? Map<*, *>) { blocked }))
            val owner = scope.owner.getValue(node)
            if (node != owner) row.put("trashBatchRoot", owner)
            DesktopTrash.recover(old, row, card.optString("folderId"), emptySet())
            trash.put(node, row)
            items.put(JSONObject().put("id", node).put("version", old.id).put("historyDigest", histories.getValue(node)))
        }
        fun unchanged() = db.loadSnapshot() == snapshot && db.getKv("content_heads") == bases &&
            db.getKv("desktop_restore") == raw && db.pendingOps().isEmpty()
        check(unchanged()) { stale }
        val target: Any = if (selection == null) id else JSONArray(scope.roots)
        val receipt = send(JSONObject().put("node", target).put("items", items))
        check(receipt.optString("reason") != "editing") { "桌面正在编辑整枝中的项目，请结束编辑后重试。" }
        check(receipt.optInt("count") == nodes.size) { uncertain }
        val stamps = mutableMapOf<String, Long>()
        if (selection == null) {
            check(receipt.optString("deleted") == id && receipt.optLong("deletedAt", -1) >= 0) { uncertain }
            stamps[id] = receipt.getLong("deletedAt")
        } else {
            val branches = checkNotNull(receipt.optJSONArray("branches")) { uncertain }
            val counts = scope.owner.values.groupingBy { it }.eachCount()
            check(branches.length() == counts.size) { uncertain }
            for (i in 0 until branches.length()) {
                val branch = branches.getJSONObject(i)
                val owner = branch.getString("root")
                val stamp = branch.getLong("deletedAt")
                check(stamp >= 0 && counts[owner] == branch.getInt("count") && stamps.put(owner, stamp) == null) { uncertain }
            }
        }
        val confirmed = ContentChecks.heads(client.pullContentVersions()).filter { it.node in nodes }
        check(confirmed.size == nodes.size && confirmed.map { it.node }.toSet() == nodes.keys) { uncertain }
        for (head in confirmed) {
            check(head.value == null && head.parents == listOf(heads.getString(head.node))) { uncertain }
            trash.getJSONObject(head.node).put("version", head.id).put("deletedAt", stamps.getValue(scope.owner.getValue(head.node)))
            heads.remove(head.node)
        }
        binding.put("trash", trash)
        for (key in listOf("cards", "folders")) {
            val rows = root.getJSONArray(key)
            root.put(key, JSONArray().apply {
                for (i in 0 until rows.length()) if (rows.getJSONObject(i).getString("id") !in nodes) put(rows.getJSONObject(i))
            })
        }
        client.checkGrant()
        val sql = db.writableDatabase
        sql.beginTransaction()
        try {
            check(unchanged() && BoundTrash.histories(db, nodes.keys.toList()) == histories) { uncertain }
            db.saveSnapshot(root.toString())
            db.setKv("content_heads", heads.toString())
            db.setKv("desktop_restore", binding.toString())
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
        }
    }
}
