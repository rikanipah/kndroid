package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 通过桌面隔离库产生的事件，验证首次接收、后续撤销和重复重连。 */
internal fun checkUndoRound(client: SyncClient) {
    val first = client.exchange(emptyList(), emptySet())
    val grade = first.single { it.getString("kind") == "fsrs" }
    val node = grade.getString("nodeId")
    val event = grade.getString("id")
    val initial = JSONObject(grade.getString("beforeState"))
    fun card() = JSONObject().put("state", initial).put("id", node).put("kind", "cloze")
        .put("enabled", true).put("stage", initial.getInt("state")).put("lapses", initial.getInt("lapses"))
        .put("revision", 5).put("tags", JSONArray()).put("dueAt", ReviewReplay.millis(initial.get("dueAt")))
    val root = JSONObject()
    val current = card()
    val cards = mapOf(node to current)
    ReviewChanges.apply(root, cards, ReviewChanges.prepare(first))
    check(current.getInt("revision") == 6 && current.getJSONObject("state").toString() != initial.toString())
    val known = first.map { it.getString("id") }.toSet()
    val delta = client.exchange(emptyList(), known)
    check(delta.size == 2 && delta.any { it.getString("id") == event })
    val undo = delta.single { it.getString("kind") == "schedule" }
    val original = delta.single { it.getString("kind") == "fsrs" }
    val batch = ReviewChanges.prepare(delta.reversed())
    fun rejected(block: () -> Unit) = check(runCatching(block).isFailure)
    rejected { ReviewChanges.prepare(listOf(undo)) }
    rejected { ReviewChanges.prepare(listOf(original)) }
    rejected { ReviewChanges.prepare(listOf(undo, grade)) }
    for ((key, value) in mapOf("nodeId" to "other", "beforeState" to "{}", "afterState" to "{}",
        "undoneAt" to 1L, "algorithmVersion" to "wrong")) {
        rejected { ReviewChanges.prepare(listOf(undo, JSONObject(original.toString()).put(key, value))) }
    }
    val moved = JSONObject(current.toString()).put("dueAt", 1L)
    rejected { ReviewChanges.apply(JSONObject(root.toString()), mapOf(node to moved), batch) }
    val newer = JSONObject(root.toString())
    newer.getJSONArray("logs").put(JSONObject().put("nodeId", node).put("eventId", "later")
        .put("reviewedAt", grade.getLong("reviewedAt") + 1))
    rejected { ReviewChanges.apply(newer, cards, batch) }
    newer.getJSONArray("logs").getJSONObject(1).put("reviewedAt", grade.getLong("reviewedAt"))
    rejected { ReviewChanges.apply(newer, cards, batch) }
    newer.getJSONArray("logs").getJSONObject(1).put("reviewedAt", grade.getLong("reviewedAt") + 1)
    val local = JSONObject(grade.toString()).put("id", "later")
    var verified = false
    rejected {
        client.exchange(listOf(local), known) { received ->
            verified = true
            ReviewChanges.apply(newer, cards, received)
        }
    }
    check(verified)
    check(ReviewChanges.apply(root, cards, batch) == setOf(event))
    check(current.getInt("revision") == 7 && current.getJSONObject("state").toString() == initial.toString())
    check(current.getLong("dueAt") == card().getLong("dueAt") && current.getInt("stage") == initial.getInt("state"))
    val logs = root.getJSONArray("logs")
    check(logs.length() == 1 && logs.getJSONObject(0).getLong("undoneAt") == original.getLong("undoneAt"))
    val completed = known + undo.getString("id")
    check(client.exchange(emptyList(), completed).isEmpty())
    val offline = client.exchange(emptyList(), emptySet())
    val fresh = card()
    val history = JSONObject()
    check(ReviewChanges.apply(history, mapOf(node to fresh), ReviewChanges.prepare(offline)).isEmpty())
    check(history.getJSONArray("logs").getJSONObject(0).getLong("undoneAt") == original.getLong("undoneAt"))
    check(fresh.toString() == card().toString())
    println("PASS desktop grade, targeted undo, retry, offline pair and conflicting evidence")
}
