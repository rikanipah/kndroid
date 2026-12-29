package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 只处理可由原评价及排程快照双向核实的普通复习撤销。 */
internal object ReviewChanges {
    data class Undo(val change: JSONObject, val grade: JSONObject, val before: JSONObject, val after: JSONObject)
    data class Batch(val enrollments: List<JSONObject>, val undos: List<Undo>, val grades: List<JSONObject>,
                     val readings: List<ReadingChanges.Entry>, val holds: List<JSONObject> = emptyList())

    private fun details(op: JSONObject): JSONObject {
        val info = JSONObject(op.get("details") as String)
        check(op.get("kind") == "schedule" && op.getString("id").startsWith("schedule:") &&
            op.get("action") == info.get("action") && op.get("undoneAt") === JSONObject.NULL &&
            op.get("reviewedAt") is Number && op.get("nodeId") is String &&
            (!info.has("todoShift") || RetentionSync.accepts(info)) && !info.has("reset")) { "排程事件不完整或含额外变更。" }
        return info
    }

    fun targets(ops: List<JSONObject>): Set<String> {
        val ids = mutableSetOf<String>()
        for (op in ops) {
            if (op.opt("kind") != "schedule") continue
            val info = details(op)
            if (RetentionSync.accepts(info)) continue
            if (info.get("action") == "queue" && info.opt("operation") == "enroll-review" &&
                !info.has("target")) continue
            check(info.get("action") == "undo" && info.opt("operation") == "schedule") {
                "对端含暂不支持的排程操作。"
            }
            val target = info.getJSONObject("target")
            val id = target.get("id")
            check(target.get("kind") in setOf("fsrs", "reading") && id is String && id.isNotBlank() &&
                target.get("at") == op.get("reviewedAt") && ids.add(id)) { "复习撤销目标无效或重复。" }
        }
        return ids
    }

    private fun schedule(op: JSONObject, key: String): JSONObject {
        val schedule = JSONObject(op.get(key) as String)
        val review = schedule.getJSONObject("review")
        val state = JSONObject(review.get("state") as String)
        check(schedule.get("hold") == false && schedule.get("buried") == false &&
            schedule.get("leech") == false && !schedule.has("buriedUntil") &&
            schedule.getJSONObject("reading").get("enabled") == 0 && review.get("enabled") == 1 &&
            state.get("cardId") == op.get("nodeId") && state.get("state") == review.get("stage") &&
            (review.get("stage") as? Int ?: -1) in 0..3 &&
            (state.get("lapses") as? Int ?: -1) >= 0 && review.get("due_at") is Number &&
            ReviewReplay.millis(state.get("dueAt")) == ReviewReplay.millis(review.get("due_at")) &&
            review.optInt("day_learning", 0) == state.optInt("dayLearning", 0)) {
            "排程与复习状态不一致，已保留本机记录。"
        }
        return schedule
    }

