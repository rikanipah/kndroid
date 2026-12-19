package com.incremental.reading

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** 事件间隔以端点对计，不能把换向过程的临时环当作最终结果。 */
fun main() {
    val root = JSONObject().put("cards", JSONArray(listOf("a","b","c").map {
        JSONObject().put("id", it).put("kind", "cloze")
    })).put("prerequisites", JSONArray())
    val binding = JSONObject().put("prerequisiteHeads", JSONObject()).put("deckEvents", JSONArray())
    fun event(a: String, b: String, time: Long, on: Boolean = true): JSONObject {
        val state = if (on) "on" else "off"
        val raw = if (on) """{"mode":"require","origin":"manual","dependentAnchor":null,"prerequisiteAnchor":null}""" else "{}"
        val value = """["prerequisite","$a","$b","$state",$raw,$time]"""
        val hash = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val edge = JSONObject().put("scope", "prerequisite").put("a", a).put("b", b)
            .put("state", state).put("payload", JSONObject(raw))
        return JSONObject().put("kind", "memory").put("id", "memory:" + hash).put("nodeId", a)
            .put("action", "prerequisite").put("reviewedAt", time).put("undoneAt", JSONObject.NULL)
            .put("beforeState", "{}").put("afterState", edge.toString()).put("details", "{}")
    }
    fun reject(vararg ops: JSONObject) {
        val trial = JSONObject(root.toString())
        check(runCatching { PrerequisiteSync.apply(ops.toList(), trial, JSONObject(binding.toString())) }.isFailure)
        check(trial.toString() == root.toString())
    }
    check(PrerequisiteSync.apply(listOf(event("b", "a", 10)), root, binding))
    reject(event("a", "b", 12))
    reject(event("c", "b", 11), event("a", "c", 12))
    reject(event("b", "a", 9, false))
    reject(event("b", "a", 12, false).put("id", "memory:" + "f".repeat(64)))
    reject(event("a", "missing", 13))
    val reverse = listOf(event("b", "a", 14, false), event("a", "b", 13))
    check(PrerequisiteSync.apply(reverse, root, binding))
    val result = root.getJSONArray("prerequisites")
    check(result.length() == 1 && result.getJSONObject(0).get("dependentId") == "a" &&
        result.getJSONObject(0).get("prerequisiteId") == "b")
    reject(event("b", "a", 11))
    reject(event("b", "a", 14, false))
    check(PrerequisiteSync.apply(listOf(event("a", "b", 19), event("a", "b", 18, false)), root, binding))
    check(root.getJSONArray("prerequisites").length() == 1)
    println("PASS prerequisite reversal, cycle, stale event, digest, missing endpoint and out-of-order re-add")
}
