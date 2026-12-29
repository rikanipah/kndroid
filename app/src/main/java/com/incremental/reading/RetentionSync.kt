package com.incremental.reading

import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** 处理留存切换及有前后待办来源凭据的改型退出。事件必须与本机队列及整份排程连续，不从标签猜测来源。 */
internal object RetentionSync {
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

    fun accepts(info: JSONObject): Boolean {
        if (info.opt("category") != "operation") return false
        if (info.opt("action") == "tags") return info.length() == 3 && info.opt("operation") == "schedule"
        if (info.opt("action") != "queue" || info.opt("operation") !in setOf("schedule", "hold-disabled")) return false
        if (!info.has("groupId")) return info.length() == 3 && info.opt("operation") == "schedule"
        return (info.length() == 4 || (info.length() == 5 && info.has("todoShift"))) &&
            info.opt("groupId") is String && uuid.matches(info.getString("groupId"))
    }

    // 同一批次首次进入留存时，先按原检测卡排程验证并应用一次，再按新类型处理其余卡。
    fun beforeConversion(cards: Map<String, JSONObject>, plans: List<ContentChecks.Plan>,
                         batch: ReviewChanges.Batch): ReviewChanges.Batch {
        val entering = plans.filter { it.converted && cards.getValue(it.head.node).getBoolean("enabled") }
            .mapTo(hashSetOf()) { it.head.node }
        if (entering.isEmpty()) return batch
        val (first, remaining) = batch.holds.partition { it.getString("nodeId") in entering }
        check(first.size == entering.size && first.map { it.getString("nodeId") }.toSet() == entering &&
            first.all { JSONObject(it.getString("details")).has("groupId") && it.get("action") == "queue" } &&
            batch.grades.none { it.getString("nodeId") in entering } &&
            batch.undos.none { it.grade.getString("nodeId") in entering } &&
            batch.enrollments.none { it.getString("nodeId") in entering } &&
            batch.readings.none { it.node in entering }) { "首次留存改型需要同批唯一的留存记录，已保留原状。" }
        apply(cards,first)
        return batch.copy(holds = remaining)
    }

    fun checkReferences(root: JSONObject, converting: Set<String>) {
        root.opt("prerequisites")?.let { NewCards.checkReferences(it, converting) }
        val rows = root.getJSONArray("cards")
        val ids = hashSetOf<String>()
        for (i in 0 until rows.length()) {
            val card = rows.getJSONObject(i)
            val id = card.getString("id")
            ids.add(id)
            if (id !in converting || card.isNull("readingPoints")) continue
            val points = card.getJSONArray("readingPoints")
            check(points.length() <= 200 && points.toString().length <= 65536 &&
                (0 until points.length()).all { points.getJSONObject(it).get("section") == "question" })
            DesktopPoints.current(card,points)
        }
        if (!root.has("relations")) return
        val relations = root.getJSONArray("relations")
        val pairs = hashSetOf<Set<String>>()
        for (i in 0 until relations.length()) {
            val row = relations.getJSONObject(i)
            val a = row.getString("parentId")
            val b = row.getString("childId")
            if (a !in converting && b !in converting) {
                NewCards.checkReferences(row, converting)
                continue
            }
            check(a != b && a in ids && b in ids && pairs.add(setOf(a,b)) && row.get("kind") == "related" &&
                row.length() == (if (row.has("relatedRole")) 4 else 3) &&
                (!row.has("relatedRole") || row.get("relatedRole") in setOf("parent","child","sibling"))) {
                "留存改型含需要核对的关联或选区，已保留原状。"
            }
        }
    }

    fun convert(card: JSONObject, plan: ContentChecks.Plan) {
        check(plan.converted && card.get("kind") == "cloze" && card.get("retentionSource") == "review")
        card.put("kind", checkNotNull(plan.head.value)["kind"]).put("retentionSource", "convertedReview")
    }

    private fun restoreTodo(card: JSONObject, info: JSONObject, after: JSONObject) {
        val shift = info.getJSONObject("todoShift")
        val before = shift.getJSONObject("previous")
        val next = shift.getJSONObject("next")
        val origin = next.getJSONObject("origin")
        val reading = after.getJSONObject("reading")
        val due = ReviewReplay.millis(reading.get("due_at"))
        check(shift.length() == 2 && listOf(before, next).all {
            it.length() == 2 && it.get("pending") === JSONObject.NULL
        } && before.getJSONObject("origin").contentFields() == card.getJSONObject("readingOrigin").contentFields() &&
            origin.length() == (if (origin.has("pending")) 5 else 4) && origin.get("paused") == false &&
            (origin.get("read") as Number).toDouble() in 1.0..3650.0 &&
            listOf("later", "sort").all { (origin.get(it) as? Int ?: 0) in 1..36500 } &&
            (!origin.has("pending") || (origin.get("pending") as? Int ?: 0) in 1..3650) &&
            reading.get("due_at") == due && due > 0) { "改型退出的待办来源与本机不一致。" }
        card.put("readingOrigin", origin).put("readingDueAt", due).put("readingReps", 0)
            .put("readingIntervalMs", 0).remove("readingLastAt")
    }