    fun prepare(ops: List<JSONObject>, pausedCards: Set<String> = emptySet(),
                previousModels: Map<String, String> = emptyMap()): Batch {
        val targets = targets(ops)
        val byId = ops.associateBy { it.get("id") as String }
        check(byId.size == ops.size)
        val enrollments = mutableListOf<JSONObject>()
        val undos = mutableListOf<Undo>()
        val grades = mutableListOf<JSONObject>()
        val holds = mutableListOf<JSONObject>()
        val readings = mutableListOf<ReadingChanges.Entry>()
        for (op in ops) {
            if (op.opt("kind") != "schedule") {
                if (op.getString("id") !in targets) {
                    if (op.opt("kind") == "reading") readings.add(ReadingChanges.parse(op, null))
                    else SyncProtocol.checkIncoming(op)
                    if (op.get("kind") == "fsrs") grades.add(op)
                }
                continue
            }
            if (RetentionSync.accepts(details(op))) {
                holds.add(op)
                continue
            }
            val target = details(op).optJSONObject("target")
            if (target?.get("kind") == "reading") {
                val original = byId[target.getString("id")] ?: error("缺少原待办评价。")
                readings.add(ReadingChanges.parse(original, op))
                continue
            }
            val after = schedule(op, "afterState")
            if (op.get("action") == "queue") {
                check(after.getJSONObject("review").get("stage") == 0)
                enrollments.add(op)
                continue
            }
            val before = schedule(op, "beforeState")
            val id = details(op).getJSONObject("target").getString("id")
            val grade = byId[id] ?: error("缺少被撤销的原评价。")
            val at = ReviewReplay.millis(op.get("reviewedAt"))
            check(grade.get("kind") == "fsrs" && grade.get("nodeId") == op.get("nodeId") &&
                grade.get("undoneAt") == op.get("reviewedAt") && at >= ReviewReplay.millis(grade.get("reviewedAt")) &&
                before.getJSONObject("reading").toString() == after.getJSONObject("reading").toString() &&
                before.getJSONObject("review").get("state") == grade.get("afterState") &&
                after.getJSONObject("review").get("state") == grade.get("beforeState") &&
                before.getJSONObject("review").get("algorithm_version") == grade.get("algorithmVersion") &&
                after.getJSONObject("review").get("algorithm_version") == (previousModels[id] ?: grade.get("algorithmVersion"))) {
                "撤销事件与原评价不匹配，已保留本机排程。"
            }
            ReviewReplay.validate(JSONObject(grade.toString()).put("undoneAt", JSONObject.NULL))
            undos.add(Undo(op, grade, before.getJSONObject("review"), after.getJSONObject("review")))
        }
        val nodes = readings.map { it.node }.toSet() - pausedCards
        check(ops.none { it.opt("kind") == "fsrs" && it.getString("nodeId") in nodes } &&
            enrollments.none { it.getString("nodeId") in nodes }) { "同一卡片同时变更待办和复习，需要完整重放。" }
        return Batch(enrollments, undos.sortedBy { it.change.getLong("reviewedAt") }, grades, readings, holds)
    }

    private fun matches(card: JSONObject, expected: JSONObject): Boolean {
        val state = JSONObject(expected.getString("state"))
        val tags = card.getJSONArray("tags")
        return card.get("kind") == "cloze" && card.get("enabled") == true &&
            !card.optBoolean("readingEnabled") && card.optLong("buriedUntil") == 0L &&
            (0 until tags.length()).none { tags.get(it) in setOf("hold", "buried", "leech") } &&
            card.get("stage") == expected.get("stage") && card.get("lapses") == state.get("lapses") &&
            card.get("dueAt") == expected.get("due_at") && card.getJSONObject("state").toString() == state.toString()
    }

