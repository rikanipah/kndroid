package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** 只从已核对牌组归属的首次启用记录重建普通 FSRS 复习。保留原始评价，逐条核对撤销前后状态。 */
internal class DesktopReviews(private val cards: Map<String, JSONObject>) {
    val leeches = DesktopLeeches()
    val grades = linkedMapOf<String, JSONObject>()
    private val starts = hashMapOf<String, Long>()


    fun enroll(id: String, at: Long, before: JSONObject, after: JSONObject, payload: JSONObject, info: JSONObject) {
        val card = cards.getValue(id)
        check(card.get("kind") == "cloze" && starts.put(id, at) == null)
        check(payload.length() == 7 && payload.get("compensation") == false &&
            payload.get("localClear") === JSONObject.NULL && payload.get("localGroup") == info.get("groupId") &&
            info.length() == 5 && info.get("category") == "review" && info.get("operation") == "enroll-review")
        // 只有确认启用前后待办参数完全不变，才可按普通启用记录处理。
        val origin = card.getJSONObject("readingOrigin").contentFields()
        val shift = info.getJSONObject("todoShift")
        check(shift.length() == 2)
        for ((key, side) in listOf("todoBefore" to "previous", "todoAfter" to "next")) {
            val values = payload.getJSONArray(key)
            val row = shift.getJSONObject(side)
            check(values.length() == 3 && values.getJSONObject(0).contentFields() == origin &&
                values.isNull(1) && values.isNull(2) && row.length() == 2 &&
                row.getJSONObject("origin").contentFields() == origin && row.get("pending") === JSONObject.NULL)
        }
        for ((schedule, enabled) in listOf(before to 0, after to 1)) {
            val reading = schedule.getJSONObject("reading")
            val review = schedule.getJSONObject("review")
            val state = JSONObject(review.getString("state"))
            val due = if (enabled == 0) card.getLong("readingDueAt") else at
            check(schedule.get("hold") == false && schedule.get("leech") == false && schedule.get("buried") == false &&
                reading.get("enabled") == 1 - enabled && reading.get("due_at") == card.get("readingDueAt") &&
                reading.get("interval_ms") == 0 && reading.get("reps") == 0 && reading.get("last_read_at") === JSONObject.NULL &&
                review.get("enabled") == enabled && review.get("stage") == 0 && review.get("day_learning") == 0 &&
                ReviewReplay.supports(review.get("algorithm_version")) && review.getLong("due_at") == due &&
                state.get("cardId") == id && state.get("state") == 0 && state.get("reps") == 0 &&
                state.get("lapses") == 0 && state.get("lastReviewAt") === JSONObject.NULL &&
                ReviewReplay.millis(state.get("dueAt")) == due)
        }
        card.put("enabled", true).put("readingEnabled", false).put("dueAt", at)
            .put("algorithmVersion", after.getJSONObject("review").getString("algorithm_version"))
            .put("state", JSONObject(after.getJSONObject("review").getString("state")))
    }

    // 操作前的模型来自桌面评价快照，不能用本次评分采用的模型替代。
    val previousModels = mutableMapOf<String, String>()

    fun load(db: SQLiteDatabase, ops: MutableList<JSONObject>, decks: DesktopDecks,
             folders: Map<String, DesktopPromotions.Origin>) {
        db.rawQuery("""SELECT r.event_id,r.node_id,r.reviewed_at,r.rating,r.algorithm_version,r.before_state,
            r.after_state,r.details,r.undone_at,s.before_state,s.after_state,r.before_stage FROM review_log r
            LEFT JOIN study_operations s ON s.event_id=r.event_id AND s.kind='fsrs' AND r.node_id=s.node_id
            AND r.reviewed_at=s.reviewed_at AND r.undone_at IS s.undone_at ORDER BY r.reviewed_at""", null).use { r ->
            while (r.moveToNext()) {
                val event = r.getString(0)
                val id = r.getString(1)
                val time = r.getString(2).toLong()
                val rating = r.getString(3).toInt()
                val version = r.getString(4)
                check(event.isNotBlank() && !event.startsWith("schedule:") && ReviewReplay.supports(version))
                val card = cards.getValue(id)
                val details = JSONObject(r.getString(7))
                val clear = details.getJSONObject("clearObservation")
                check(clear.get("cardId") == id && clear.get("eventId") == event &&
                    clear.get("clearId") === JSONObject.NULL)
                val log = details.getJSONObject("revlog")
                val deck = decks.deckAt(id, time)
                val original = folders[id]
                val folder = if (original != null && time <= original.deletedAt) original.folder else card.get("folderId")
                check(details.get("deckId") == deck) { "复习日志与当时的牌组归属不一致。" }
                check(log.get("rating") == rating &&
                    log.get("cardId") == id && ReviewReplay.millis(log.get("reviewTime")) == time)
                check(!r.isNull(9) && !r.isNull(10)) { "复习操作快照缺失。" }
                val steps = listOf(JSONObject(r.getString(9)), JSONObject(r.getString(10)))
                val priorModel = steps[0].getString("algorithm_version")
                check(ReviewReplay.supports(priorModel) && previousModels.put(event, priorModel) == null)
                if (priorModel != version) check(details.getJSONObject("settings").get("fsrsVersion") ==
                    version.substringAfter(':')) { "切换模型的评价与参数不一致。" }
                val alreadyMarked = leeches.markedBefore(id, time)
                val triggered = details.has("leechEffect")
                check(!alreadyMarked || r.isNull(8)) { "难记后的复习撤销仍需核对。" }
                for (i in 0..1) {
                    val step = steps[i]
                    val marked = alreadyMarked || (triggered && i == 1)
                    val paused = triggered && i == 1 && details.getJSONObject("settings").get("leechAction") == "suspend"
                    val reading = if (paused) 1 else 0
                    val state = JSONObject(r.getString(5 + i))
                    val push = step.getJSONObject("_push")
                    check(step.get("_leech") == marked) { "复习难记标签与历史不一致。" }
                    check(step.isNull("_localClear") &&
                        step.get("buried_until") == 0 && step.get("folder_id") == folder &&
                        push.get("node_id") == id && push.get("enabled") == reading && push.get("eligible") == reading &&
                        (paused || push.get("due_at") == card.get("readingDueAt")) && push.get("reps") == 0 &&
                        push.get("interval_ms") == 0 && push.get("last_read_at") === JSONObject.NULL)
                    check(step.get("node_id") == id && step.get("algorithm_version") == (if (i == 0) priorModel else version) &&
                        step.get("review_deck_id") == deck && step.get("enabled") == 1 - reading &&
                        step.get("state") == r.getString(5 + i) && state.get("cardId") == id &&
                        step.get("stage") == state.get("state") && step.get("reps") == state.get("reps") &&
                        step.get("lapses") == state.get("lapses") && step.getLong("due_at") == ReviewReplay.millis(state.get("dueAt")))
                    if (i == 0) check(r.getString(11) == state.get("state").toString())
                    else check(ReviewReplay.millis(state.get("lastReviewAt")) == time)
                }
                val op = JSONObject().put("id", event).put("kind", "fsrs").put("nodeId", id)
                    .put("reviewedAt", time).put("rating", rating).put("algorithmVersion", version)
                    .put("beforeState", r.getString(5)).put("afterState", r.getString(6)).put("details", r.getString(7))
                    .put("undoneAt", if (r.isNull(8)) JSONObject.NULL else r.getString(8).toLong())
                check(grades.put(event, op) == null)
                ops.add(leeches.checkGrade(op, card, steps[0], steps[1]))
            }
        }
    }

