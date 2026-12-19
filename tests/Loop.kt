package com.incremental.reading
import org.json.JSONObject
fun main(args: Array<String>) {
    val client = SyncClient(args[0], "合成/口令", args[1], "test-phone", SyncProtocol.ASCENDING)
    if (args[2] == "restored") {
        val error = runCatching { client.assertClockAligned() }.exceptionOrNull()
        check(error is RestoreRequired && error.address == args[0])
        println("PASS 428")
        return
    }
    if (args[2] == "blocked") {
        val e = runCatching { client.assertClockAligned() }.exceptionOrNull()
        check(e?.message?.contains("版本或资料库") == true) { e.toString() }
        println("PASS 412")
        return
    }
    client.assertClockAligned()
    if (args[2] in setOf("read", "later")) return checkReadingRound(client, args[2])
    val versions = client.pullContentVersions()
    check(ContentChecks.heads(versions).single().value?.get("title") == "中文/😀")
    if (args[2] == "undo") return checkUndoRound(client)
    val op = JSONObject().put("id", "id").put("kind", "fsrs").put("nodeId", "c").put("rating", 3)
        .put("reviewedAt", 1700000000000L).put("beforeState", "null").put("afterState", "{}")
        .put("details", """{"title":"中文/😀"}""").put("algorithmVersion", "v/1").put("undoneAt", JSONObject.NULL)
    if (args[2] == "interrupted") {
        val e = runCatching { client.exchange(listOf(op), emptySet()) }.exceptionOrNull()
        check(e?.message?.contains("HTTP 500") == true) { e.toString() }
        check(client.exchange(listOf(op), emptySet()).isEmpty())
        println("PASS retry after missing receipt")
    } else if (args[2] == "changed") {
        val e = runCatching { client.exchange(listOf(op), emptySet()) }.exceptionOrNull()
        check(e?.message?.contains("同编号") == true) { e.toString() }
        println("PASS changed echo")
    } else {
        repeat(2) { check(client.exchange(listOf(op), emptySet()).isEmpty()) }
        println("PASS signed round trip + retry")
    }
}
