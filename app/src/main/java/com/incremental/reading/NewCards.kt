package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

internal object NewCards {
    fun checkReferences(value: Any, ids: Set<String>) {
        when (value) {
            is String -> check(value !in ids) { "新增卡片或文件夹编号在本机仍有引用，请先核对。" }
            is JSONArray -> for (i in 0 until value.length()) checkReferences(value.get(i), ids)
            is JSONObject -> for (raw in value.keys()) {
                val key = raw as String
                check(key !in ids) { "新增卡片或文件夹已有本机记录。" }
                checkReferences(value.get(key), ids)
            }
        }
    }

    // 预检和写事务从同一批已核对的内容版本建卡，避免体系事件先于卡片落入快照。
    fun stage(root: JSONObject, plans: List<ContentChecks.Plan>, binding: JSONObject?): Boolean {
        if (plans.none { it.insert }) return false
        if (binding != null) SystemTree.checkLocal(root, binding)
        val added = linkedMapOf<String, JSONObject>()
        add(root, added, plans)
        if (added.isEmpty() && plans.none { it.recovered != null }) return false
        val rows = root.getJSONArray("cards")
        for (i in 0 until rows.length()) check(rows.getJSONObject(i).getString("id") !in added)
        val recovered = plans.filter { it.recovered != null }
        val seeded = binding != null && SystemTree.seed(binding, added.filterKeys { id ->
            binding.optJSONObject("trash")?.has(id) != true
        }.values)
        for (card in added.values) rows.put(card)
        if (recovered.isNotEmpty()) DesktopTrash.reinstate(checkNotNull(binding), recovered)
        if (seeded || recovered.isNotEmpty()) SystemTree.checkLocal(root, checkNotNull(binding))
        return seeded || recovered.isNotEmpty()
    }

    // 先按首次排程建卡，同批阅读事件再从该状态顺序回放。
    fun add(root: JSONObject, cards: MutableMap<String, JSONObject>, plans: List<ContentChecks.Plan>) {
        for (plan in plans) {
            if (!plan.insert) continue
            val id = plan.head.node
            check(id !in cards)
            val value = checkNotNull(plan.head.value)
            if (value["kind"] == "folder") {
                val folders = if (root.has("folders")) root.getJSONArray("folders")
                    else JSONArray().also { root.put("folders", it) }
                folders.put(JSONObject().apply {
                    put("id", id)
                    put("parentId", value["parentId"] ?: JSONObject.NULL)
                    put("title", value["title"])
                    put("position", value["position"])
                })
                continue
            }
            if (plan.recovered != null) {
                cards[id] = JSONObject(plan.recovered)
                continue
            }
            val seed = value["todoStart"] as Map<*, *>
            val origin = seed["origin"] as Map<*, *>
            cards[id] = JSONObject().apply {
                put("id", id)
                for (key in listOf("kind", "title", "content", "answer", "position", "priority")) put(key, value[key])
                if (value["sourceId"] != null) {
                    put("sourceId", value["sourceId"])
                    put("anchor", (value["anchor"] as? SourceAnchor)?.snapshot() ?: JSONObject.NULL)
                }
                val parent = value["parentId"] as String
                val folder = plan.folderId ?: parent
                put("parentId", if (parent == folder) JSONObject.NULL else parent)
                put("folderId", folder)
                put("systemFolderId", JSONObject.NULL)
                put("revision", 1)
                put("deckId", "review-deck:default")
                put("enabled", false)
                put("stage", 0)
                put("dueAt", seed["due"])
                put("buriedUntil", 0)
                put("readingEnabled", true)
                put("readingDueAt", seed["due"])
                put("readingOrigin", JSONObject().apply {
                    for (key in listOf("read", "later", "sort", "paused", "pending")) put(key, origin[key])
                })
                put("readingReps", 0)
                put("readingIntervalMs", 0)
                put("readingLastAt", JSONObject.NULL)
                put("state", JSONObject())
                put("tags", JSONArray())
                put("lapses", 0)
            }
        }
    }
}

