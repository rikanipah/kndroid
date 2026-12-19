package com.incremental.reading

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** 关联以有序端点区分方向。删除也保留时间和编号，防止旧事件复活。 */
internal object RelationSync {
    private fun key(a: String, b: String): String {
        check(a != b && a.isNotBlank() && b.isNotBlank() && '|' !in a && '|' !in b)
        return "$a|$b"
    }

    fun record(index: JSONObject, a: String, b: String, state: String, payload: JSONObject, at: Long, id: String) {
        val slot = key(a, b)
        check(state in setOf("on", "off") && payload.get("kind") == "related" &&
            at in 0L..9007199254740991L)
        val reverse = a > b
        val active = state == "on"
        val extra = RelationAnchor.suffix(payload, a, b)
        check(active || extra.isEmpty())
        check(payload.length() == (if (extra.isEmpty()) 1 else 3) + (if (reverse) 1 else 0) + (if (active) 1 else 0))
        val role = if (active) payload.get("role") else JSONObject.NULL
        check(role === JSONObject.NULL || role in setOf("parent", "child", "sibling"))
        if (reverse) check(payload.get("reverseSlot") == true)
        val raw = """{"kind":"related"""" +
            (if (active) ""","role":""" + (if (role is String) ContentChecks.quote(role) else "null") else "") +
            (if (reverse) ""","reverseSlot":true""" else "") + extra + "}"
        val parts = listOf("relation", a, b, state).map(ContentChecks::quote) + raw + at.toString()
        val hash = MessageDigest.getInstance("SHA-256").digest(parts.joinToString(",", "[", "]").toByteArray())
        check(id == "memory:" + hash.joinToString("") { "%02x".format(it.toInt() and 255) }) { "关系事件摘要不一致。" }
        val old = index.optJSONObject(slot)
        check(old == null || at > old.getLong("at") || at == old.getLong("at") && id > old.getString("id")) {
            "关联事件早于已确认记录。"
        }
        val head = JSONObject().put("at", at).put("id", id).put("active", active).put("role", role)
        RelationAnchor.copy(payload, head)
        index.put(slot, head)
    }

    fun apply(ops: List<JSONObject>, root: JSONObject, binding: JSONObject): Boolean {
        val changes = ops.filter { it.opt("kind") == "memory" && it.opt("action") == "relation" }
        if (changes.isEmpty()) return false
        val index = binding.getJSONObject("relationHeads")
        val cards = root.getJSONArray("cards")
        val ids = (0 until cards.length()).mapTo(hashSetOf()) { cards.getJSONObject(it).getString("id") }
        val rows = root.getJSONArray("relations")
        val links = linkedMapOf<String, JSONObject>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val slot = key(row.getString("parentId"), row.getString("childId"))
            check(links.put(slot, row) == null)
        }
        for (op in changes.sortedWith(compareBy<JSONObject> { it.getLong("reviewedAt") }.thenBy { it.getString("id") })) {
            val edge = JSONObject(op.get("afterState") as String)
            val a = edge.get("a") as String
            val b = edge.get("b") as String
            val time = op.get("reviewedAt")
            check(edge.length() == 5 && edge.get("scope") == "relation" && op.get("nodeId") == a &&
                a in ids && b in ids && (time is Long || time is Int) && op.get("undoneAt") === JSONObject.NULL &&
                op.get("beforeState") == "{}" && op.get("details") == "{}")
            val slot = key(a, b)
            val prior = index.optJSONObject(slot)
            val local = links[slot]
            check(if (prior?.getBoolean("active") == true) {
                local != null && local.get("kind") == "related" &&
                    RelationAnchor.suffix(local, a, b) == RelationAnchor.suffix(prior, a, b) &&
                    local.length() == (if (local.has("relatedRole")) 4 else 3) + (if (prior.has("sourceId")) 2 else 0) &&
                    (local.opt("relatedRole") ?: JSONObject.NULL) == prior.get("role")
            } else local == null) { "本机关联已变化，保留双方内容。" }
            val payload = edge.getJSONObject("payload")
            val state = edge.get("state") as String
            val id = op.get("id") as String
            record(index, a, b, state, payload, op.getLong("reviewedAt"), id)
            if (state == "off") links.remove(slot)
            else {
                val row = JSONObject().put("parentId", a).put("childId", b).put("kind", "related")
                if (!payload.isNull("role")) row.put("relatedRole", payload.get("role"))
                RelationAnchor.copy(payload, row)
                links[slot] = row
            }
            binding.getJSONArray("deckEvents").put(id)
            op.put("scope", "relation")
        }
        root.put("relations", JSONArray(links.values.toList()))
        return true
    }
}
