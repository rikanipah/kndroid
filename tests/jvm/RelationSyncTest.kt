package com.incremental.reading

import java.security.MessageDigest
import org.json.JSONObject

fun main() {
    val heads = JSONObject()
    fun record(time: Long, state: String, corrupt: Boolean = false) {
        val payload = if (state == "on") """{"kind":"related","role":null}""" else """{"kind":"related"}"""
        val raw = """["relation","a","b","$state",$payload,$time]"""
        val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        RelationSync.record(heads, "a", "b", state, JSONObject(payload), time,
            "memory:" + if (corrupt) "0".repeat(64) else hash)
    }
    record(10, "on")
    record(20, "off")
    val deleted = heads.toString()
    check(runCatching { record(15, "on") }.isFailure)
    check(runCatching { record(20, "off") }.isFailure)
    check(runCatching { record(30, "on", true) }.isFailure)
    check(heads.toString() == deleted && !heads.getJSONObject("a|b").getBoolean("active"))
    record(30, "on")
    check(heads.getJSONObject("a|b").getBoolean("active"))
    println("PASS stale relation, duplicate deletion, digest mismatch and later re-add")
    val payload = """{"sourceId":"a","anchor":{"quote":"🚲/乙","prefix":"甲","suffix":"末","start":1,"ranges":[{"start":1,"end":5}],"stamp":"6:x9665b","highlight":"related"}}"""
    val row = JSONObject(payload).put("parentId","a").put("childId","b").put("kind","related")
    check(RelationAnchor.suffix(row,"a","b") == "," + payload.drop(1).dropLast(1))
    val root = JSONObject().put("cards", org.json.JSONArray().put(JSONObject().put("id","a").put("content","甲🚲/乙末")))
        .put("relations", org.json.JSONArray().put(row))
    val binding = JSONObject().put("relationHeads", JSONObject().put("a|b", JSONObject(payload)))
    RelationAnchor.validate(root, binding)
    val changed = ContentChecks.Version("next","a",emptyList(),mapOf("content" to "甲🚲/乙新"))
    check(runCatching { RelationAnchor.validate(root, binding, listOf(ContentChecks.Plan(changed,true))) }.isFailure)
    fun reject(change: (JSONObject) -> Unit) {
        val test = JSONObject(payload)
        change(test)
        check(runCatching {
            RelationAnchor.suffix(test,"a","b")
            RelationAnchor.verify(test,root.getJSONArray("cards").getJSONObject(0))
        }.isFailure)
    }
    reject { it.put("sourceId","c") }
    reject { it.getJSONObject("anchor").put("stamp","bad") }
    reject { it.getJSONObject("anchor").put("prefix","乙") }
    reject { it.getJSONObject("anchor").put("start",0) }
    reject { it.getJSONObject("anchor").getJSONArray("ranges").put(JSONObject()) }
    reject { it.getJSONObject("anchor").put("unknown",true) }
    check(runCatching { RelationAnchor.validate(root.put("relations",org.json.JSONArray()),binding) }.isFailure)
    println("PASS UTF-16 selection, slash, source, stamp, context, changed content and missing relation")
}
