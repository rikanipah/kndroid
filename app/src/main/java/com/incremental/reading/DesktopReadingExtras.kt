package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** 独立库才接收原始证据。同步换库仍要求可以完整重放。 */
internal class DesktopReadingExtras(main: SQLiteDatabase, private val cards: Map<String,JSONObject>) {
    private val pending = mutableMapOf<String,JSONObject>()
    private val undo = mutableMapOf<String,JSONObject>()
    private val local = mutableSetOf<String>()
    private val synced = mutableSetOf<String>()
    private val prefix = listOf("readingPendingGrade:", "creationUndoReading:", "cardReadingPoints:", "syncPointHistoryV1:")

    init {
        val query = prefix.joinToString(" OR ") { "key GLOB '$it*'" }
        main.rawQuery("SELECT key,value FROM settings WHERE $query", null).use { rows ->
            while (rows.moveToNext()) {
                val key = rows.getString(0)
                val id = key.substringAfter(':')
                val card = cards.getValue(id)
                val raw = rows.getString(1)
                when (key.substringBefore(':')) {
                    "readingPendingGrade" -> pending[id] = JSONObject(raw)
                    "creationUndoReading" -> undo[id] = JSONObject(raw)
                    "cardReadingPoints" -> {
                        val points = JSONArray(raw)
                        check(points.length() <= 200 && raw.length <= 65536)
                        DesktopPoints.current(card, points)
                        card.put("readingPoints", points)
                    }
                    "syncPointHistoryV1" -> {
                        val ledger = JSONObject(raw)
                        DesktopPoints.verify(id, ledger)
                        card.put("readingPointsProtected", true).put("readingPointLedger", ledger)
                    }
                }
            }
        }
    }

    // 独立安卓库只有移动日志，不能将缺少操作快照的桌面记录当作有效撤销。
    private val mobileLogs = mutableMapOf<String,MutableList<JSONObject>>()
    private val mobileIds = hashSetOf<String>()

    fun mobile(r: List<String?>) {
        val id = r[1]!!
        val event = r[0]!!
        check(id in cards && event.isNotBlank() && mobileIds.add(event) && r[4] == "{}" && r[6] == null)
        val raw = JSONObject(r[5]!!)
        val todo = raw.getJSONObject("todo")
        check(raw.length() == 1 && todo.get("version") == 1 && r[3] in setOf("read","later"))
        ReadingChanges.cycle(todo.getJSONObject("result"))
        mobileLogs.getOrPut(id) { mutableListOf() }.add(JSONObject().put("eventId",event).put("nodeId",id)
            .put("reviewedAt",r[2]!!.toLong()).put("action",r[3]).put("todo",todo))
    }

    fun findExcerpt(id: String, raw: String) {
        if (id !in mobileLogs) return
        val details = JSONObject(JSONObject(raw).getString("details"))
        if (details.opt("operation") != "excerpt-sync") return
        val p = details.getJSONObject("todoShift").getJSONObject("next").getJSONObject("pending")
        val existing = pending.putIfAbsent(id,p)
        check(existing == null || existing.contentFields() == p.contentFields())
    }

    private val active = pending.keys.toSet()
    private val readings = mutableMapOf<String,MutableList<List<String?>>>()
    private val completed = mutableSetOf<String>()

    private val rollbacks = mutableMapOf<String,JSONArray>()

    // 先核对撤销恢复的首摘凭据，再交给普通待办重放核对排程。
    fun laterUndo(r: List<String?>, info: JSONObject) {
        if (r[1] !in pending || info.optJSONObject("target")?.opt("kind") != "reading") return
        val event = info.getJSONObject("target").getString("id")
        check(rollbacks.put(event, JSONArray(listOf(r[0],r[3],r[4]))) == null)
    }

    fun undo(r: List<String?>, payload: JSONObject, info: JSONObject) {
        val id = r[1]!!
        val target = info.getJSONObject("target")
        val event = target.getString("id")
        val p = pending.getValue(id)
        check(target.get("kind") == "reading" && info.get("action") == "undo" &&
            info.get("operation") == "schedule" && payload.length() == 6 && info.length() == 5)
        val shift = info.getJSONObject("todoShift")
        check(shift.length() == 2)
        for (next in listOf(false,true)) {
            val part = shift.getJSONObject(if (next) "next" else "previous")
            val values = payload.getJSONArray(if (next) "todoAfter" else "todoBefore")
            val origin = cards.getValue(id).getJSONObject("readingOrigin").contentFields()
            check(part.length() == 2 && values.length() == 3 && values.get(1) === JSONObject.NULL &&
                part.getJSONObject("origin").contentFields() == origin && values.getJSONObject(0).contentFields() == origin)
            if (next) check(part.getJSONObject("pending").contentFields() == p.contentFields() &&
                values.getJSONObject(2).contentFields() == p.contentFields())
            else check(part.get("pending") === JSONObject.NULL && values.get(2) === JSONObject.NULL)
        }
        check(rollbacks.put(event, JSONArray(listOf(r[0],r[3],r[4]))) == null)
        info.remove("todoShift")
        payload.remove("todoBefore")
        payload.remove("todoAfter")
        payload.put("details",info.toString())
    }

