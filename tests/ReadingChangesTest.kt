package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 回环服务器先返回桌面评价，再返回原评价及撤销事件。 */
internal fun checkReadingRound(client: SyncClient, action: String) {
    val first = client.exchange(emptyList(), emptySet())
    val grade = first.single()
    val id = grade.getString("id")
    val node = grade.getString("nodeId")
    check(grade.getString("action") == action)
    val before = JSONObject(grade.getString("beforeState"))
    val after = JSONObject(grade.getString("afterState"))
    val todo = after.getJSONObject("todo")
    fun card() = JSONObject().put("id", node).put("kind", "topic").put("enabled", false)
        .put("folderId", before.getString("folder_id")).put("readingOrigin", todo.get("origin"))
        .put("revision", 1).put("tags", JSONArray()).put("readingDueAt", before.get("due_at"))
        .put("readingReps", before.get("reps")).put("readingIntervalMs", before.get("interval_ms"))
        .put("readingLastAt", before.get("last_read_at")).put("priority", todo.getJSONObject("result").get("priority"))
    val current = card()
    val root = JSONObject()
    val cards = mapOf(node to current)
    val received = ReviewChanges.prepare(first).readings
    ReadingChanges.apply(root, cards, received) { null }
    check(current.getInt("revision") == 2 && current.getLong("readingDueAt") == after.getLong("due_at"))
    check(current.getInt("readingReps") == after.getInt("reps"))
    val log = root.getJSONArray("readingLogs").getJSONObject(0)
    check(log.get("source") == after.get("source") && log.getJSONObject("todo").toString() == todo.toString())
    val delta = client.exchange(emptyList(), setOf(id))
    val undo = delta.single { it.getString("kind") == "schedule" }
    val original = delta.single { it.getString("kind") == "reading" }
    val batch = ReviewChanges.prepare(delta.reversed()).readings
    val proof = ReadingChanges.fingerprint(grade)
    fun reject(block: () -> Unit) = check(runCatching(block).isFailure)
    reject { ReviewChanges.prepare(listOf(original)) }
    reject { ReviewChanges.prepare(listOf(undo)) }
    reject { ReviewChanges.prepare(listOf(grade, undo)) }
    reject { ReadingChanges.apply(root, cards, batch) { null } }
    reject { ReadingChanges.apply(root, cards, batch) { "wrong" } }
    val newer = JSONObject(current.toString()).put("readingLastAt", grade.getLong("reviewedAt") + 1)
    reject { ReadingChanges.apply(root, mapOf(node to newer), batch) { proof } }
    val bad = JSONObject(after.toString()).put("reps", 22)
    reject { ReviewChanges.prepare(listOf(JSONObject(grade.toString()).put("afterState", bad.toString()))) }
    ReadingChanges.apply(root, cards, batch) { proof }
    check(current.toString() == card().put("revision", 3).toString())
    check(log.getLong("undoneAt") == original.getLong("undoneAt"))
    check(client.exchange(emptyList(), setOf(id, undo.getString("id"))).isEmpty())
    val offline = client.exchange(emptyList(), emptySet())
    val fresh = card()
    val history = JSONObject()
    ReadingChanges.apply(history, mapOf(node to fresh), ReviewChanges.prepare(offline).readings) { null }
    check(fresh.toString() == card().toString())
    check(history.getJSONArray("readingLogs").getJSONObject(0).getLong("undoneAt") == original.getLong("undoneAt"))
    println("PASS reading $action, undo, offline pair, repeated reconnect and mismatched evidence")
}
