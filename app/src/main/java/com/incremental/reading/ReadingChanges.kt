package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** 仅归并前后状态可核对的普通待办评价和对应撤销，保留原评价及来源。 */
internal object ReadingChanges {
    data class Entry(val op: JSONObject, val before: JSONObject, val after: JSONObject, val undo: JSONObject?) {
        val id = op.getString("id")
        val node = op.getString("nodeId")
        val time = op.getLong("reviewedAt")
    }

    private val fields = mapOf("due_at" to "readingDueAt", "interval_ms" to "readingIntervalMs",
        "reps" to "readingReps", "last_read_at" to "readingLastAt")

    // 本机摘要只绑定不可变事实，不含后续补写的撤销时间。
    fun fingerprint(op: JSONObject): String {
        val facts = JSONArray()
        for (key in listOf("id", "nodeId", "action", "reviewedAt", "beforeState", "afterState", "details")) {
            facts.put(op.get(key))
        }
        return MessageDigest.getInstance("SHA-256").digest(facts.toString().toByteArray())
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    private fun number(raw: Any?): Long {
        check(raw is Int || raw is Long)
        return (raw as Number).toLong().also { check(it in 0L..9007199254740991L) }
    }

    internal fun cycle(value: JSONObject) {
        val days = value.getJSONArray("days")
        check(value.get("action") in setOf("read", "later") && number(value.get("count")) in 1..Int.MAX_VALUE.toLong() &&
            number(value.get("priority")) <= 10 && number(value.get("at")) < number(value.get("due")) &&
            number(value.get("anchor")) >= number(value.get("at")) &&
            (value.get("progress") as Number).toDouble() in 0.0..1.0 && days.length() == 11)
        for (i in 0 until days.length()) {
            val day = (days.get(i) as Number).toDouble()
            check(day.isFinite() && day > 0)
        }
    }

    private fun checkSchedule(schedule: JSONObject, expected: JSONObject) {
        val reading = schedule.getJSONObject("reading")
        check(schedule.get("review") === JSONObject.NULL && schedule.get("leech") == false &&
            schedule.get("hold") == false && schedule.get("buried") == false && !schedule.has("buriedUntil") &&
            reading.get("enabled") == expected.get("enabled") && fields.keys.all { reading.get(it) == expected.get(it) }) {
            "待办撤销与原评价排程不一致。"
        }
    }

    fun parse(op: JSONObject, undo: JSONObject?): Entry {
        val before = JSONObject(op.get("beforeState") as String)
        val after = JSONObject(op.get("afterState") as String)
        val time = number(op.get("reviewedAt"))
        val dismiss = op.get("action") == "dismiss"
        check(op.get("kind") == "reading" && op.get("action") in setOf("read", "later", "dismiss") &&
            op.get("nodeId") is String && op.get("rating") === JSONObject.NULL &&
            op.get("algorithmVersion") === JSONObject.NULL && op.get("details") == "{}" &&
            after.get("source") in setOf("tree", "push") && after.has("todo") != dismiss) {
            "待办评价缺少连续评价记录或含额外操作，已暂停归并。"
        }
        for (state in listOf(before, after)) {
            check(state.get("node_id") == op.get("nodeId") && state.get("enabled") == (if (dismiss && state === after) 0 else 1) &&
                state.get("eligible") == 1 && number(state.get("buried_until")) == 0L &&
                (!state.has("postponed_at") || number(state.get("postponed_at")) == 0L))
            for (key in fields.keys) if (key != "last_read_at" || !state.isNull(key)) number(state.get(key))
        }
        if (dismiss) {
            check(listOf("due_at", "interval_ms", "reps", "folder_id", "reading_position").all {
                before.opt(it) == after.opt(it)
            } && number(after.get("last_read_at")) == time &&
                (before.isNull("last_read_at") || number(before.get("last_read_at")) < time))
        } else {
            val todo = after.getJSONObject("todo")
            val result = todo.getJSONObject("result")
            val origin = todo.getJSONObject("origin")
            cycle(result)
            if (todo.get("baseline") !== JSONObject.NULL) {
                val baseline = todo.getJSONObject("baseline")
                cycle(baseline)
                check(number(baseline.get("at")) < time)
            }
            val baseline = todo.optJSONObject("baseline")
            val count = if (baseline?.get("action") == op.get("action")) baseline.getLong("count") + 1 else 1L
            val days = result.getJSONArray("days").getDouble(result.getInt("priority"))
            val actual = number(after.get("due_at"))
            val ideal = number(result.get("due"))
            check(todo.get("version") == 1 && origin.get("paused") is Boolean &&
                listOf("read", "later", "sort").all { number(origin.get(it)) > 0 } &&
                (!origin.has("pending") || number(origin.get("pending")) in 1L..3650L) &&
                result.get("action") == op.get("action") && number(result.get("at")) == time &&
                number(result.get("anchor")) == time && result.getDouble("progress") == 0.0 &&
                actual > time && kotlin.math.abs(ideal - actual) <= 15L * 86400000 && number(after.get("last_read_at")) == time &&
                (before.get("last_read_at") === JSONObject.NULL || number(before.get("last_read_at")) < time) &&
                number(after.get("reps")) == count && number(result.get("count")) == count &&
                number(after.get("interval_ms")) == Math.round(days * 86400000) &&
                before.opt("folder_id") == after.opt("folder_id") &&
                before.opt("reading_position") == after.opt("reading_position")) {
                "待办评价时间、次数或周期不一致。"
            }
        }
        if (undo == null) check(op.get("undoneAt") === JSONObject.NULL) { "待办评价缺少对应撤销凭据。" }
        else {
            check(undo.get("nodeId") == op.get("nodeId") && undo.get("reviewedAt") == op.get("undoneAt") &&
                number(op.get("undoneAt")) >= time)
            checkSchedule(JSONObject(undo.get("beforeState") as String), after)
            checkSchedule(JSONObject(undo.get("afterState") as String), before)
        }
        return Entry(op, before, after, undo)
    }

    private fun verify(card: JSONObject, entry: Entry, expected: JSONObject, restoring: Boolean = false,
                       originalFolder: String? = null) {
        val tags = card.getJSONArray("tags")
        val todo = entry.after.optJSONObject("todo")
        val paused = card.get("kind") == "cloze" && card.getJSONObject("readingOrigin").opt("paused") == true &&
            (restoring || (card.opt("readingEnabled") == true && card.get("stage") is Int && card.getInt("stage") in 0..3))
        check((paused || card.get("kind") in setOf("topic", "material")) && card.get("enabled") == false &&
            (card.opt("readingEnabled") != false) == (expected.getInt("enabled") == 1) && card.opt("readingEligible") != false &&
            !card.optBoolean("readingPendingGrade") && card.optLong("readingBuriedUntil") == 0L &&
            (0 until tags.length()).none { tags.get(it) in setOf("hold", "buried") } &&
            (!expected.has("folder_id") || expected.get("folder_id") == (originalFolder ?: card.get("folderId"))) &&
            (todo == null || (card.getJSONObject("readingOrigin").toString() == todo.getJSONObject("origin").toString() &&
                card.optInt("priority", 5) == todo.getJSONObject("result").getInt("priority"))) &&
            fields.all { (key, field) -> (card.opt(field) ?: JSONObject.NULL) == expected.get(key) }) {
            "手机待办状态、位置或优先度已有变化，已保留本机数据。"
        }
    }

    private fun write(card: JSONObject, state: JSONObject) {
        val revision = card.get("revision")
        check(revision is Int && revision in 1 until Int.MAX_VALUE)
        for ((key, field) in fields) card.put(field, state.get(key))
        card.put("readingEnabled", state.getInt("enabled") == 1).put("revision", revision + 1)
    }

    fun apply(root: JSONObject, cards: Map<String, JSONObject>, entries: List<Entry>,
              before: (Entry) -> Unit = {}, receipt: (String) -> String?) {
        merge(root, cards, entries, null, before, receipt = receipt)
    }

    // 只在首次排程上重建完整历史。普通增量同步仍然禁止混入同卡撤销。
    fun restore(root: JSONObject, cards: Map<String, JSONObject>, entries: List<Entry>,
        history: DesktopQueueHistory, originalFolder: (Entry) -> String? = { null }) {
        check(!root.has("readingLogs"))
        val last = mutableMapOf<String, Long>()
        for (entry in entries.sortedBy { it.time }) {
            val end = entry.undo?.getLong("reviewedAt") ?: entry.time
            val previous = last.put(entry.node, end)
            check(previous == null || previous < entry.time) { "同卡撤销与后续评价时间重叠。" }
        }
        merge(root, cards, entries, history, originalFolder = originalFolder) { null }
    }

    private fun merge(root: JSONObject, cards: Map<String, JSONObject>, entries: List<Entry>,
        history: DesktopQueueHistory?, before: (Entry) -> Unit = {},
        originalFolder: (Entry) -> String? = { null }, receipt: (String) -> String?) {
        if (entries.isEmpty()) return
        val logs = if (root.has("readingLogs")) root.getJSONArray("readingLogs") else JSONArray()
        val byId = mutableMapOf<String, JSONObject>()
        val latest = mutableMapOf<String, Long>()
        val tied = mutableSetOf<String>()
        for (i in 0 until logs.length()) {
            val log = logs.getJSONObject(i)
            check(byId.put(log.getString("eventId"), log) == null)
            if (!log.isNull("undoneAt")) continue
            val node = log.getString("nodeId")
            val time = log.getLong("reviewedAt")
            val prior = latest[node] ?: -1
            if (time == prior) tied.add(node)
            if (time > prior) {
                latest[node] = time
                tied.remove(node)
            }
        }
        val counts = entries.groupingBy { it.node }.eachCount()
        for (entry in entries.sortedBy { it.time }) {
            before(entry)
            val card = cards.getValue(entry.node)
            val log = byId[entry.id]
            val action = entry.op.getString("action")
            val prior = latest[entry.node] ?: -1
            if (history == null && entry.undo != null) check(counts[entry.node] == 1) { "同卡待办撤销与其他操作需完整重放。" }
            if (log != null) {
                check(entry.undo != null && log.isNull("undoneAt") && entry.node !in tied &&
                    log.get("nodeId") == entry.node && log.get("action") == action &&
                    log.getLong("reviewedAt") == entry.time && prior == entry.time &&
                    receipt(entry.id) == fingerprint(entry.op) &&
                    log.optJSONObject("todo").toString() == entry.after.optJSONObject("todo").toString()) {
                    "原待办评价缺少凭据或已发生变化。"
                }
                verify(card, entry, entry.after)
                write(card, entry.before)
                log.put("undoneAt", entry.op.get("undoneAt"))
            } else {
                check(prior < entry.time && receipt(entry.id) == null) { "待办记录重复或已有更新评价。" }
                verify(card, entry, entry.before, history != null, originalFolder(entry))
                history?.beforeStudy(entry.node, entry.time, card)
                if (history != null && entry.undo != null && history.hasSteps(entry.node)) {
                    // 只用评价后的排程核对撤销前的搁置，不更改已撤销卡片的版本。
                    val graded = JSONObject().put("kind", card.get("kind"))
                        .put("readingEnabled", card.get("readingEnabled"))
                    for ((key, field) in fields) graded.put(field, entry.after.get(key))
                    history.beforeStudy(entry.node, entry.undo.getLong("reviewedAt"), graded)
                }
                val added = JSONObject().put("eventId", entry.id).put("nodeId", entry.node)
                    .put("reviewedAt", entry.time).put("action", action).put("todo", entry.after.opt("todo"))
                    .put("source", entry.after.get("source"))
                if (entry.undo == null) {
                    write(card, entry.after)
                    latest[entry.node] = entry.time
                } else added.put("undoneAt", entry.op.get("undoneAt"))
                logs.put(added)
            }
        }
        root.put("readingLogs", logs)
    }
}
