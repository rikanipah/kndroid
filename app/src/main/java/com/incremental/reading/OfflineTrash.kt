package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 独立库只保存业务节点和原删除时间，不携带桌面配对信息或同步版本。 */
internal object OfflineTrash {
    private const val key = "offlineTrash"
    private const val home = "folder:unfiled"

    private fun items(rows: JSONArray) = (0 until rows.length()).map { rows.getJSONObject(it) }
    private fun id(node: JSONObject) = node.get("id") as String
    private fun parent(node: JSONObject) = node.opt("parentId") as? String ?: node.opt("folderId") as? String
    private fun stamp(node: JSONObject): Long {
        val at = node.get("trashAt")
        require(at is Long || at is Int)
        return node.getLong("trashAt").also { require(it in 0..8640000000000000L) }
    }

    fun defaultEntry(root: JSONObject): JSONObject? {
        if (!root.has("offlineDefaultTrashAt")) return null
        val folder = items(root.getJSONArray("folders")).single { id(it) == home }
        require(parent(folder) == null && !folder.has("kind"))
        return JSONObject().put("id", home).put("title", folder.getString("title"))
            .put("trashAt", root.get("offlineDefaultTrashAt")).also { stamp(it) }
    }

    fun keep(plan: PortableLibrary.Plan, deleted: JSONObject, defaultAt: Long?): PortableLibrary.Plan {
        val root = JSONObject(plan.snapshot)
        val hidden = JSONArray()
        for (type in listOf("folders", "cards")) {
            val live = JSONArray()
            for (node in items(root.optJSONArray(type) ?: JSONArray())) {
                val row = deleted.optJSONObject(id(node))
                if (row == null) live.put(node)
                else {
                    if (row.optBoolean("trashDefaultBranch")) node.put("trashDefaultBranch", true)
                    if (row.has("trashBatchRoot")) node.put("trashBatchRoot", row.getString("trashBatchRoot"))
                    row.optJSONArray("trashChildren")?.let { node.put("trashChildren", it) }
                    hidden.put(node.put("trashAt", row.getLong("deletedAt")))
                }
            }
            root.put(type, live)
        }
        require(hidden.length() == deleted.length())
        root.put(key, hidden)
        if (defaultAt != null) root.put("offlineDefaultTrashAt", defaultAt)
        return PortableLibrary.fromDesktop(plan.name, root.toString(), plan.grades, checkNotNull(plan.desktopPaths))
    }

    // 与活动节点一起核对编号、父链和附件。禁止从回收站注入同名节点。
    fun rows(root: JSONObject): List<JSONObject> {
        if (!root.has(key)) return emptyList()
        return items(root.getJSONArray(key)).onEach { node ->
            require(id(node) != home)
            stamp(node)
            if (node.has("kind")) {
                require(node.get("kind") in setOf("topic", "material", "cloze"))
                require(node.get("folderId") is String && node.get("content") is String && node.get("answer") is String)
            } else require(!node.has("folderId") && !node.has("content") && !node.has("answer"))
        }
    }

    fun checkParents(root: JSONObject, trash: List<JSONObject>) {
        val folders = items(root.getJSONArray("folders"))
        val cards = items(root.getJSONArray("cards"))
        if (trash.any { it.has("trashBatchRoot") }) batchRoots(root, trash)
        val hidden = trash.mapTo(hashSetOf(), ::id)
        val folderIds = (folders + trash.filterNot { it.has("kind") }).mapTo(hashSetOf(), ::id)
        val owners = (cards + trash.filter { it.has("kind") }).associate { id(it) to it.optString("folderId") }
        for (live in folders + cards) {
            require(parent(live) !in hidden && live.optString("folderId") !in hidden) { "上级仍在回收站。" }
        }
        for (node in trash) {
            val owner = parent(node)
            if (node.has("trashDefaultBranch")) {
                require(node.get("trashDefaultBranch") == true && owner == home &&
                    root.has("offlineDefaultTrashAt") && !node.has("trashChildren")) { "回收站默认目录批次异常。" }
            }
            if (node.has("kind")) {
                val folder = node.getString("folderId")
                require(folder in folderIds && (owner == folder || owners[owner] == folder)) { "回收站卡片所属目录异常。" }
            } else require(owner == null || owner in folderIds) { "回收站原目录缺失。" }
        }
    }

    // 仅在本机树操作中沿活动父卡向下更新。导入仍按原始数据严格验父链。
    fun followParents(root: JSONObject, trash: List<JSONObject>) {
        if (trash.isEmpty()) return
        val children = trash.filter { it.has("kind") }.groupBy(::parent)
        val queue = ArrayDeque(items(root.getJSONArray("cards")))
        val seen = hashSetOf<String>()
        while (queue.isNotEmpty()) {
            val card = queue.removeFirst()
            check(seen.add(id(card))) { "卡片层级异常，未更改。" }
            for (child in children[id(card)].orEmpty()) {
                child.put("folderId", card.getString("folderId"))
                queue.add(child)
            }
        }
    }

