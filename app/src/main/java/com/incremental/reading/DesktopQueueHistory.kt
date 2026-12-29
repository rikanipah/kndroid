package com.incremental.reading

import org.json.JSONObject

/** 按卡片核对学习前后的搁置和末次学习后的留存。 */
internal class DesktopQueueHistory(private val kinds: HeldKinds = HeldKinds()) {
    private data class Step(val at: Long, val order: Int, val before: JSONObject, val after: JSONObject,
        val transition: Pair<JSONObject, JSONObject>?)
    private val steps = mutableMapOf<String, MutableList<Step>>()
    private val positions = mutableMapOf<String, Int>()
    private val latest = mutableMapOf<String, Long>()

    // 每次进入和退出各自成批，允许分开退出或合并退出。
    private class HoldBatch(val size: Int, val entering: Boolean) {
        val members = mutableSetOf<String>()
    }
    private val groups = mutableMapOf<String, HoldBatch>()
    private val enrollments = mutableSetOf<String>()
    private val groupId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

    fun enrolled(id: String, at: Long, group: String) {
        check(group !in groups) { "留存批次不一致。" }
        enrollments.add(group)
        studied(id, at)
    }

    fun studied(id: String, at: Long) {
        latest[id] = maxOf(latest[id] ?: 0L, at)
    }

    fun add(id: String, at: Long, info: JSONObject, payload: JSONObject, before: JSONObject, after: JSONObject) {
        // 桌面到期清理使用独立的撤销目标，不撤销任何复习评分。
        val transition = if (info.has("todoShift")) info to payload else null
        val rollover = info.opt("action") == "undo"
        check(info.get("category") == "operation" && info.get("operation") == "schedule" &&
            payload.get("localClear") === JSONObject.NULL && payload.get("compensation") == rollover &&
            at in 1L..9007199254740991L) { "队列事件无效。" }
        if (rollover) {
            val target = info.optJSONObject("target")
            check(info.length() == 5 && info.has("burialOrder") && target != null && target.length() == 3 &&
                target.opt("kind") == "fsrs" && target.opt("at") == at &&
                target.opt("id") == "unbury-rollover-$id-$at") { "搁置到期清理目标不一致。" }
            val end = before.opt("buriedUntil") as? Long
            check(before.opt("buried") == true && end != null && end <= at && after.opt("buried") == false &&
                !after.has("buriedUntil")) { "搁置到期清理时间或状态不一致。" }
        } else check(info.length() == (if (transition == null) 4 else 5) && info.get("action") == "queue") { "队列事件无效。" }
        // 留存没有同毫秒序号。用 0 标记，不能与同卡其他操作共用时间。
        val order = if (info.has("burialOrder")) DesktopBurials.order(info, payload) else {
            val group = info.opt("groupId") as? String
            val batch = payload.optJSONObject("batch")
            val size = batch?.opt("size") as? Int
            val entering = after.opt("hold") as? Boolean
            check(group != null && groupId.matches(group) && group !in enrollments &&
                payload.length() == (if (transition == null) 6 else 8) && payload.opt("localGroup") == group && batch != null &&
                batch.length() == 2 && batch.opt("id") == group && size != null && size > 0 &&
                entering != null && before.opt("hold") == !entering) { "留存批次不一致。" }
            val current = groups.getOrPut(group) { HoldBatch(size, entering) }
            check(current.size == size && current.entering == entering && current.members.size < size &&
                current.members.add(id)) { "留存批次不一致。" }
            0
        }
        check(transition == null || (order == 0 && after.get("hold") == false)) { "改型待办变更必须发生在退出留存时。" }
        steps.getOrPut(id) { mutableListOf() }.add(Step(at, order, before, after, transition))
    }

    fun hasSteps(id: String) = id in steps

    fun beforeStudy(id: String, at: Long, card: JSONObject) {
        val changes = steps[id] ?: return
        consume(id, changes, card, at)
        studied(id, at)
    }

