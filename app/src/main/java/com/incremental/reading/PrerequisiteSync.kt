package com.incremental.reading

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** 只处理手动必修。事件中依赖卡在前，安卓快照及环检测以先修卡在前。 */
internal object PrerequisiteSync {
    private fun key(a: String, b: String): String {
        check(a != b && a.isNotBlank() && b.isNotBlank() && '|' !in a && '|' !in b)
        return "$a|$b"
    }

    fun record(heads: JSONObject, a: String, b: String, state: String, payload: JSONObject, at: Long, id: String) {
        val slot = key(a, b)
        check(at in 0L..9007199254740991L)
        val raw = when (state) {
            "on" -> {
                check(payload.length() == 4 && payload.get("mode") == "require" && payload.get("origin") == "manual" &&
                    PrerequisiteAnchors.fields.all(payload::has))
                val dependent = PrerequisiteAnchors.encode(payload, "dependentAnchor")
                val pre = PrerequisiteAnchors.encode(payload, "prerequisiteAnchor")
                """{"mode":"require","origin":"manual","dependentAnchor":$dependent,"prerequisiteAnchor":$pre}"""
            }
            "off" -> {
                check(payload.length() == 0)
                "{}"
            }
            else -> error("先修状态无效。")
        }
        val parts = listOf("prerequisite", a, b, state).map(ContentChecks::quote) + raw + at.toString()
        val hash = MessageDigest.getInstance("SHA-256").digest(parts.joinToString(",", "[", "]").toByteArray())
        check(id == "memory:" + hash.joinToString("") { "%02x".format(it.toInt() and 255) }) { "先修事件摘要不一致。" }
        val prior = heads.optJSONObject(slot)
        check(prior == null || at > prior.getLong("at") || at == prior.getLong("at") && id > prior.getString("id")) {
            "先修事件早于已确认记录。"
        }
        val head = JSONObject().put("at", at).put("id", id).put("active", state == "on")
        heads.put(slot, PrerequisiteAnchors.copy(payload, head))
    }

    fun checkDependencies(required: Set<Pair<String, String>>) {
        val next = required.groupBy({ it.first }, { it.second })
        val degree = required.groupingBy { it.second }.eachCount().toMutableMap()
        val queue = ArrayDeque(next.keys.filterNot { it in degree })
        while (queue.isNotEmpty()) {
            for (id in next[queue.removeFirst()].orEmpty()) {
                val left = degree.getValue(id) - 1
                if (left == 0) {
                    degree.remove(id)
                    queue.add(id)
                } else degree[id] = left
            }
        }
        check(degree.isEmpty()) { "手动先修存在循环。" }
    }

    fun apply(ops: List<JSONObject>, root: JSONObject, binding: JSONObject): Boolean {
        val changes = ops.filter { it.opt("kind") == "memory" && it.opt("action") == "prerequisite" }
        if (changes.isEmpty()) return false
        val heads = binding.getJSONObject("prerequisiteHeads")
        val rows = root.getJSONArray("cards")
        val cards = (0 until rows.length()).map { rows.getJSONObject(it) }
            .filter { it.get("kind") == "cloze" }.mapTo(hashSetOf()) { it.getString("id") }
        val local = root.getJSONArray("prerequisites")
        val required = linkedMapOf<Pair<String, String>, JSONObject>()
        for (i in 0 until local.length()) {
            val row = local.getJSONObject(i)
            val a = row.get("dependentId") as String
            val b = row.get("prerequisiteId") as String
            check(a in cards && b in cards && row.length() == 2 + PrerequisiteAnchors.fields.count(row::has) &&
                required.put(b to a, row) == null)
        }
        for (op in changes.sortedWith(compareBy<JSONObject> { it.getLong("reviewedAt") }.thenBy { it.getString("id") })) {
            val edge = JSONObject(op.get("afterState") as String)
            val a = edge.get("a") as String
            val b = edge.get("b") as String
            val time = op.get("reviewedAt")
            check(edge.length() == 5 && edge.get("scope") == "prerequisite" && op.get("nodeId") == a &&
                a in cards && b in cards && (time is Long || time is Int) && op.get("undoneAt") === JSONObject.NULL &&
                op.get("beforeState") == "{}" && op.get("details") == "{}")
            val prior = heads.optJSONObject(key(a, b))
            val current = required[b to a]
            check(if (prior?.getBoolean("active") == true) current != null && PrerequisiteAnchors.fields.all {
                PrerequisiteAnchors.encode(current, it) == PrerequisiteAnchors.encode(prior, it)
            } else current == null) {
                "本机先修已变化，保留双方内容。"
            }
            val state = edge.get("state") as String
            val id = op.get("id") as String
            record(heads, a, b, state, edge.getJSONObject("payload"), op.getLong("reviewedAt"), id)
            if (state == "off") required.remove(b to a) else {
                val row = JSONObject().put("prerequisiteId", b).put("dependentId", a)
                required[b to a] = PrerequisiteAnchors.copy(edge.getJSONObject("payload"), row)
            }
            binding.getJSONArray("deckEvents").put(id)
            op.put("scope", "prerequisite")
        }
        checkDependencies(required.keys)
        root.put("prerequisites", JSONArray(required.values.toList()))
        return true
    }
}
