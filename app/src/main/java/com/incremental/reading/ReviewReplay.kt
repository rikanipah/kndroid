package com.incremental.reading

import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** 普通复习只沿当前排程向前应用。旧历史、撤销及带副作用的评价留待完整重放。 */
internal object ReviewReplay {
    fun supports(version: Any?) = version == "ts-fsrs/6.0.0:FSRS-6"

    fun millis(raw: Any?): Long = when (raw) {
        is Long -> raw
        is Int -> raw.toLong()
        is String -> Instant.parse(raw).toEpochMilli()
        else -> error("复习时间无效。")
    }.also { check(it in 0..9007199254740991L) }

    fun validate(op: JSONObject): JSONObject {
        check(op.get("kind") == "fsrs" && op.get("id") is String && op.get("nodeId") is String &&
            op.get("undoneAt") === JSONObject.NULL && (op.get("rating") as? Int ?: 0) in 1..4 &&
            op.get("reviewedAt") is Number && op.get("algorithmVersion") is String &&
            op.get("beforeState") is String && op.get("afterState") is String &&
            !JSONObject(op.get("details") as String).has("leechEffect")) {
            "复习事件已撤销、含额外状态变更或数据不完整，请先在桌面核对。"
        }
        millis(op.get("reviewedAt"))
        val after = JSONObject(op.getString("afterState"))
        check((after.get("state") as? Int ?: -1) in 0..3 && after.get("lapses") is Int && after.getInt("lapses") >= 0)
        millis(after.get("dueAt"))
        return after
    }

    fun apply(root: JSONObject, cards: Map<String, JSONObject>, ops: List<JSONObject>) {
        if (ops.isEmpty()) return
        val logs = if (root.has("logs")) root.getJSONArray("logs") else JSONArray()
        val latest = mutableMapOf<String, Long>()
        for (i in 0 until logs.length()) {
            val log = logs.getJSONObject(i)
            if (!log.isNull("undoneAt")) continue
            val id = log.getString("nodeId")
            latest[id] = maxOf(latest[id] ?: -1, millis(log.get("reviewedAt")))
        }
        for (op in ops.sortedBy { millis(it.get("reviewedAt")) }) {
            val after = validate(op)
            val node = op.getString("nodeId")
            val card = cards[node] ?: error("复习事件缺少对应卡片。")
            val at = millis(op.get("reviewedAt"))
            val before = op.getString("beforeState")
            val state = card.optJSONObject("state")
            val matches = if (before == "null") card.isNull("state") else
                state != null && JSONObject(before).toString() == state.toString()
            check(at > (latest[node] ?: -1) && matches && card.get("kind") == "cloze") {
                "复习历史与本机当前排程不连续，已保留本机数据。"
            }
            val revision = card.get("revision")
            check(revision is Int && revision in 1 until Int.MAX_VALUE)
            val tags = card.getJSONArray("tags")
            val kept = JSONArray()
            for (i in 0 until tags.length()) {
                val tag = tags.get(i)
                check(tag != "hold") { "留存判断中的卡片需先核对复习历史。" }
                if (tag != "buried") kept.put(tag)
            }
            logs.put(JSONObject().put("eventId", op.getString("id")).put("nodeId", node)
                .put("reviewedAt", at).put("rating", op.getInt("rating"))
                .put("shortTermRepeat", ReviewMetrics.shortRepeat(op.optString("details")))
                .put("beforeStage", card.getInt("stage")).put("beforeDayLearning", state?.optInt("dayLearning") ?: 0))
            card.put("algorithmVersion", op.getString("algorithmVersion"))
            card.put("state", after).put("stage", after.getInt("state")).put("dueAt", millis(after.get("dueAt")))
                .put("lapses", after.getInt("lapses")).put("revision", revision + 1)
                .put("buriedUntil", 0L).put("tags", kept)
            latest[node] = at
        }
        root.put("logs", logs)
    }
}