    fun verify(cards: Map<String, JSONObject>) {
        check(groups.values.all { it.members.size == it.size }) { "留存批次不一致。" }
        for ((id, changes) in steps) consume(id, changes, cards.getValue(id), null)
        kinds.verify()
    }

    private fun consume(id: String, changes: MutableList<Step>, card: JSONObject, studyAt: Long?) {
        var time = latest[id] ?: 0L
        var held = false
        var order = 0
        var until: Long? = null
        var index = positions[id] ?: 0
        if (id !in positions) changes.sortWith(compareBy<Step> { it.at }.thenBy { it.order })
        while (index < changes.size) {
            val step = changes[index]
            if (studyAt != null && step.at >= studyAt) {
                check(step.at != studyAt) { "队列事件与学习时间重叠。" }
                break
            }
            index++
            if (step.order == 0) {
                check(studyAt == null && step.at > time && until == null) { "留存事件顺序不一致。" }
                if (!held) kinds.entering(id, card, step.at)
                verifyState(card, step.before, null, held)
                if (held) kinds.release(id, card, step.after, step.transition)
                held = !held
                verifyState(card, step.after, null, held)
                if (held) kinds.entered(id, card, step.at)
            } else {
                check(!held && ((step.at > time && step.order == 1) ||
                    (step.at == time && order > 0 && step.order == order + 1))) { "搁置事件顺序不一致。" }
                verifyState(card, step.before, until)
                until = if (until != null) null else DesktopBurials.deadline(step.at, step.after)
                verifyState(card, step.after, until)
            }
            time = step.at
            order = step.order
        }
        positions[id] = index
        if (studyAt != null) {
            check(until == null) { "学习前搁置尚未解除。" }
            return
        }
        if (held) {
            // 只从已重放的原队列推导来源。当前标签和停用状态须另行核对。
            val source = when {
                kinds.fromReview(id) -> "convertedReview"
                card.get("kind") == "cloze" && card.get("enabled") == true &&
                    card.get("readingEnabled") == false -> "review"
                card.get("enabled") == false &&
                    card.get("readingEnabled") == true -> "todo"
                else -> error("留存前的队列无法核对。")
            }
            card.put("retentionSource", source).put("enabled", false).put("readingEnabled", false)
        }
        // 只还原限制，不改变算法到期日。是否仍生效由离线队列按当前时间判断。
        if (until != null) card.put("buriedUntil", until).put("readingBuriedUntil", until)
    }

    private fun verifyState(card: JSONObject, schedule: JSONObject, until: Long?, held: Boolean? = null) {
        val reading = schedule.getJSONObject("reading")
        check(schedule.length() == (if (until == null) 5 else 6) &&
            schedule.get("buried") == (until != null) && schedule.opt("buriedUntil") == until &&
            schedule.get("hold") == (held == true) && schedule.get("leech") == false &&
            reading.length() == 5 && reading.get("enabled") == (if (held != true && card.getBoolean("readingEnabled")) 1 else 0) &&
            reading.get("due_at") == card.get("readingDueAt") && reading.get("reps") == card.get("readingReps") &&
            reading.get("interval_ms") == card.get("readingIntervalMs") &&
            reading.get("last_read_at") == card.get("readingLastAt")) { if (held != null) "留存与待办排程不一致。" else "搁置与待办排程不一致。" }
        if (card.get("kind") != "cloze" && (card.optJSONObject("state")?.length() ?: 0) == 0) {
            check(schedule.get("review") === JSONObject.NULL)
            return
        }
        val review = schedule.getJSONObject("review")
        val state = card.getJSONObject("state")
        check(review.length() == 6 && review.get("enabled") == (if (held == true || !card.getBoolean("enabled")) 0 else 1) && review.get("stage") == card.get("stage") &&
            review.get("due_at") == card.get("dueAt") && review.get("day_learning") == state.optInt("dayLearning", 0) &&
            review.get("algorithm_version") == card.optString("algorithmVersion", "ts-fsrs/6.0.0:FSRS-6") &&
            JSONObject(review.get("state") as String).toString() == state.toString()) { if (held != null) "留存与复习排程不一致。" else "搁置与复习排程不一致。" }
    }
}