    private fun checkState(card: JSONObject, schedule: JSONObject, held: Boolean) {
        val reading = schedule.getJSONObject("reading")
        val tags = card.getJSONArray("tags")
        val later = (0 until tags.length()).any { tags.get(it) == "later" }
        check(schedule.length() == (if (later) 6 else 5) &&
            (if (later) schedule.get("later") == true else !schedule.has("later")) &&
            schedule.get("hold") == held &&
            schedule.get("buried") == false && schedule.get("leech") == false &&
            reading.length() == 5 && reading.get("enabled") == (if (card.getBoolean("readingEnabled")) 1 else 0) &&
            reading.get("due_at") == card.get("readingDueAt") && reading.get("reps") == card.get("readingReps") &&
            reading.get("interval_ms") == card.get("readingIntervalMs") &&
            reading.get("last_read_at") == (card.opt("readingLastAt") ?: JSONObject.NULL)) {
            "留存与本机待办排程不一致，已保留原状。"
        }
        val state = card.getJSONObject("state")
        if (card.get("kind") != "cloze" && state.length() == 0) {
            check(state.length() == 0 && schedule.get("review") === JSONObject.NULL)
            return
        }
        val review = schedule.getJSONObject("review")
        val saved = JSONObject(review.get("state") as String)
        val matches = if (state.length() > 0) saved.contentFields() == state.contentFields() else {
            // 桌面将未评价的空状态展开为一份初始排程，仅允许零次学习的完整等价表示。
            saved.length() == 12 && saved.get("state") == 0 && saved.get("reps") == 0 &&
                saved.get("lapses") == 0 && saved.get("learningStep") == 0 && saved.get("scheduledDays") == 0 &&
                saved.getDouble("stability") == 0.0 && saved.getDouble("difficulty") == 0.0 &&
                saved.get("lastReviewAt") === JSONObject.NULL && saved.get("scheduleStatus") == "new" &&
                saved.get("dayLearning") == 0 && Instant.parse(saved.getString("dueAt")).toEpochMilli() == card.getLong("dueAt")
        }
        check(review.length() == 6 && review.get("enabled") == (if (card.getBoolean("enabled")) 1 else 0) &&
            review.get("stage") == card.get("stage") && review.get("due_at") == card.get("dueAt") &&
            review.get("algorithm_version") == card.optString("algorithmVersion", "ts-fsrs/6.0.0:FSRS-6") &&
            review.get("day_learning") == state.optInt("dayLearning", 0) &&
            saved.get("cardId") == card.get("id") && matches) {
            "留存与本机复习排程不一致，已保留原状。"
        }
    }

    fun apply(cards: Map<String, JSONObject>, events: List<JSONObject>) {
        val latest = mutableMapOf<String, Long>()
        for (op in events.sortedBy { it.getLong("reviewedAt") }) {
            val id = op.get("nodeId") as String
            val at = ReviewReplay.millis(op.get("reviewedAt"))
            check(at > (latest[id] ?: 0L) && uuid.matches(op.getString("id").removePrefix("schedule:")) &&
                op.get("rating") === JSONObject.NULL && op.get("algorithmVersion") === JSONObject.NULL) {
                "留存事件时间重叠或格式无效。"
            }
            latest[id] = at
            val card = cards.getValue(id)
            val tags = card.getJSONArray("tags")
            val labels = (0 until tags.length()).map { tags.get(it) as String }
            val held = "hold" in labels
            check(held == card.has("retentionSource") && labels.count { it == "hold" } <= 1 &&
                "leech" !in labels && "buried" !in labels && card.optLong("buriedUntil") == 0L &&
                card.optLong("readingBuriedUntil") == 0L && !card.optBoolean("readingPendingGrade")) {
                "卡片另有队列状态，无法单独应用留存。"
            }
            checkState(card, JSONObject(op.get("beforeState") as String), held)
            val cloze = card.get("kind") == "cloze"
            val review = card.getBoolean("enabled")
            val todo = card.getBoolean("readingEnabled")
            val paused = cloze && (card.getInt("stage") > 0 || card.optJSONObject("readingOrigin")?.optBoolean("paused") == true)
            val disabled = !held && !review && !todo
            val info = JSONObject(op.getString("details"))
            val after = JSONObject(op.getString("afterState"))
            val tagOnly = info.get("action") == "tags"
            val added = "later" !in labels && after.opt("later") == true
            if (tagOnly || !info.has("groupId") || added) {
                check(!held && todo && !review && after.opt("later") == true && (!tagOnly || added) &&
                    card.get("readingLastAt") == at && info.get("operation") == "schedule") {
                    "稍后标注与最近待办评价不匹配。"
                }
                if (added) tags.put("later")
                if (tagOnly) {
                    checkState(card, after, false)
                    val revision = card.get("revision")
                    check(revision is Int && revision in 1 until Int.MAX_VALUE)
                    card.put("revision", revision + 1)
                    continue
                }
            }
            val converted = held && !cloze && card.opt("retentionSource") == "convertedReview"
            check(info.has("todoShift") == converted && (info.get("operation") == "hold-disabled") == disabled) {
                "留存事件与停用状态不一致。"
            }
            if (held) {
                val source = card.get("retentionSource")
                check(!review && !todo && when (source) {
                    "convertedReview" -> converted && card.getJSONObject("state").length() > 0
                    "review", "disabled" -> cloze
                    "pausedTodo" -> paused
                    "todo" -> !paused
                    "completed" -> !cloze
                    else -> false
                }) { "原留存来源不一致。" }
                if (converted) restoreTodo(card, info, JSONObject(op.getString("afterState")))
                card.put("enabled", source == "review")
                    .put("readingEnabled", converted || source == "todo" || source == "pausedTodo")
                card.remove("retentionSource")
                card.put("tags", JSONArray(labels - "hold"))
            } else {
                check(!review || (cloze && !todo))
                val source = when {
                    review -> "review"
                    todo && paused -> "pausedTodo"
                    todo -> "todo"
                    cloze -> "disabled"
                    else -> "completed"
                }
                card.put("retentionSource", source).put("enabled", false).put("readingEnabled", false)
                tags.put("hold")
            }
            checkState(card, JSONObject(op.get("afterState") as String), !held)
            val revision = card.get("revision")
            check(revision is Int && revision in 1 until Int.MAX_VALUE)
            card.put("revision", revision + 1)
        }
    }
}
