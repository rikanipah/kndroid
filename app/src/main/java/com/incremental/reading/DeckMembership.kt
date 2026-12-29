package com.incremental.reading

import java.security.MessageDigest
import org.json.JSONObject

/** 仅接受已回溯的复习卡在现有牌组之间移动。预检和事务提交使用同一套校验。 */
internal object DeckMembership {
    fun verifiedTarget(op: JSONObject): String {
        val edge = JSONObject(op.get("afterState") as String)
        val node = op.get("nodeId") as String
        check(op.get("kind") == "memory" && op.get("action") == "review_deck_card")
        val id = op.get("id") as String
        val time = op.get("reviewedAt")
        val at = op.getLong("reviewedAt")
        val payload = edge.getJSONObject("payload")
        val target = payload.get("containerId") as String
        check(edge.length() == 5 && edge.get("scope") == "review_deck_card" && edge.get("a") == node &&
            edge.get("b") == "__membership__" && edge.get("state") == "on" && payload.length() == 1 &&
            (time is Int || time is Long) && at in 0L..9007199254740991L &&
            op.get("undoneAt") === JSONObject.NULL && op.get("beforeState") == "{}" && op.get("details") == "{}")
        val raw = """{"containerId":""" + ContentChecks.quote(target) + "}"
        val parts = listOf("review_deck_card", node, "__membership__", "on").map(ContentChecks::quote) +
            raw + at.toString()
        val hash = MessageDigest.getInstance("SHA-256").digest(parts.joinToString(",", "[", "]").toByteArray())
        check(id == "memory:" + hash.joinToString("") { "%02x".format(it.toInt() and 255) }) {
            "牌组归属事件摘要不一致。"
        }
        return target
    }

    fun apply(ops: List<JSONObject>, root: JSONObject, binding: JSONObject, removed: Set<String> = emptySet()): Boolean {
        val changes = ops.filter { it.opt("kind") == "memory" && it.opt("action") == "review_deck_card" }
        if (changes.isEmpty()) return false
        val index = checkNotNull(binding.optJSONObject("deckMemberships")) { "缺少原牌组归属，请先核对回溯记录。" }
        val cards = root.getJSONArray("cards")
        val byId = (0 until cards.length()).map { cards.getJSONObject(it) }.associateBy { it.getString("id") }
        val decks = root.getJSONArray("decks")
        val available = (0 until decks.length()).mapTo(hashSetOf()) { decks.getJSONObject(it).getString("id") }
        check(byId.size == cards.length() && available.size == decks.length())
        val titles = binding.getJSONObject("deckTitles")
        fun known(id: String) = id in available && (id == "review-deck:default" || titles.has(id))
        for (op in changes.sortedWith(compareBy<JSONObject> { it.getLong("reviewedAt") }.thenBy { it.getString("id") })) {
            val node = op.get("nodeId") as String
            val card = byId.getValue(node)
            val prior = index.getJSONObject(node)
            val old = prior.getString("deck")
            check(card.get("kind") == "cloze" && card.get("deckId") == old && (known(old) || old in removed)) {
                "本机复习卡归属已变化，保留双方内容。"
            }
            val id = op.getString("id")
            val at = op.getLong("reviewedAt")
            val target = verifiedTarget(op)
            check(known(target)) { "牌组归属目标不存在。" }
            check(at > prior.getLong("at") || at == prior.getLong("at") && id > prior.getString("event")) {
                "牌组归属事件已过期。"
            }
            op.put("scope", "review_deck_card")
            card.put("deckId", target)
            prior.put("deck", target).put("at", at).put("event", id)
            binding.getJSONArray("deckEvents").put(id)
        }
        return true
    }
}
