package com.incremental.reading

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** 一次合并桌面牌组的新增、改名、移动和删除。同批的父组与子组可能乱序抵达。 */
internal object DeckRename {
    private fun localRows(snapshot: JSONObject): Map<String, JSONObject> {
        val rows = snapshot.getJSONArray("decks")
        val local = (0 until rows.length()).map { rows.getJSONObject(it) }.associateBy { it.getString("id") }
        check(local.size == rows.length())
        return local
    }

    private fun verifyLocal(local: Map<String, JSONObject>, expected: JSONObject) {
        for (raw in expected.keys()) {
            val id = raw as String
            val row = local[id]
            val prior = expected.getJSONObject(id)
            if (prior.optBoolean("deleted")) {
                check(row == null) { "本机牌组已变化，保留双方内容。" }
                continue
            }
            check(row != null && listOf("title", "position", "parentId").all { row.get(it) == prior.get(it) }) {
                "本机牌组已变化，保留双方内容。"
            }
        }
    }

    fun checkLocal(snapshot: JSONObject, binding: JSONObject) {
        verifyLocal(localRows(snapshot), binding.getJSONObject("deckTitles"))
    }

    internal fun decode(op: JSONObject, prior: JSONObject?): JSONObject {
        val id = op.get("nodeId") as String
        val event = op.get("id") as String
        val edge = JSONObject(op.get("afterState") as String)
        val payload = edge.getJSONObject("payload")
        val time = op.get("reviewedAt")
        val at = op.getLong("reviewedAt")
        val state = edge.get("state") as String
        check(id.startsWith("review-deck:") && id.length > 12 && (time is Long || time is Int) &&
            at in 0L..9007199254740991L && op.get("undoneAt") === JSONObject.NULL &&
            op.get("beforeState") == "{}" && op.get("details") == "{}" &&
            edge.length() == 5 && edge.get("scope") == "review_deck" && op.get("action") == edge.get("scope") &&
            edge.get("a") == id && edge.get("b") == "__container__" && state in setOf("on", "off"))
        check(prior == null || at > prior.getLong("time") ||
            at == prior.getLong("time") && prior.has("event") && event > prior.getString("event")) {
            "牌组事件已过期。"
        }
        val raw = if (state == "off") {
            check(payload.length() == 0)
            "{}"
        } else encodeTitle(id, payload)
        val parts = listOf("review_deck", id, "__container__", state).map(ContentChecks::quote) + raw + at.toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(parts.joinToString(",", "[", "]").toByteArray())
        check(event == "memory:" + digest.joinToString("") { "%02x".format(it.toInt() and 255) }) {
            "牌组事件摘要不一致。"
        }
        op.put("scope", "review_deck")
        return if (state == "off") DeckTree.deletedHead(id, prior, at, event)
            else JSONObject(raw).put("time", at).put("event", event)
    }

    private fun encodeTitle(id: String, payload: JSONObject): String {
        val title = payload.get("title") as String
        val pos = payload.get("position")
        val position = payload.getLong("position")
        val parentId = payload.get("parentId")
        check(title.isNotBlank() && payload.length() == 3 && (pos is Int || pos is Long) &&
            (parentId === JSONObject.NULL || parentId is String && parentId != id) &&
            (if (id == DeckTree.standard) parentId === JSONObject.NULL && position == -999999L
             else position in -999998L..9007199254740991L)) { "牌组变更不完整，已停止同步。" }
        val parent = if (parentId === JSONObject.NULL) "null" else ContentChecks.quote(parentId as String)
        return """{"title":""" + ContentChecks.quote(title) + ""","parentId":""" + parent +
            ""","position":""" + position + "}"
    }

    fun apply(ops: List<JSONObject>, root: JSONObject, binding: JSONObject,
              removed: MutableSet<String> = hashSetOf()): Boolean {
        val changes = ops.filter { it.get("kind") == "memory" &&
            it.opt("action") !in setOf("relation", "prerequisite", "review_deck_card") }
        if (changes.isEmpty()) return false
        val titles = binding.getJSONObject("deckTitles")
        val local = localRows(root)
        verifyLocal(local, titles)
        check(local.keys.all { it == DeckTree.standard || titles.has(it) }) { "本机牌组已变化，保留双方内容。" }
        val merged = local.toMutableMap()
        val latest = linkedMapOf<String, JSONObject>()
        val parents = hashSetOf<String>()
        for (op in changes.sortedWith(compareBy<JSONObject> { it.getLong("reviewedAt") }.thenBy { it.getString("id") })) {
            val id = op.get("nodeId") as String
            val previous = latest[id] ?: titles.optJSONObject(id)
            check(previous != null || id !in local) { "缺少原牌组凭据，保留双方内容。" }
            val change = decode(op, previous)
            if (!change.isNull("parentId")) parents.add(change.getString("parentId"))
            latest[id] = change
        }
        for ((id, change) in latest) {
            if (change.optBoolean("deleted")) {
                merged.remove(id)
                removed.add(id)
                continue
            }
            val row = local[id]?.let { JSONObject(it.toString()) } ?: JSONObject().put("id", id)
            merged[id] = row.put("parentId", change.get("parentId")).put("title", change.get("title"))
                .put("position", change.get("position"))
        }
        check(parents.all { it in merged || it in removed || titles.optJSONObject(it)?.optBoolean("deleted") == true }) { "上级牌组不存在。" }
        DeckTree.validate(merged)
        val ordered = merged.values.sortedWith(compareBy<JSONObject> { it.getLong("position") }.thenBy { it.getString("id") })
        root.put("decks", JSONArray(ordered))
        for ((id, change) in latest) titles.put(id, change)
        for (op in changes) binding.getJSONArray("deckEvents").put(op.get("id"))
        return true
    }
}
