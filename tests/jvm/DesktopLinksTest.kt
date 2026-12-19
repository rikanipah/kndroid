package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** 不应进入数据库读取阶段，循环必须在关系落库前识别。 */
fun main() {
    val cards = (0..5000).associate { it.toString() to JSONObject().put("kind", "cloze") }
    val links = DesktopLinks(cards)
    val payload = JSONObject().put("mode", "require").put("origin", "manual")
        .put("dependentAnchor", JSONObject.NULL).put("prerequisiteAnchor", JSONObject.NULL)
    fun edge(a: String, b: String) = links.accept("prerequisite", a, b, payload)
    check(runCatching { edge("0", "0") }.isFailure)
    check(runCatching { edge("0", "missing") }.isFailure)
    check(runCatching {
        links.accept("prerequisite", "1", "0", JSONObject(payload.toString()).put("mode", "ignore"))
    }.isFailure)
    check(runCatching {
        links.accept("relation", "1", "0", JSONObject().put("kind", "related").put("role", "child"))
    }.isFailure)
    for (i in 1..5000) edge(i.toString(), (i - 1).toString())
    edge("4000", "5000")
    val failure = runCatching { links.finish(SQLiteDatabase(), JSONObject()) }.exceptionOrNull()
    check(failure?.message == "手动先修存在循环。")
    println("PASS invalid endpoints, unsupported override, reverse slot and deep prerequisite cycle")
}