    /** 返回原本已经落库、应标记撤销而不能再次插入的评价编号。 */
    fun apply(root: JSONObject, cards: Map<String, JSONObject>, batch: Batch): Set<String> {
        val existing = mutableSetOf<String>()
        if (batch.undos.isNotEmpty()) {
            val logs = if (root.has("logs")) root.getJSONArray("logs") else JSONArray()
            val byId = mutableMapOf<String, JSONObject>()
            val latest = mutableMapOf<String, Long>()
            val tied = mutableSetOf<String>()
            for (i in 0 until logs.length()) {
                val log = logs.getJSONObject(i)
                check(byId.put(log.getString("eventId"), log) == null)
                if (!log.isNull("undoneAt")) continue
                val node = log.getString("nodeId")
                val time = log.getLong("reviewedAt")
                val previous = latest[node] ?: -1
                if (time == previous) tied.add(node)
                if (time > previous) {
                    tied.remove(node)
                    latest[node] = time
                }
            }
            val touched = mutableSetOf<String>()
            for (undo in batch.undos) {
                val grade = undo.grade
                val id = grade.getString("id")
                val node = grade.getString("nodeId")
                val card = cards.getValue(node)
                val log = byId[id]
                val time = grade.getLong("reviewedAt")
                check(touched.add(node)) { "同一卡片有多次撤销，需要完整重放。" }
                if (log != null) {
                    check(log.isNull("undoneAt") && log.get("nodeId") == node &&
                        log.get("rating") == grade.get("rating") && log.getLong("reviewedAt") == time &&
                        node !in tied && latest[node] == time && matches(card, undo.before)) {
                        "撤销前本机排程已变化，已保留本机记录。"
                    }
                    val restored = JSONObject(undo.after.getString("state"))
                    val revision = card.get("revision")
                    check(revision is Int && revision in 1 until Int.MAX_VALUE)
                    card.put("state", restored).put("stage", undo.after.getInt("stage"))
                        .put("dueAt", undo.after.getLong("due_at")).put("lapses", restored.getInt("lapses"))
                        .put("revision", revision + 1)
                    log.put("undoneAt", grade.getLong("undoneAt"))
                    existing.add(id)
                } else {
                    check((latest[node] ?: -1) < time && matches(card, undo.after)) {
                        "缺少原评价且当前排程不匹配。"
                    }
                    logs.put(JSONObject().put("eventId", id).put("nodeId", node).put("reviewedAt", time)
                        .put("rating", grade.getInt("rating")).put("undoneAt", grade.getLong("undoneAt"))
                        .put("beforeStage", undo.after.getInt("stage"))
                        .put("beforeDayLearning", undo.after.optInt("day_learning", 0)))
                }
            }
            root.put("logs", logs)
        }
        for (op in batch.enrollments) {
            val review = JSONObject(op.getString("afterState")).getJSONObject("review")
            check(matches(cards.getValue(op.getString("nodeId")), review)) {
                "手机与桌面的初始复习排程不同，无法确认启用记录。"
            }
        }
        ReviewReplay.apply(root, cards, batch.grades)
        return existing
    }

    private data class Step(val time: Long, val grade: JSONObject, val undo: Undo? = null)

