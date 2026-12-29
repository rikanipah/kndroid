package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 只重映射经过逐项核对的桌面首摘历史。预览时传入副本，不修改来源。 */
internal object ExcerptMerge {
    private fun equal(a: Any, b: Any, depth: Int = 0): Boolean = when {
        depth > 12 -> false
        (a is Int || a is Long) && (b is Int || b is Long) -> (a as Number).toLong() == (b as Number).toLong()
        a is JSONObject && b is JSONObject -> a.length() == b.length() &&
            a.keys().asSequence().all { it is String && b.has(it) && equal(a.get(it), b.get(it), depth+1) }
        a is JSONArray && b is JSONArray -> a.length() == b.length() && (0 until a.length()).all { equal(a.get(it), b.get(it), depth+1) }
        else -> a == b
    }

    private fun rewriteState(state: JSONObject, card: JSONObject, node: String, folder: String) {
        check(state.get("node_id") == card.get("id") && state.get("folder_id") == card.get("folderId") &&
            state.get("reading_position") == 0 && state.get("postponed_at") == 0)
        state.put("node_id",node).put("folder_id",folder)
    }

    fun replay(card: JSONObject, proof: JSONObject, logs: List<JSONObject>, node: String, folder: String,
               child: String, batch: String?) {
        val history = if (proof.has("history")) proof.getJSONArray("history") else JSONArray()
        check(history.length() <= logs.size && logs.isNotEmpty()) { "首摘评价凭据不完整，请导入为独立新库。" }
        val pending = proof.getJSONObject("pending")
        val mapped = JSONObject(pending.toString()).put("childId",child)
        var time = pending.getLong("triggeredAt")
        var waiting = true
        var previous: JSONObject? = null
        var baseline: JSONObject? = null
        val seen = hashSetOf<String>()
        for ((index,log) in logs.sortedBy { it.getLong("reviewedAt") }.withIndex()) {
            if (index >= history.length()) {
                check(!log.has("source") && log.isNull("undoneAt") && seen.add(log.getString("eventId")) &&
                    log.getString("eventId").isNotBlank() && log.getLong("reviewedAt") > time)
                val todo = log.getJSONObject("todo")
                val result = todo.getJSONObject("result")
                ReadingChanges.cycle(result)
                val action = log.getString("action")
                val count = if (baseline?.get("action") == action) baseline.getLong("count")+1 else 1L
                val priority = card.getInt("priority")
                time = log.getLong("reviewedAt")
                check(todo.get("version") == 1 && equal(todo.get("origin"),card.get("readingOrigin")) &&
                    equal(todo.get("baseline"),baseline ?: JSONObject.NULL) && result.get("action") == action &&
                    result.getLong("at") == time && result.getInt("priority") == priority && result.getLong("count") == count)
                previous = JSONObject().put("due_at",result.get("due")).put("last_read_at",time)
                    .put("reps",count).put("interval_ms",Math.round(result.getJSONArray("days").getDouble(priority)*86400000))
                waiting = false
                baseline = result
                continue
            }
            val row = history.getJSONArray(index)
            val event = log.get("eventId") as String
            val id = if (batch == null) event else SelectiveTransfer.mergedEventId(batch,event)
            val undone = !log.isNull("undoneAt")
            check(event.isNotBlank() && seen.add(event) && row.get(0) == event && log.get("source") == "tree" &&
                row.length() == (if (undone) 6 else 5) && log.getLong("reviewedAt") > time)
            val before = JSONObject(row.getString(1))
            val after = JSONObject(row.getString(2))
            val state = JSONObject(after.toString())
            check(equal(state.remove("todo")!!,log.getJSONObject("todo")) && state.remove("source") == "tree" &&
                equal(log.getJSONObject("todo").getJSONObject("origin"),card.getJSONObject("readingOrigin")))
            if (previous != null) check(equal(previous,before))
            else check(before.get("due_at") == pending.get("dueAt") && before.get("interval_ms") == pending.get("intervalMs") &&
                before.get("reps") == 0 && before.get("last_read_at") === JSONObject.NULL)
            check(before.length() == 12 && state.length() == 12 && state.getLong("revision") == before.getLong("revision")+1)
            val op = JSONObject().put("id",event).put("kind","reading").put("nodeId",card.get("id"))
                .put("action",log.get("action")).put("reviewedAt",log.get("reviewedAt"))
                .put("beforeState",row.get(1)).put("afterState",row.get(2)).put("details","{}")
                .put("rating",JSONObject.NULL).put("algorithmVersion",JSONObject.NULL)
                .put("undoneAt",if (undone) log.get("undoneAt") else JSONObject.NULL)
            val undo = if (undone) rewriteUndo(row.getJSONArray(5),op,id,waiting,pending,mapped,card,batch) else null
            ReadingChanges.parse(op,undo)
            time = log.getLong(if (undone) "undoneAt" else "reviewedAt")
            previous = if (undone) JSONObject(before.toString()).put("revision",state.getLong("revision")+1) else state
            for (i in 3..4) {
                val raw = JSONObject(row.getString(i))
                val expected = if (i == 3) before else state
                val push = raw.getJSONObject("_push")
                val plain = JSONObject(raw.toString())
                for (key in listOf("_pendingGrade","_leech","_push","_localClear")) plain.remove(key)
                check(equal(plain,expected) && equal(push,expected) && raw.get("_leech") == false && raw.isNull("_localClear"))
                if (waiting && i == 3) {
                    check(equal(raw.getJSONObject("_pendingGrade"),pending))
                    raw.put("_pendingGrade",mapped)
                } else check(raw.get("_pendingGrade") === JSONObject.NULL)
                rewriteState(raw,card,node,folder)
                rewriteState(push,card,node,folder)
                row.put(i,raw.toString())
            }
            rewriteState(before,card,node,folder)
            rewriteState(after,card,node,folder)
            row.put(0,id).put(1,before.toString()).put(2,after.toString())
            if (!undone) {
                waiting = false
                baseline = log.getJSONObject("todo").getJSONObject("result")
            }
        }
        val last = checkNotNull(previous)
        check(card.get("readingPendingGrade") == waiting && card.get("readingDueAt") == last.get("due_at") &&
            equal(card.get("readingIntervalMs"),last.get("interval_ms")) && equal(card.get("readingReps"),last.get("reps")) &&
            card.get("readingLastAt") == last.get("last_read_at"))
    }

