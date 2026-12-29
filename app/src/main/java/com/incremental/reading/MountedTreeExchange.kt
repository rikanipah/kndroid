package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/**
 * 三分区整树同步：对齐桌面 `src/sync/tree-sync.ts`，纯判定/选择计划统一调用共享 Rust，
 * 本机基线与冲突经 `mobileTreeState*` 持久化，写入经 `mobileStructureApply` 单事务落盘。
 */
internal class MountedTreeExchange(
    private val post: (String, JSONObject) -> JSONObject,
    private val storage: (String, JSONObject) -> Any,
) {
    private val partitions = listOf("todo", "system", "memory")

    fun exchange(peerDeviceId: String): Int {
        check(peerDeviceId.isNotBlank()) { INVALID }
        val own = collect()
        val reply = post(STRUCTURE, JSONObject().put("peerDeviceId", peerDeviceId).put("trees", own))
        val remote = reply.opt("trees") as? JSONObject ?: throw IllegalStateException(INVALID)
        return applyExchange(peerDeviceId, remote)
    }

    private fun collect(): JSONObject =
        storage(OP_COLLECT, JSONObject()) as? JSONObject ?: throw IllegalStateException(INVALID)

    private fun stateGet(key: String): Any? {
        val result = storage(OP_GET, JSONObject().put("key", key)) as? JSONObject ?: throw IllegalStateException(INVALID)
        val value = result.opt("value")
        return if (value == null || value == JSONObject.NULL) null else value
    }

    private fun stateSet(key: String, value: Any) {
        storage(OP_SET, JSONObject().put("key", key).put("value", value))
    }

    private fun stateSetIfChanged(key: String, value: Any) {
        val previous = stateGet(key)
        val same = when {
            previous == null -> false
            previous is JSONObject && value is JSONObject -> previous.toString() == value.toString()
            previous is JSONArray && value is JSONArray -> previous.toString() == value.toString()
            else -> previous == value
        }
        if (!same) stateSet(key, value)
    }

    private fun trees(value: Any?): JSONObject {
        val out = JSONObject()
        for (partition in partitions) {
            val list = (value as? JSONObject)?.opt(partition) as? JSONArray ?: JSONArray()
            out.put(partition, list)
        }
        return out
    }

    private fun stripped(trees: JSONObject): JSONObject {
        val out = JSONObject()
        for (partition in partitions) {
            val list = trees.opt(partition) as? JSONArray ?: JSONArray()
            val nodes = JSONArray()
            for (i in 0 until list.length()) {
                val node = list.optJSONObject(i) ?: continue
                nodes.put(
                    JSONObject()
                        .put("id", node.optString("id"))
                        .put("parent", if (node.isNull("parent")) JSONObject.NULL else node.opt("parent"))
                        .put("order", node.optLong("order", 0))
                        .put("deleted", node.optBoolean("deleted", false)),
                )
            }
            out.put(partition, nodes)
        }
        return out
    }

    private fun metaById(local: JSONArray, remote: JSONArray): Map<String, JSONObject> {
        val map = LinkedHashMap<String, JSONObject>()
        for (source in listOf(remote, local)) {
            for (i in 0 until source.length()) {
                val node = source.optJSONObject(i) ?: continue
                map[node.optString("id")] = node
            }
        }
        return map
    }

    private fun enrichMerged(partition: String, merged: JSONArray, local: JSONArray, remote: JSONArray): JSONArray {
        val meta = metaById(local, remote)
        val mergedById = LinkedHashMap<String, JSONObject>()
        for (i in 0 until merged.length()) merged.optJSONObject(i)?.let { mergedById[it.optString("id")] = it }
        fun containerOf(id: String, seen: MutableSet<String>): Any {
            if (!seen.add(id)) return JSONObject.NULL
            val node = mergedById[id] ?: return JSONObject.NULL
            if (node.optBoolean("deleted", false)) return JSONObject.NULL
            val parentId = if (node.isNull("parent")) null else node.optString("parent").takeIf { it.isNotEmpty() }
            val parent = parentId?.let { mergedById[it] } ?: return JSONObject.NULL
            if (parent.optBoolean("deleted", false)) return JSONObject.NULL
            val parentMeta = meta[parentId]
            if (parentMeta?.optBoolean("isContainer", false) == true || partition == "memory") return parentId
            return containerOf(parentId, seen)
        }
        val out = JSONArray()
        for (i in 0 until merged.length()) {
            val node = merged.optJSONObject(i) ?: continue
            val id = node.optString("id")
            val info = meta[id]
            val isContainer = info?.optBoolean("isContainer", false) ?: false
            val deleted = node.optBoolean("deleted", false)
            out.put(
                JSONObject()
                    .put("id", id)
                    .put("parent", if (node.isNull("parent")) JSONObject.NULL else node.opt("parent"))
                    .put("order", node.optLong("order", 0))
                    .put("deleted", deleted)
                    .put("container", if (deleted || isContainer) JSONObject.NULL else containerOf(id, mutableSetOf()))
                    .put("isContainer", isContainer)
                    .put("kind", info?.optString("kind") ?: if (isContainer) "folder" else "material")
                    .put("title", info?.optString("title") ?: id),
            )
        }
        return out
    }

    private fun applySelection(partition: String, current: JSONArray, selected: JSONArray, allowRestore: Boolean = false): Int {
        val args = JSONObject().put("partition", partition).put("current", current).put("selected", selected)
        val plan = CoreNative.callDomain("planTreeSelection", args) as? JSONObject ?: throw IllegalStateException(INVALID)
        if (plan.opt("ok") != true) throw IllegalStateException("整树选择计划无效。")
        val raw = plan.opt("writes") as? JSONArray ?: throw IllegalStateException(INVALID)
        val writes = JSONArray()
        for (i in 0 until raw.length()) {
            val write = raw.optJSONObject(i) ?: continue
            // 自动交换不补建缺失卡片：正文与卡片生命周期由内容同步负责。
            if (!allowRestore && write.optString("type") in setOf("restoreCard", "deleteCard", "removeCard", "containerDelete")) continue
            writes.put(write)
        }
        if (writes.length() == 0) return 0
        val result = storage(OP_APPLY, JSONObject().put("writes", writes).put("now", System.currentTimeMillis()))
            as? JSONObject ?: throw IllegalStateException(INVALID)
        return result.optInt("applied", writes.length())
    }

    private fun conflicts(): JSONArray = stateGet(CONFLICTS) as? JSONArray ?: JSONArray()

    private fun saveConflicts(list: JSONArray) = stateSet(CONFLICTS, list)
    private fun saveConflictsIfChanged(list: JSONArray) = stateSetIfChanged(CONFLICTS, list)

    private fun removeConflicts(list: JSONArray, peer: String, partition: String?) {
        val kept = JSONArray()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val same = item.optString("peerDeviceId") == peer &&
                (partition == null || item.optString("partition") == partition)
            if (!same) kept.put(item)
        }
        // 以保留项覆盖原数组
        while (list.length() > 0) list.remove(0)
        for (i in 0 until kept.length()) list.put(kept.get(i))
    }

    fun applyExchange(peerDeviceId: String, remote: JSONObject): Int {
        val local = collect()
        val base = trees(stateGet(baseKey(peerDeviceId)))
        val plan = CoreNative.callDomain(
            "planTreeExchange",
            JSONObject().put("base", stripped(base)).put("local", stripped(local)).put("remote", stripped(remote)),
        ) as? JSONObject ?: throw IllegalStateException(INVALID)
        val list = conflicts()
        val parts = plan.optJSONArray("partitions") ?: throw IllegalStateException(INVALID)
        var applied = 0
        val nonConflict = mutableSetOf<String>()
        for (i in 0 until parts.length()) {
            val item = parts.optJSONObject(i) ?: throw IllegalStateException(INVALID)
            val partition = item.optString("partition")
            if (partition !in partitions) throw IllegalStateException(INVALID)
            removeConflicts(list, peerDeviceId, partition)
            val action = item.optString("exchange")
            if (action == "conflict") {
                list.put(
                    JSONObject()
                        .put("peerDeviceId", peerDeviceId)
                        .put("partition", partition)
                        .put("base", base.optJSONArray(partition) ?: JSONArray())
                        .put("local", local.optJSONArray(partition) ?: JSONArray())
                        .put("remote", remote.optJSONArray(partition) ?: JSONArray())
                        .put("diffMarks", item.optJSONArray("diffMarks") ?: JSONArray())
                        .put("issues", item.optJSONArray("issues") ?: JSONArray()),
                )
                continue
            }
            nonConflict.add(partition)
            val localNodes = local.optJSONArray(partition) ?: JSONArray()
            val remoteNodes = remote.optJSONArray(partition) ?: JSONArray()
            val selected = when (action) {
                "applyRemote" -> remoteNodes
                "applyMerged" -> item.optJSONArray("merged")?.let { enrichMerged(partition, it, localNodes, remoteNodes) }
                    ?: localNodes
                else -> localNodes
            }
            applied += applySelection(partition, localNodes, selected)
        }
        val after = collect()
        val nextBase = trees(base)
        for (partition in nonConflict) nextBase.put(partition, after.optJSONArray(partition) ?: JSONArray())
        stateSetIfChanged(baseKey(peerDeviceId), nextBase)
        saveConflictsIfChanged(list)
        return applied
    }

    fun list(peer: String? = null): JSONArray {
        val all = conflicts()
        if (peer == null) return all
        val out = JSONArray()
        for (i in 0 until all.length()) {
            val item = all.optJSONObject(i) ?: continue
            if (item.optString("peerDeviceId") == peer) out.put(item)
        }
        return out
    }

    fun resolve(peerDeviceId: String, partition: String, choice: String): JSONObject {
        check(partition in partitions && (choice == "local" || choice == "remote")) { INVALID }
        val list = conflicts()
        var found: JSONObject? = null
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optString("peerDeviceId") == peerDeviceId && item.optString("partition") == partition) found = item
        }
        val conflict = found ?: throw IllegalStateException("整树冲突不存在或已处理。")
        val local = collect()
        val selected = conflict.optJSONArray(if (choice == "local") "local" else "remote") ?: JSONArray()
        val applied = applySelection(partition, local.optJSONArray(partition) ?: JSONArray(), selected, allowRestore = true)
        val after = collect()
        val base = trees(stateGet(baseKey(peerDeviceId)))
        base.put(partition, after.optJSONArray(partition) ?: JSONArray())
        stateSetIfChanged(baseKey(peerDeviceId), base)
        removeConflicts(list, peerDeviceId, partition)
        saveConflicts(list)
        return JSONObject().put("applied", applied).put("trees", after)
    }

    companion object {
        fun bridgeList(json: String, expected: String, storage: (String, JSONObject) -> Any): String {
            val args = JSONObject(json)
            check(args.optString("storageSession") == expected) { "资料库已切换，请重新打开卡片。" }
            return MountedTreeExchange({ _, _ -> throw IllegalStateException(INVALID) }, storage).list().toString()
        }

        fun bridgeResolve(json: String, expected: String, storage: (String, JSONObject) -> Any): String {
            val args = JSONObject(json)
            check(args.optString("storageSession") == expected) { "资料库已切换，请重新打开卡片。" }
            val exchange = MountedTreeExchange({ _, _ -> throw IllegalStateException(INVALID) }, storage)
            return exchange.resolve(args.optString("peerDeviceId"), args.optString("partition"), args.optString("choice")).toString()
        }

        private const val STRUCTURE = "/sync/structure"
        private const val OP_COLLECT = "mobileStructureExchange"
        private const val OP_APPLY = "mobileStructureApply"
        private const val OP_GET = "mobileTreeStateGet"
        private const val OP_SET = "mobileTreeStateSet"
        private const val CONFLICTS = "syncTreeConflicts"
        private const val INVALID = "同步数据无效。"
        private fun baseKey(peer: String) = "syncTreeBase:$peer"
    }
}
