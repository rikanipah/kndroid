package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

fun main() {
    fun reject(block: () -> Unit) = check(runCatching(block).isFailure)
    val active = "memory:" + "a".repeat(64)
    val old = "memory:" + "b".repeat(64)
    val rebuilt = "memory:" + "c".repeat(64)
    val index = MemoryReceipts(setOf(active))
    for (invalid in listOf(null, "", "review", active, "memory:1", old.uppercase(), old + "0")) {
        reject { index.add(invalid) }
    }
    index.add(old)
    index.add(rebuilt)
    reject { index.add(old) }
    check(!index.consume("retired",active))
    check(!index.consume("review",old))
    check(index.consume("memory",active))
    check(index.consume("memory",old))
    check(!index.consume("memory",old))
    reject { index.verify() }
    check(index.consume("retired",rebuilt))
    index.verify()
    check(index.ids.length() == 2)
    val listing = JSONObject().put("ids", JSONArray().put(active).put(old).put(rebuilt))
        .put("retiredIds", JSONArray().put(rebuilt).put(old))
    check(SyncProtocol.activeIds(listing,setOf(active),index.ids) == setOf(active))
    reject { SyncProtocol.activeIds(listing,setOf(old),index.ids) }
    reject { SyncProtocol.activeIds(listing,emptySet(),JSONArray().put(old).put(old)) }
    reject { SyncProtocol.activeIds(listing,emptySet(),JSONArray().put(active)) }
    listing.put("retiredIds",JSONArray().put(old))
    reject { SyncProtocol.activeIds(listing,emptySet(),index.ids) }
    listing.put("ids",JSONArray().put(active).put(old))
    reject { SyncProtocol.activeIds(listing,emptySet(),index.ids) }
    check(SyncProtocol.activeIds(listing,emptySet()) == setOf(active))
    println("PASS original and rebuilt indexes, duplicate, overlap, missing receipt, reactivation and legacy binding")
}
