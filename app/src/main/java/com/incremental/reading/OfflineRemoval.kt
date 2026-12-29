package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 只处理待办树的物理父链。体系、复习区容器归属及历史排程保持原值。 */
internal object OfflineRemoval {
    private const val home = "folder:unfiled"
    private fun rows(array: JSONArray) = (0 until array.length()).map { array.getJSONObject(it) }
    private fun id(node: JSONObject) = node.get("id") as String
    private fun parent(node: JSONObject) = node.opt("parentId") as? String ?: node.opt("folderId") as? String

    // 变更文件夹归属时，子卡仍跟随父卡。嵌套文件夹的卡片保留自己的目录。
    private fun assign(node: JSONObject, target: JSONObject?, children: Map<String?, List<JSONObject>>) {
        node.put("parentId", target?.let(::id) ?: JSONObject.NULL)
        if (!node.has("kind")) return
        val folder = when {
            target == null -> home
            target.has("kind") -> target.getString("folderId")
            else -> id(target)
        }
        val pending = ArrayDeque<JSONObject>()
        val visited = hashSetOf<String>()
        pending.add(node)
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            check(visited.add(id(next))) { "卡片层级异常，未更改。" }
            next.put("folderId", folder)
            pending.addAll(children[id(next)].orEmpty().filter { it.has("kind") })
        }
    }

    private fun transform(raw: String, mutate: (JSONObject) -> Unit): String {
        val root = JSONObject(raw)
        mutate(root)
        val remaining = OfflineTrash.rows(root)
        OfflineTrash.followParents(root, remaining)
        OfflineTrash.checkParents(root, remaining)
        return root.toString()
    }

    // 批量只删选中的卡。按选中顺序提升直属子卡，保留逐张还原所需的位置，最后一次性提交。
    fun moveCards(raw: String, ids: JSONArray, now: Long): String {
        val selected = (0 until ids.length()).map { ids.get(it) as String }
        check(selected.isNotEmpty() && selected.toSet().size == selected.size) { "请选择不重复的卡片。" }
        return transform(raw) { root ->
            val cards = rows(root.getJSONArray("cards"))
            val active = cards.associateBy(::id).toMutableMap()
            val folders = rows(root.getJSONArray("folders")).mapTo(hashSetOf(), ::id)
            check(active.size == cards.size && selected.all { it in active && it !in folders }) {
                "所选卡片已变化，请刷新后重试。"
            }
            val hidden = OfflineTrash.rows(root)
            OfflineTrash.followParents(root, hidden)
            check(hidden.none { id(it) in active }) { "回收站存在重复编号，未删除。" }
            val checked = hashSetOf<String>()
            for (key in selected) {
                val path = hashSetOf<String>()
                var cur = key
                while (cur !in checked) {
                    val card = active[cur]
                    if (card == null) {
                        check(cur in folders) { "原父级缺失，未删除。" }
                        break
                    }
                    check(path.add(cur)) { "卡片层级异常，未删除。" }
                    val owner = checkNotNull(parent(card))
                    check(card.getString("folderId") == (active[owner]?.getString("folderId") ?: owner)) {
                        "卡片所属目录异常，未删除。"
                    }
                    cur = owner
                }
                checked.addAll(path)
            }
            val children = hashMapOf<String, MutableSet<String>>()
            for (card in cards) parent(card)?.let { children.getOrPut(it) { linkedSetOf() }.add(id(card)) }
            val deleted = JSONArray(hidden)
            val stamps = hidden.mapTo(hashSetOf()) { it.getLong("trashAt") }
            var at = now
            for (key in selected) {
                val card = checkNotNull(active.remove(key))
                val owner = checkNotNull(parent(card))
                val siblings = children.getValue(owner)
                siblings.remove(key)
                val promoted = JSONArray()
                for (child in children.remove(key).orEmpty()) {
                    active.getValue(child).put("parentId", owner)
                    siblings.add(child)
                    promoted.put(JSONObject().put("id", child).put("parentId", owner))
                }
                if (promoted.length() > 0) card.put("trashChildren", promoted)
                while (!stamps.add(at)) at++
                deleted.put(card.put("trashAt", at))
            }
            root.put("cards", JSONArray(active.values)).put("offlineTrash", deleted)
        }
    }

    fun move(raw: String, selected: String, single: Boolean, folder: Boolean, now: Long): String = transform(raw) { root ->
        val nodes = rows(root.getJSONArray("folders")) + rows(root.getJSONArray("cards"))
        val active = nodes.associateBy(::id)
        check(active.size == nodes.size && (selected != home || (folder && !single))) { "不能单删默认文件夹或删除重复编号。" }
        val first = checkNotNull(active[selected]) { "该项目已移动或删除。" }
        check(folder != first.has("kind")) { "项目类型已变化，请重新选择。" }
        val children = nodes.groupBy(::parent)
        val hidden = OfflineTrash.rows(root)
        OfflineTrash.followParents(root, hidden)
        val removed = linkedSetOf(selected)
        if (single) {
            val promoted = JSONArray()
            for (child in children[selected].orEmpty()) {
                val targetId = parent(first) ?: if (child.has("kind")) home else null
                val target = targetId?.let { checkNotNull(active[it]) { "原父级缺失，未删除。" } }
                assign(child, target, children)
                promoted.put(JSONObject().put("id", id(child)).put("parentId", targetId ?: JSONObject.NULL))
            }
            if (promoted.length() > 0) first.put("trashChildren", promoted)
        } else {
            val queue = ArrayDeque<String>()
            queue.add(selected)
            while (queue.isNotEmpty()) {
                for (child in children[queue.removeFirst()].orEmpty()) {
                    check(removed.add(id(child))) { "卡片层级异常，未删除。" }
                    queue.add(id(child))
                }
            }
        }
        check(hidden.none { id(it) in removed }) { "回收站存在重复编号，未删除。" }
        val deleted = JSONArray(hidden)
        val used = hidden.mapTo(hashSetOf()) { it.getLong("trashAt") }
        var stamp = now
        while (stamp in used) stamp++
        // 默认目录始终可用。批次标记与活动节点分开，后建的内容不会随撤销一起移动。
        if (selected == home) {
            check(parent(first) == null)
            removed.remove(home)
            // 兼容仅写过最后一次时间的旧快照。连续清空时保留每批的直属根。
            val previous = OfflineTrash.defaultEntry(root)?.getLong("trashAt")
            for (node in hidden) {
                if (parent(node) == home && node.getLong("trashAt") == previous) node.put("trashDefaultBranch", true)
            }
            for (node in children[home].orEmpty()) node.put("trashDefaultBranch", true)
            root.put("offlineDefaultTrashAt", stamp)
        }
        for (type in listOf("folders", "cards")) {
            val keep = JSONArray()
            for (node in rows(root.getJSONArray(type))) {
                if (id(node) in removed) deleted.put(node.put("trashAt", stamp)) else keep.put(node)
            }
            root.put(type, keep)
        }
        root.put("offlineTrash", deleted)
    }

    // 只接回仍在当初提升位置的直接子级。用户后来移走或删除的项目不受影响。
    fun reattach(node: JSONObject, active: Map<String, JSONObject>) {
        val moves = node.remove("trashChildren") as? JSONArray ?: return
        val children = active.values.groupBy(::parent)
        val seen = hashSetOf<String>()
        for (move in rows(moves)) {
            val child = active[id(move)] ?: continue
            check(seen.add(id(child)) && id(child) != home && (child.has("kind") || !node.has("kind")))
            if (parent(child) != (move.opt("parentId") as? String)) continue
            var ancestor = parent(node)
            val visited = hashSetOf<String>()
            while (ancestor != null) {
                check(ancestor != id(child) && visited.add(ancestor)) { "还原会造成循环层级，已停止。" }
                ancestor = active[ancestor]?.let(::parent)
            }
            assign(child, node, children)
        }
    }
}