    fun reading(row: List<String?>, prior: JSONObject) {
        val id = row[1]!!
        readings.getOrPut(id) { mutableListOf() }.add(row)
        if (prior.isNull("_pendingGrade")) return
        val p = prior.getJSONObject("_pendingGrade")
        val existing = pending.putIfAbsent(id,p)
        check(existing == null || existing.contentFields() == p.contentFields())
        if (row[6] == null) check(completed.add(id))
        check(row[2]!!.toLong() > p.getLong("triggeredAt"))
        prior.remove("_pendingGrade")
    }

    fun consume(row: List<String?>): Boolean {
        val id = row[1]!!
        val p = pending[id] ?: return false
        if (row[5] == "sync-schedule-v1" &&
            JSONObject(JSONObject(row[4]!!).getString("details")).optString("action") == "undo") return false
        val child = p.get("childId") as String
        val saved = undo.getValue(child)
        val event = saved.get("excerptEvent") as String
        val at = p.get("triggeredAt")
        check(p.length() == 4 && saved.length() == (if (saved.has("additional")) 4 else 3) && saved.get("sourceId") == id &&
            cards.getValue(child).get("parentId") == id && at.toString() == row[2] && row[6] == null)
        if (row[5] == "card-history-v1") {
            check(event == row[0] && row[3] == "{}" && row[4] == """{"operation":"excerpt"}""" && local.add(id))
            return true
        }
        check(row[5] == "sync-schedule-v1" && row[0] == "schedule:$event" && synced.add(id))
        val card = cards.getValue(id)
        val seed = card.get("readingDueAt")
        val before = saved.getJSONObject("before")
        check(before.length() == 7 && before.get("due_at") == seed && before.get("enabled") == 1 &&
            before.get("last_read_at") === JSONObject.NULL &&
            listOf("interval_ms","reps","buried_until","reading_position").all { before.get(it) == 0 })
        val payload = JSONObject(row[4]!!)
        val details = JSONObject(payload.getString("details"))
        val shift = details.getJSONObject("todoShift")
        check(details.length() == 5 && details.get("operation") == "excerpt-sync" && details.get("action") == "queue" &&
            details.get("category") == "todo" && details.get("excerptEvent") == event && shift.length() == 2 &&
            payload.length() == 6 && payload.get("localClear") === JSONObject.NULL && payload.get("compensation") == true)
        for (next in listOf(false,true)) {
            val state = JSONObject(if (next) payload.getString("schedule") else row[3]!!)
            val reading = state.getJSONObject("reading")
            check(state.length() == 5 && state.get("review") === JSONObject.NULL &&
                listOf("leech","hold","buried").all { state.get(it) == false } &&
                reading.length() == 5 && reading.get("enabled") == 1 && reading.get("reps") == 0 &&
                reading.get("last_read_at") === JSONObject.NULL &&
                reading.get("due_at") == (if (next) p.get("dueAt") else seed) &&
                reading.get("interval_ms") == (if (next) p.get("intervalMs") else 0))
            val part = shift.getJSONObject(if (next) "next" else "previous")
            val list = payload.getJSONArray(if (next) "todoAfter" else "todoBefore")
            val origin = card.getJSONObject("readingOrigin").contentFields()
            check(part.length() == 2 && list.length() == 3 && list.get(1) === JSONObject.NULL &&
                list.getJSONObject(0).contentFields() == origin && part.getJSONObject("origin").contentFields() == origin)
            if (next) check(list.getJSONObject(2).contentFields() == p.contentFields() &&
                part.getJSONObject("pending").contentFields() == p.contentFields())
            else check(list.get(2) === JSONObject.NULL && part.get("pending") === JSONObject.NULL)
        }
        val interval = p.get("intervalMs") as Number
        check(interval.toLong() in 86400000L..3650L*86400000 && interval.toLong() % 86400000L == 0L &&
            interval !is Double && card.get("readingEnabled") == true && card.getJSONObject("readingOrigin").get("paused") == false)
        check(java.util.UUID.fromString(event).toString() == event && at.toString().toLong() > 0)
        card.put("readingPendingGrade",false).put("readingExcerpt",JSONObject().put("pending",p)
            .put("start",seed).put("event",event))
        card.put("readingDueAt",p.get("dueAt")).put("readingIntervalMs",p.get("intervalMs"))
        return true
    }

