package com.incremental.reading

import org.json.JSONObject
import org.json.JSONArray

// 在 JVM 上与 Android JSON 实现一起运行，合成数据不连接真实资料库。
fun main() {
    fun reject(block: () -> Unit) = check(runCatching(block).isFailure)
    val p = SyncProtocol
    val scale = p.ASCENDING
    val card = JSONObject()
    val snapshot = JSONObject().put("cards", JSONArray().put(card))
    check(p.priorityScale(snapshot) == scale)
    card.put("priority", 0)
    reject { p.priorityScale(snapshot) }
    snapshot.put("priorityScale", "legacy-v1")
    reject { p.priorityScale(snapshot) }
    snapshot.put("priorityScale", scale)
    check(p.priorityScale(snapshot) == scale)
    card.put("priority", 11)
    reject { p.priorityScale(snapshot) }
    val now = 1800000000000L
    val peer = JSONObject().put("deviceId", "pc").put("version", "v").put("priorityScale", scale)
        .put("app", "leafloop").put("now", now).put("contentVersions", 1).put("studyChanges", 1)
        .put("discardReceipts", 1).put("eventReceipts", 1)
    fun verify() = p.checkPeer(peer, "v", "phone", scale, now)
    verify()
    for ((key, invalid) in mapOf("deviceId" to "phone", "version" to "u", "priorityScale" to "legacy-v1",
        "now" to now - 120001, "contentVersions" to 0, "eventReceipts" to "1", "studyChanges" to 0)) {
        val old = peer.get(key)
        peer.put(key, invalid)
        reject { verify() }
        peer.put(key, old)
    }
    val ids = JSONArray().put("a").put("b")
    val listing = JSONObject().put("ids", ids).put("retiredIds", JSONArray().put("b"))
    check(p.activeIds(listing, setOf("a")) == setOf("a"))
    reject { p.activeIds(listing, setOf("b")) }
    check(p.activeIds(listing, setOf("c")) == setOf("a"))
    reject { p.checkIncoming(JSONObject().put("kind", "reading")) }
    reject { p.checkIncoming(JSONObject().put("kind", "memory").put("afterState", "{}")) }
    ids.put("a")
    reject { p.activeIds(listing, setOf("a")) }
    val op = JSONObject().put("id", "id").put("kind", "fsrs").put("nodeId", "c").put("rating", 3)
        .put("reviewedAt", now).put("beforeState", "null").put("afterState", "{}").put("details", "{}")
        .put("algorithmVersion", "v").put("undoneAt", JSONObject.NULL)
    val copy = JSONObject(op.toString()).put("action", JSONObject.NULL)
    p.checkEcho(op, copy)
    for (key in listOf("id", "rating", "afterState", "undoneAt", "reviewedAt")) {
        reject { p.checkEcho(op, JSONObject(copy.toString()).put(key, 1)) }
    }
    val first = JSONObject().put("state", 1).put("lapses", 0).put("dueAt", "2026-01-01T00:00:00.000Z")
    val last = JSONObject().put("state", 2).put("lapses", 1).put("dueAt", now + 1234)
    val a = JSONObject(op.toString()).put("afterState", first.toString())
    val b = JSONObject(op.toString()).put("id", "later").put("reviewedAt", now + 1)
        .put("beforeState", first.toString()).put("afterState", last.toString())
    val state = JSONObject()
    val cardState = JSONObject().put("kind", "cloze").put("state", JSONObject.NULL)
        .put("stage", 0).put("tags", JSONArray().put("buried").put("keep")).put("revision", 1)
    val cards = mapOf("c" to cardState)
    val trial = JSONObject(cardState.toString())
    ReviewReplay.apply(JSONObject(), mapOf("c" to trial), listOf(a))
    check(trial.getLong("dueAt") == 1767225600000L)
    ReviewReplay.apply(state, cards, listOf(b, a))
    check(cardState.getLong("dueAt") == now + 1234 && cardState.getInt("lapses") == 1)
    check(cardState.getInt("revision") == 3 && cardState.getJSONArray("tags").length() == 1)
    check(state.getJSONArray("logs").getJSONObject(0).getString("eventId") == "id")
    reject { ReviewReplay.apply(state, cards, listOf(b)) }
    reject { ReviewReplay.apply(state, cards, listOf(JSONObject(b.toString()).put("reviewedAt", now + 2))) }
    reject { p.checkIncoming(JSONObject(a.toString()).put("undoneAt", now)) }
    reject { p.checkIncoming(JSONObject(a.toString()).put("details", """{"leechEffect":{}}""")) }
    reject { p.checkIncoming(JSONObject(a.toString()).put("afterState", "{}")) }
    println("PASS protocol and review replay checks")
}