    // 桌面 trash.parent_id 记录整枝删除的根，物理父链另存。旧快照只记时间，沿同批父链推导。
    private fun batchRoots(root: JSONObject, trash: List<JSONObject>): Map<String, String> {
        val nodes = trash.associateBy(::id)
        check(nodes.size == trash.size)
        val marker = defaultEntry(root)?.let(::stamp)
        val roots = hashMapOf<String, String>()
        val batches = hashSetOf(home)
        for (item in trash) {
            val path = linkedSetOf<String>()
            var node = item
            while (!roots.containsKey(id(node))) {
                check(path.add(id(node))) { "回收站层级异常，未还原。" }
                val owner = parent(node)
                val above = nodes[owner]
                val fromDefault = owner == home && (node.optBoolean("trashDefaultBranch") || marker == stamp(node))
                if (node.has("trashBatchRoot")) {
                    val batch = node.get("trashBatchRoot") as String
                    check(batch != id(node) && owner != null && !fromDefault && !node.has("trashChildren"))
                    check(above == null || stamp(above) != stamp(node))
                    check(if (batch == home) marker != null && marker >= stamp(node)
                          else nodes[batch]?.let(::stamp) == stamp(node))
                    roots[id(node)] = batch
                } else if (fromDefault) roots[id(node)] = home
                else if (above == null || stamp(above) != stamp(node)) {
                    batches.add(id(node))
                    roots[id(node)] = id(node)
                } else node = above
            }
            val batch = roots.getValue(id(node))
            for (child in path) roots[child] = batch
        }
        check(roots.values.all { it in batches }) { "回收站批次异常。" }
        return roots
    }

    fun list(raw: String): JSONObject {
        val root = JSONObject(raw)
        val result = JSONArray()
        for (node in (listOfNotNull(defaultEntry(root)) + rows(root)).sortedByDescending(::stamp)) {
            result.put(JSONObject().put("id", id(node)).put("title", node.getString("title"))
                .put("kind", node.optString("kind", "folder")).put("deletedAt", stamp(node)))
        }
        return JSONObject().put("items", result)
    }

    fun restore(raw: String, selected: String, verify: (String) -> Boolean): String {
        val root = JSONObject(raw)
        val trash = rows(root)
        // 兼容旧版已移动父卡、回收站仍保存旧目录的快照。
        followParents(root, trash)
        val first = (if (selected == home) defaultEntry(root) else trash.singleOrNull { id(it) == selected })
            ?: error("该项目已不在回收站，请重新打开。")
        val roots = batchRoots(root, trash)
        val recovered = linkedSetOf(selected)
        if (!first.has("trashChildren")) for (node in trash) {
            val batch = roots.getValue(id(node))
            val owner = if (batch == id(node)) parent(node) else batch
            if (owner == selected) recovered.add(id(node))
        }
        val cards = root.getJSONArray("cards")
        val folders = root.getJSONArray("folders")
        val active = (items(cards) + items(folders)).associateBy(::id)
        if (selected == home) {
            recovered.remove(home)
            root.remove("offlineDefaultTrashAt")
        }
        check(recovered.none { it in active }) { "已有同编号的项目，未还原。" }
        // 单独恢复子项时，桌面会将父级仍被删除的项目放回默认目录。
        if (parent(first) != null && parent(first) !in active) {
            check(home in active) { "请先还原上级文件夹。" }
            first.put("parentId", if (first.has("kind")) JSONObject.NULL else home)
            if (first.has("kind")) for (node in trash) {
                if (id(node) in recovered && node.has("kind")) node.put("folderId", home)
            }
        }
        OfflineRemoval.reattach(first, active)
        val remaining = JSONArray()
        val restoredCards = JSONArray()
        for (node in trash) {
            if (id(node) !in recovered) {
                // 中间目录单独还原后，留下的下级仍由原删除根还原，不能跟着已还原目录走。
                val batch = roots.getValue(id(node))
                if (parent(node) in recovered && batch != id(node) && batch !in recovered)
                    node.put("trashBatchRoot", batch)
                remaining.put(node)
            } else {
                node.remove("trashBatchRoot")
                node.remove("trashAt")
                node.remove("trashDefaultBranch")
                node.remove("trashChildren")
                if (node.has("kind")) {
                    cards.put(node)
                    restoredCards.put(node)
                } else folders.put(node)
            }
        }
        if (remaining.length() == 0) root.remove(key) else root.put(key, remaining)
        val hidden = rows(root)
        followParents(root, hidden)
        checkParents(root, hidden)
        check(PortableLibrary.cardAssets(JSONObject().put("cards", restoredCards).toString()).all(verify)) {
            "附件缺失或损坏，请从含原件的备份恢复。"
        }
        return root.toString()
    }
}
