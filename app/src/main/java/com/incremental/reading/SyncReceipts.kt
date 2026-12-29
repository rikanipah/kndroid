package com.incremental.reading

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** 同步回执与同步事件日志存储（按 sharedId 分桶，合并保留最近 100 条）。 */
internal fun SharedPreferences.events(shared: String): JSONArray =
    runCatching { JSONArray(getString("events:$shared", "[]")) }.getOrDefault(JSONArray())

internal fun SharedPreferences.allEvents(libNames: Map<String, String>): JSONArray {
    val merged = ArrayList<JSONObject>()
    for ((key, raw) in all) {
        if (!key.startsWith("events:") || raw !is String) continue
        val sid = key.removePrefix("events:")
        val libName = libNames[sid] ?: continue
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: continue
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val copy = JSONObject(row.toString())
            if (!copy.has("library") || copy.optString("library").isBlank()) copy.put("library", libName)
            merged.add(copy)
        }
    }
    merged.sortByDescending { it.optLong("at", 0L) }
    val out = JSONArray()
    for (i in 0 until minOf(100, merged.size)) out.put(merged[i])
    return out
}

internal fun SharedPreferences.logEvent(
    shared: String,
    peer: String,
    at: Long,
    error: String?,
    changed: Boolean,
    summary: String,
    pulled: Int = 0,
    pushed: Int = 0,
    ms: Long = 0L,
) = synchronized(this) {
    val previous = events(shared)
    val rows = JSONArray().put(
        JSONObject()
            .put("at", at)
            .put("peer", peer)
            .put("ok", error == null)
            .put("changed", changed)
            .put("pulled", pulled)
            .put("pushed", pushed)
            .put("ms", ms)
            .put("message", (error ?: summary).take(500))
    )
    for (i in 0 until minOf(99, previous.length())) rows.put(previous.get(i))
    edit().putString("events:$shared", rows.toString()).apply()
}
