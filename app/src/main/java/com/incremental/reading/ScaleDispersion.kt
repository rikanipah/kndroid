package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/**
 * 牌组祖先路径层次打散：统一委托共享 Rust 核心 `kn-domain::dispersion::disperse_by_ancestor_path` 单次批量执行，
 * 零 Kotlin 端重复算法。
 */
internal fun dispersedReviewOrder(cards: List<QueueCand>, parents: Map<String, String?>): List<QueueCand> {
    val sorted = cards.sortedWith(compareBy({ it.retrievability }, { it.id }))
    if (sorted.size <= 2) return sorted

    val deckIndexById = HashMap<String, Int>()
    val deckPaths = JSONArray()
    val cardDecks = JSONArray()
    for (card in sorted) {
        val deckIdx = deckIndexById.getOrPut(card.deckId) {
            val seen = linkedSetOf<String>()
            var cur: String? = card.deckId
            while (cur != null && seen.add(cur)) cur = parents[cur]
            val arr = JSONArray()
            for (seg in seen.toList().asReversed()) arr.put(seg)
            val idx = deckPaths.length()
            deckPaths.put(arr)
            idx
        }
        cardDecks.put(deckIdx)
    }

    val order = CoreNative.callDomain(
        "disperseByAncestorPath",
        JSONObject().put("deckPaths", deckPaths).put("cardDecks", cardDecks),
    ) as? JSONArray ?: return sorted
    val result = ArrayList<QueueCand>(sorted.size)
    for (i in 0 until order.length()) {
        val idx = order.optInt(i, -1)
        if (idx in sorted.indices) result.add(sorted[idx])
    }
    return if (result.size == sorted.size) result else sorted
}
