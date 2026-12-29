package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 双端先取快照，再按 kn-sync 给出的原始下标交换归零凭据。 */
internal class MountedSyncHistory(
    private val post: (String, JSONObject) -> JSONObject,
    private val storage: (String, JSONObject) -> Any,
) {
    data class Summary(val pulled: Int = 0, val pushed: Int = 0)

    private class Snapshot {
        val items = ArrayList<JSONObject>()
        val keys = JSONArray()

        fun append(page: JSONArray, more: Boolean) {
            check(page.length() <= PAGE) { INVALID }
            val encoded = JSONArray()
            for (i in 0 until page.length()) {
                val item = page.getJSONObject(i)
                items.add(item)
                encoded.put(item.toString())
            }
            val indexed = CoreNative.callDomain("indexClearReceiptPage",
                JSONObject().put("items", encoded).put("more", more)) as JSONArray
            for (i in 0 until indexed.length()) keys.put(indexed.getJSONArray(i))
        }

        fun transfer(batches: JSONArray, send: (JSONArray) -> Int): Int {
            var count = 0
            for (i in 0 until batches.length()) {
                val indices = batches.getJSONArray(i)
                val batch = JSONArray()
                for (j in 0 until indices.length()) batch.put(items[indices.getInt(j)])
                count += send(batch)
            }
            return count
        }
    }

    fun exchange(kind: String): Summary {
        require(kind == MARKERS || kind == DECISIONS) { INVALID }
        val op = if (kind == MARKERS) OP_MARKERS_COLLECT else OP_DECISIONS_COLLECT
        val all = storage(op, JSONObject()) as? JSONArray ?: throw IllegalStateException(INVALID)
        val own = Snapshot()
        for (start in 0 until all.length() step PAGE) {
            val end = minOf(start + PAGE, all.length())
            val page = JSONArray()
            for (i in start until end) page.put(all.getJSONObject(i))
            own.append(page, end < all.length())
        }
        val remote = Snapshot()
        do {
            val input = JSONObject().put("kind", kind).put("offset", remote.items.size)
            val page = post("/sync/clear-history", JSONObject().put("exchange", input))
            val more = page.opt("more") as? Boolean ?: throw IllegalStateException(INVALID)
            remote.append(page.getJSONArray("items"), more)
        } while (more)
        val plan = CoreNative.callDomain("planClearReceiptExchange",
            JSONObject().put("kind", kind).put("own", own.keys).put("remote", remote.keys)) as JSONObject
        val pulled = remote.transfer(plan.getJSONArray("pull")) { applyLocal(kind, it) }
        val pushed = own.transfer(plan.getJSONArray("push")) { applyPeer(kind, it) }
        return Summary(pulled, pushed)
    }

    private fun applyLocal(kind: String, items: JSONArray): Int {
        val field = if (kind == MARKERS) "markers" else "decisions"
        val op = if (kind == MARKERS) OP_MARKERS_APPLY else OP_DECISIONS_APPLY
        val args = JSONObject().put(field, JSONArray(items.toString()))
        // Rust 归零裁决保留评价重放按UTC 核对学习日边界（对齐安卓其余 Rust 入口）。
        if (kind == DECISIONS) args.put("tz", java.time.ZoneId.of("UTC").id)
        val result = storage(op, args) as? JSONObject ?: throw IllegalStateException(INVALID)
        return applied(result)
    }

    private fun applyPeer(kind: String, items: JSONArray): Int {
        val exchange = JSONObject().put("kind", kind).put("items", JSONArray(items.toString()))
        return applied(post("/sync/clear-history", JSONObject().put("exchange", exchange)))
    }

    private fun applied(result: JSONObject): Int {
        val value = MountedSyncTransport.safeInteger(result.opt("applied"))
            ?.takeIf { it >= 0 && it <= Int.MAX_VALUE }
            ?: throw IllegalStateException(INVALID)
        return value.toInt()
    }

    companion object {
        const val MARKERS = "markers"
        const val DECISIONS = "decisions"
        const val OP_MARKERS_COLLECT = "mobileClearMarkersCollect"
        const val OP_MARKERS_APPLY = "mobileClearMarkersApply"
        const val OP_DECISIONS_COLLECT = "mobileClearDecisionsCollect"
        const val OP_DECISIONS_APPLY = "mobileClearDecisionsApply"
        const val PAGE = 64
        private const val INVALID = "同步数据无效。"
    }
}