    // 桌面上从未加入复习的检测卡仍留在待办。不得伪造启用事件或接受已有评分的卡。
    private fun initialReviews(db: SQLiteDatabase): Set<String> {
        val initial = mutableSetOf<String>()
        db.rawQuery("""SELECT node_id,state FROM review_cards WHERE enabled=0 AND stage=0
            AND day_learning=0 AND reps=0 AND lapses=0 AND last_review_at IS NULL""", null).use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getString(0)
                val card = cards.getValue(id)
                if (id in starts || card.getString("kind") != "cloze") continue
                val state = JSONObject(rows.getString(1))
                check(state.get("cardId") == id && state.get("scheduleStatus") == "new" &&
                    state.isNull("lastReviewAt") && ReviewReplay.millis(state.get("dueAt")) == card.getLong("dueAt") &&
                    listOf("state", "reps", "lapses", "stability", "difficulty", "learningStep", "scheduledDays")
                        .all { state.get(it) == 0 }) { "未启用的检测卡与初始排程不一致。" }
                card.put("state", state)
                initial.add(id)
            }
        }
        return initial
    }

    fun replay(root: JSONObject, batch: ReviewChanges.Batch, history: DesktopQueueHistory,
               independent: SQLiteDatabase? = null) {
        val initial = independent?.let(::initialReviews) ?: emptySet()
        check(starts.keys + initial == cards.filterValues { it.get("kind") == "cloze" }.keys)
        check(batch.undos.size + batch.grades.size == grades.size)
        for (grade in grades.values) check(grade.getLong("reviewedAt") >= starts.getValue(grade.getString("nodeId")))
        ReviewChanges.replayRestored(root, cards, batch, history, previousModels)
    }

    fun verify(db: SQLiteDatabase, reviewIds: Set<String>, trash: DesktopTrash) {
        val remaining = reviewIds.toMutableSet()
        db.rawQuery("""SELECT node_id,state,due_at,stage,reps,lapses,review_deck_id,folder_id,learning_step,
            day_learning,last_review_at,algorithm_version,enabled,buried_until FROM review_cards""", null).use { r ->
            while (r.moveToNext()) {
                val id = r.getString(0)
                check(remaining.remove(id))
                val card = cards.getValue(id)
                check(!r.isNull(13) && r.getString(13) == card.getLong("buriedUntil").toString()) {
                    "复习搁置截止时间与历史不一致。"
                }
                val expected = if (card.getBoolean("enabled")) "1" else "0"
                val prior = trash.review(id)
                check(!r.isNull(12) && (if (prior == null) r.getString(12) == expected
                    else r.getString(12) == "0" && prior == expected)) {
                    "复习启用状态与历史不一致。"
                }
                val state = card.getJSONObject("state")
                val last = if (state.isNull("lastReviewAt")) null else ReviewReplay.millis(state.get("lastReviewAt"))
                check(JSONObject(r.getString(1)).toString() == state.toString() &&
                    r.getString(2).toLong() == card.getLong("dueAt") && r.getString(3).toInt() == card.getInt("stage") &&
                    r.getString(4).toInt() == state.getInt("reps") && r.getString(5).toInt() == card.getInt("lapses") &&
                    r.getString(6) == card.get("deckId") && r.getString(7) == card.get("folderId") &&
                    r.getString(8).toInt() == state.getInt("learningStep") &&
                    r.getString(9).toInt() == state.optInt("dayLearning", 0) &&
                    (if (r.isNull(10)) null else r.getString(10).toLong()) == last && r.getString(11) == card.optString("algorithmVersion", "ts-fsrs/6.0.0:FSRS-6")) {
                    "重放结果与桌面复习排程不一致。"
                }
            }
        }
        check(remaining.isEmpty())
    }
}
