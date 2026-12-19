package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

fun main() {
    val root = JSONObject()
    val binding = JSONObject().put("studyProfiles", JSONObject())
    fun snap(key: String, v: Any, time: Long = 11, ancestor: String? = null) =
        JSONObject().put("key", key).put("value", v).put("deviceId", "pc").put("updatedAt", time)
            .put("valueHash", DeckProfiles.hash(DeckProfiles.encode(v)))
            .put("ancestors", JSONArray().apply { if (ancestor != null) put(ancestor) })
    fun apply(vararg updates: JSONObject) = StudyProfiles.apply(root, binding, JSONArray(updates.toList()))
    fun reject(vararg updates: JSONObject) {
        val before = root.toString() to binding.toString()
        check(runCatching { apply(*updates) }.isFailure)
        check(before == root.toString() to binding.toString())
    }
    for ((key, value) in listOf("dayStartHour" to 24, "defaultPriority" to 0, "readingPerDay" to 1.5,
        "readingInitialDays" to -1, "readingLaterDays" to 0, "readingPendingDays" to 0, "learnAheadMinutes" to 1441,
        "readingEasyDays" to JSONArray("[1,1,1,1,1,1,2]"), "reviewFuzz" to 1, "reviewOrder" to "unknown",
        "customCss" to "body{}", "fontSize" to 35, "todayExtraNew" to 3, "unknown" to false)) {
        reject(snap(key, value))
    }
    for (key in StudyProfiles.retired) reject(snap(key, 1))
    val first = snap("readingPerDay", 0)
    val hour = snap("dayStartHour", 0)
    check(apply(first, hour) && !apply(hour, first))
    val version = binding.getJSONObject("studyProfiles").getJSONObject("readingPerDay").getString("version")
    check(version == "11:pc:5feceb66ffc86f38")
    fun reset(time: Long = 12) = snap("readingPerDay", JSONObject.NULL, time, version)
    reject(first)
    reject(first, hour, hour)
    reject(reset(10), hour)
    reject(reset(11), hour)
    reject(reset().put("valueHash","f".repeat(64)), hour)
    reject(reset().put("ancestors",JSONArray().put(version).put(version)), hour)
    reject(snap("readingPerDay", 7, 12), hour)
    val heads = binding.getJSONObject("studyProfiles")
    heads.getJSONObject("readingPerDay").remove("version")
    reject(reset(), hour)
    check(apply(first, hour))
    root.getJSONObject("settings").put("dayStartHour", 1)
    reject(reset(), hour)
    root.getJSONObject("settings").put("dayStartHour", 0)
    check(apply(reset(), hour))
    check(root.getJSONObject("settings").get("readingPerDay") === JSONObject.NULL)
    println("PASS global study settings, explicit zero and null, metadata, ancestry, local changes and missing keys")
}
