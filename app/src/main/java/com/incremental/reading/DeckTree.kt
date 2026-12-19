package com.incremental.reading

import org.json.JSONObject

/** 快照与重连共用同一套父链校验，避免递归遍历深层牌组。 */
internal object DeckTree {
    const val standard = "review-deck:default"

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
