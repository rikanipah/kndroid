package com.incremental.reading

import org.json.JSONObject

/** 快照与重连共用同一套父链校验，避免递归遍历深层牌组。 */
internal object DeckTree {
    const val standard = "review-deck:default"

    // 普通同步没有回溯凭据。只确认已存在且摘要、上级、名称、顺序、卡片归属全部一致的记录。
    fun verifiedContainers(ops: List<JSONObject>, snapshot: String?): List<JSONObject> {
        val root by lazy { JSONObject(checkNotNull(snapshot)) }
        fun index(key: String): Map<String, JSONObject> {
            val rows = root.getJSONArray(key)
            return (0 until rows.length()).map { rows.getJSONObject(it) }.associateBy { it.getString("id") }
                .also { check(it.size == rows.length()) }
        }
        val cards by lazy { index("cards") }
        val decks by lazy { index("decks").also { validate(it) } }
        val systems by lazy { index("systemFolders") }
        val confirmed = mutableSetOf<String>()
        val memberships = mutableSetOf<String>()
        val remaining = ops.filterNot { op ->
            if (op.opt("kind") != "memory") return@filterNot false
            val id = op.getString("nodeId")
            when (op.opt("action")) {
                "review_deck_card" -> {
                    val target = DeckMembership.verifiedTarget(op)
                    val card = cards.getValue(id)
                    check(card.get("deckId") == target && (card.get("kind") == "cloze" ||
                        (card.optJSONObject("state")?.length() ?: 0) > 0)) {
                        "两端卡片的牌组归属不同，已保留本机内容。"
                    }
                    memberships.add(target)
                    return@filterNot true
                }
                "review_deck" -> confirmed.add(id)
                "system_folder" -> check(id == SystemTree.standard)
                else -> return@filterNot false
            }
            val edge = JSONObject(op.get("afterState") as String)
            val payload = edge.getJSONObject("payload")
            check(edge.get("a") == id && edge.get("state") == "on" && edge.get("b") == "__container__" &&
                edge.length() == 5 && edge.get("scope") == op.get("action") &&
                op.get("beforeState") == "{}" && op.get("details") == "{}" && op.get("undoneAt") === JSONObject.NULL)
            if (op.get("action") == "review_deck") DeckRename.decode(JSONObject(op.toString()), null)
            else {
                check(op.get("action") == "system_folder" && op.get("reviewedAt") is Number)
                SystemTree().record("system_folder", id, "__container__", "on", payload,
                    ReviewReplay.millis(op.get("reviewedAt")), op.getString("id"))
            }
            val local = if (id == SystemTree.standard) systems.getValue(id) else decks.getValue(id)
            check(listOf("title", "parentId", "position").all { local.get(it) == payload.get(it) }) {
                "两端目录不一致，已保留本机内容。"
            }
            true
        }
        check(confirmed.containsAll(memberships) && confirmed.all { id ->
            val parent = decks.getValue(id).opt("parentId")
            parent === JSONObject.NULL || parent is String && parent in confirmed
        }) { "缺少完整的牌组归属或上级记录。" }
        return remaining
    }

    fun deletedHead(id: String, prior: JSONObject?, time: Long, event: String): JSONObject {
        check(id != standard && prior != null && !prior.optBoolean("deleted")) { "缺少删除前的牌组凭据。" }
        return JSONObject(prior.toString()).put("time", time).put("event", event).put("deleted", true)
    }

    // 在预检副本或写事务内同时处理牌组和归属，不根据删除事件猜测卡片去向。
    fun merge(ops: List<JSONObject>, root: JSONObject, binding: JSONObject): Boolean {
        val removed = hashSetOf<String>()
        val (system, other) = ops.partition(SystemTree::handles)
        val systemChanged = SystemTree.merge(system, root, binding)
        val changed = DeckRename.apply(other, root, binding, removed)
        val moved = DeckMembership.apply(ops, root, binding, removed)
        if (removed.isNotEmpty()) {
            val cards = root.getJSONArray("cards")
            val settings = if (root.has("deckSettings")) root.getJSONObject("deckSettings") else null
            check(removed.none { settings?.has(it) == true }) { "本机牌组含自定义设置，已停止同步。" }
            for (i in 0 until cards.length()) {
                check(cards.getJSONObject(i).optString("deckId") !in removed) { "删除牌组缺少卡片移出记录。" }
            }
            val members = binding.getJSONObject("deckMemberships")
            for (key in members.keys()) {
                check(members.getJSONObject(key as String).getString("deck") !in removed) { "删除牌组缺少卡片移出记录。" }
            }
        }
        return changed || moved || systemChanged
    }

    fun validate(decks: Map<String, JSONObject>) {
        check(standard in decks)
        val verified = hashSetOf<String>()
        for (id in decks.keys) {
            val path = hashSetOf<String>()
            var cursor: String? = id
            while (cursor != null && cursor !in verified) {
                check(path.add(cursor)) { "牌组层级存在循环。" }
                val row = checkNotNull(decks[cursor]) { "上级牌组不存在。" }
                cursor = if (row.isNull("parentId")) null else row.getString("parentId")
            }
            verified.addAll(path)
        }
    }
}