    fun replayRestored(root: JSONObject, cards: Map<String, JSONObject>, batch: Batch,
        history: DesktopQueueHistory? = null, previousModels: Map<String, String> = emptyMap()): Set<String> {
        check(batch.enrollments.isEmpty())
        val logs = root.optJSONArray("logs") ?: JSONArray()
        val steps = mutableListOf<Step>()
        val existing = mutableSetOf<String>()
        val prior = mutableMapOf<String, JSONObject>()
        val active = mutableMapOf<String, MutableList<JSONObject>>()
        val last = mutableMapOf<String, Step>()
        val floor = mutableMapOf<String, Long>()
        val nodes = batch.undos.mapTo(hashSetOf()) { it.grade.getString("nodeId") }
        batch.grades.mapTo(nodes) { it.getString("nodeId") }
        for (index in 0 until logs.length()) {
            val log = logs.getJSONObject(index)
            check(prior.put(log.getString("eventId"), log) == null)
            val node = log.getString("nodeId")
            if (node !in nodes) continue
            val time = log.getLong("reviewedAt")
            floor[node] = maxOf(floor[node] ?: -1L, time, log.optLong("undoneAt", -1L))
            if (log.isNull("undoneAt")) active.getOrPut(node) { mutableListOf() }.add(log)
        }
        for (stack in active.values) {
            stack.sortBy { it.getLong("reviewedAt") }
            for (index in 1 until stack.size) check(stack[index - 1].getLong("reviewedAt") < stack[index].getLong("reviewedAt")) {
                "本机复习历史时间重叠。"
            }
        }
        for (grade in batch.grades) {
            check(grade.getString("id") !in prior)
            steps.add(Step(grade.getLong("reviewedAt"), grade))
        }
        for (undo in batch.undos) {
            val grade = undo.grade
            val id = grade.getString("id")
            val log = prior[id]
            if (log == null) steps.add(Step(grade.getLong("reviewedAt"), grade))
            else {
                check(log.isNull("undoneAt") && log.get("nodeId") == grade.get("nodeId") &&
                    log.get("rating") == grade.get("rating") && log.get("reviewedAt") == grade.get("reviewedAt"))
                existing.add(id)
            }
            steps.add(Step(undo.change.getLong("reviewedAt"), grade, undo))
        }
        for (step in steps.sortedWith(compareBy<Step> { it.time }.thenBy { it.undo != null })) {
            val grade = step.grade
            val node = grade.getString("nodeId")
            val id = grade.getString("id")
            val card = cards.getValue(node)
            val stack = active.getOrPut(node) { mutableListOf() }
            val previous = last.put(node, step)
            val undo = step.undo
            val paired = undo != null && previous?.grade === grade && previous.undo == null
            check(step.time > (floor[node] ?: -1L) &&
                (previous == null || previous.time < step.time || paired)) { "复习历史时间重叠。" }
            history?.beforeStudy(node, step.time, card)
            val current = card.getJSONObject("state")
            val observed = JSONObject(grade.getString("details")).getJSONObject("clearObservation")
            check(ReviewReplay.supports(grade.get("algorithmVersion")) && observed.get("cardId") == node &&
                observed.get("eventId") == id && observed.get("clearId") === JSONObject.NULL)
            if (undo != null) {
                val reading = JSONObject(undo.change.getString("afterState")).getJSONObject("reading")
                check(reading.get("due_at") == card.get("readingDueAt") && reading.get("reps") == 0 &&
                    reading.get("interval_ms") == 0 && reading.get("last_read_at") === JSONObject.NULL)
                check(stack.lastOrNull()?.get("eventId") == id && matches(card, undo.before)) {
                    "撤销目标与最近的有效复习评价不一致。"
                }
                stack.removeAt(stack.lastIndex).put("undoneAt", step.time)
            }
            check(observed.get("previous") == (stack.lastOrNull()?.get("eventId") ?: JSONObject.NULL)) {
                "复习历史前序评价不一致。"
            }
            val state = if (undo == null) {
                if (history != null) check(previousModels[id] == card.get("algorithmVersion")) {
                    "复习前的模型与上次排程不一致。"
                }
                check(current.toString() == JSONObject(grade.getString("beforeState")).toString() &&
                    card.get("kind") == "cloze" && card.get("enabled") == true && !card.optBoolean("readingEnabled") &&
                    card.optLong("buriedUntil") == 0L && card.get("stage") == current.get("state") &&
                    card.get("lapses") == current.get("lapses") && card.getLong("dueAt") == ReviewReplay.millis(current.get("dueAt"))) {
                    "复习历史不连续。"
                }
                val tags = card.getJSONArray("tags")
                check((0 until tags.length()).none { tags.get(it) in setOf("hold", "buried", "leech") })
                val log = JSONObject().put("eventId", id).put("nodeId", node).put("rating", grade.get("rating"))
                    .put("shortTermRepeat", ReviewMetrics.shortRepeat(grade.optString("details")))
                    .put("reviewedAt", step.time).put("beforeStage", current.get("state"))
                    .put("beforeDayLearning", current.optInt("dayLearning", 0))
                logs.put(log)
                stack.add(log)
                JSONObject(grade.getString("afterState")).also {
                    check(it.get("cardId") == node && ReviewReplay.millis(it.get("lastReviewAt")) == step.time)
                }
            } else JSONObject(undo.after.getString("state"))
            val revision = card.getInt("revision")
            check(revision in 1 until Int.MAX_VALUE)
            card.put("algorithmVersion", undo?.after?.getString("algorithm_version") ?: grade.getString("algorithmVersion"))
            card.put("state", state).put("stage", state.get("state")).put("lapses", state.get("lapses"))
                .put("dueAt", ReviewReplay.millis(state.get("dueAt"))).put("revision", revision + 1)
        }
        if (logs.length() > 0) root.put("logs", logs)
        return existing
    }
}