    private fun rewriteUndo(row: JSONArray, op: JSONObject, id: String, waiting: Boolean,
                            pending: JSONObject, mapped: JSONObject, card: JSONObject, batch: String?): JSONObject {
        check(row.length() == 3 && row.getString(0).startsWith("schedule:"))
        val payload = JSONObject(row.getString(2))
        val info = JSONObject(payload.getString("details"))
        val target = info.getJSONObject("target")
        check(payload.get("compensation") == true && payload.get("localClear") === JSONObject.NULL &&
            payload.length() == (if (waiting) 6 else 4) && info.length() == (if (waiting) 5 else 4) &&
            info.get("action") == "undo" && info.get("category") == "operation" && info.get("operation") == "schedule" &&
            target.length() == 3 && target.get("kind") == "reading" && target.get("id") == op.get("id") &&
            target.get("at") == op.get("undoneAt"))
        if (waiting) {
            val shift = info.getJSONObject("todoShift")
            check(shift.length() == 2)
            for (next in listOf(false,true)) {
                val part = shift.getJSONObject(if (next) "next" else "previous")
                val list = payload.getJSONArray(if (next) "todoAfter" else "todoBefore")
                val origin = card.getJSONObject("readingOrigin")
                check(part.length() == 2 && list.length() == 3 && list.get(1) === JSONObject.NULL &&
                    equal(part.get("origin"),origin) && equal(list.get(0),origin))
                if (next) {
                    check(equal(part.get("pending"),pending) && equal(list.get(2),pending))
                    part.put("pending",mapped)
                    list.put(2,mapped)
                } else check(part.get("pending") === JSONObject.NULL && list.get(2) === JSONObject.NULL)
            }
        }
        target.put("id",id)
        if (batch != null) row.put(0,"schedule:" + UUID.randomUUID())
        row.put(2,payload.put("details",info.toString()).toString())
        return JSONObject().put("nodeId",op.get("nodeId")).put("reviewedAt",op.get("undoneAt"))
            .put("beforeState",row.get(1)).put("afterState",payload.get("schedule"))
    }
}