    // 重放的是评价当时的状态。撤销后的待评价状态在历史核对完成后才生效。
    fun finishReplay(snapshot: JSONObject) {
        if (mobileLogs.isNotEmpty()) {
            val logs = snapshot.optJSONArray("readingLogs") ?: JSONArray().also { snapshot.put("readingLogs", it) }
            for ((id,rows) in mobileLogs) {
                val card = cards.getValue(id)
                check(card.has("readingExcerpt") && card.get("readingEnabled") == true && id !in active)
                val prior = readings[id].orEmpty()
                var time = prior.maxOfOrNull { (it[6] ?: it[2])!!.toLong() } ?: pending.getValue(id).getLong("triggeredAt")
                var baseline = prior.filter { it[6] == null }.maxByOrNull { it[2]!!.toLong() }?.let {
                    JSONObject(it[5]!!).getJSONObject("todo").getJSONObject("result")
                }
                for (log in rows) {
                    val todo = log.getJSONObject("todo")
                    val result = todo.getJSONObject("result")
                    val action = log.getString("action")
                    val at = log.getLong("reviewedAt")
                    val priority = card.getInt("priority")
                    val count = if (baseline?.get("action") == action) baseline.getLong("count")+1 else 1L
                    check(at > time && result.getLong("at") == at && result.get("action") == action &&
                        result.getInt("priority") == priority && result.getLong("count") == count &&
                        todo.getJSONObject("origin").contentFields() == card.getJSONObject("readingOrigin").contentFields())
                    check(if (baseline == null) todo.get("baseline") === JSONObject.NULL
                        else {
                            val prior = todo.getJSONObject("baseline")
                            prior.contentFields() - "days" == baseline.contentFields() - "days" &&
                                prior.getJSONArray("days").toString() == baseline.getJSONArray("days").toString()
                        })
                    card.put("readingDueAt",result.get("due")).put("readingReps",count).put("readingLastAt",at)
                        .put("readingIntervalMs",Math.round(result.getJSONArray("days").getDouble(priority)*86400000))
                        .put("revision",card.getInt("revision")+1)
                    time = at
                    baseline = result
                    logs.put(log)
                }
            }
        }
        for (id in active) cards.getValue(id).put("readingPendingGrade",true)
    }

    fun verify() {
        check(local == pending.keys && synced == local && active == local - completed - mobileLogs.keys)
        val grouped = undo.entries.filter { it.value.has("first") }.groupBy { it.value.getString("first") }
        var total = 0
        for ((id,p) in pending) {
            val child = p.getString("childId")
            val proof = cards.getValue(id).getJSONObject("readingExcerpt")
            val more = grouped[child].orEmpty()
            val first = undo.getValue(child)
            if (first.has("additional")) {
                check(first.get("additional") == more.size)
                proof.put("additional", JSONArray(more.map { it.key }))
            } else check(more.isEmpty())
            for ((key,link) in more) check(link.length() == 2 && link.get("sourceId") == id &&
                cards.getValue(key).get("parentId") == id)
            total += 1 + more.size
            val records = readings[id].orEmpty().sortedBy { it[2]!!.toLong() }
            check(records.any { it[6] == null } == (id in completed))
            if (records.isEmpty()) continue
            val history = JSONArray()
            var waiting = true
            for (r in records) {
                check(r[9] == "tree-reading:" + r[0])
                check(JSONObject(r[7]!!).isNull("_pendingGrade") == !waiting)
                val row = JSONArray(listOf(r[0],r[4],r[5],r[7],r[8]))
                if (r[6] != null) {
                    val undoRow = checkNotNull(rollbacks.remove(r[0]))
                    val details = JSONObject(JSONObject(undoRow.getString(2)).getString("details"))
                    check(details.has("todoShift") == waiting)
                    row.put(undoRow)
                } else waiting = false
                history.put(row)
            }
            proof.put("history",history)
        }
        check(undo.size == total && rollbacks.isEmpty())
    }
}
