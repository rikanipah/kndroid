package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** 改型不会删除复习表中的旧记忆。先按原队列重放，到留存入口再切换到当前类型。 */
internal class HeldKinds {
    val previous = mutableMapOf<String, String>()
    private val pending = mutableMapOf<String, String>()
    private val initial = mutableMapOf<String, JSONObject>()
    private val converted = mutableSetOf<String>()
    val reviewIds = mutableSetOf<String>()

    fun stage(db: SQLiteDatabase, cards: Map<String, JSONObject>, trash: DesktopTrash) {
        db.rawQuery("SELECT node_id,eligible,node_alive_cloze,enabled,state FROM review_cards", null).use { r ->
            while (r.moveToNext()) {
                val id = r.getString(0)
                val card = cards.getValue(id)
                val cloze = card.get("kind") == "cloze"
                val active = if (cloze && trash.version(id) == null) "1" else "0"
                check(reviewIds.add(id) && r.getString(1) == active && r.getString(2) == active &&
                    (cloze || r.getString(3) == "0")) { "改型后的复习资格不一致。" }
                if (!cloze) {
                    // 旧库可能在改型之后才首次抓取正文版本。还需由留存入口证明原复习身份。
                    check(previous.getOrPut(id) { "cloze" } == "cloze")
                }
                if (id in previous) initial[id] = JSONObject(r.getString(4))
            }
        }
        for ((id, kind) in previous) {
            val card = cards.getValue(id)
            val current = card.getString("kind")
            check(kind != current && (id in reviewIds) == (kind == "cloze" || current == "cloze"))
            pending[id] = current
            // 未启用的检测卡仍按待办重放，启用时由 enroll 切回复习身份。
            if (current == "cloze") card.put("kind", kind)
        }
    }

    fun enrolling(id: String, card: JSONObject) {
        if (previous[id] == "cloze") {
            card.put("kind", "cloze")
            initial.remove(id)
        }
    }

    private fun seed(id: String, card: JSONObject, at: Long, created: Boolean) {
        val state = initial.remove(id) ?: return
        val due = ReviewReplay.millis(state.get("dueAt"))
        check(state.get("cardId") == id && state.get("state") == 0 && state.get("lapses") == 0 &&
            state.get("reps") == 0 && state.get("scheduleStatus") == "new" && state.isNull("lastReviewAt") &&
            state.get("stability") == 0 && state.get("difficulty") == 0 && state.get("learningStep") == 0 &&
            state.get("scheduledDays") == 0 && (if (created) due >= at else due == card.getLong("dueAt"))) {
            "留存改型的初始复习状态不一致。"
        }
        card.put("state", state).put("dueAt", due)
    }

    fun entering(id: String, card: JSONObject, at: Long) {
        if (previous[id] == "cloze") seed(id, card, at, false)
    }

    fun entered(id: String, card: JSONObject, at: Long) {
        val current = pending.remove(id) ?: return
        if (card.getBoolean("enabled")) {
            check(previous[id] == "cloze" && current != "cloze")
            converted.add(id)
        }
        card.put("kind", current)
        if (current == "cloze") seed(id, card, at, true)
    }

    fun fromReview(id: String) = id in converted

    fun release(id: String, card: JSONObject, after: JSONObject, transition: Pair<JSONObject, JSONObject>?) {
        check(converted.remove(id) == (transition != null)) { "改型退出与待办来源不一致。" }
        if (transition == null) return
        val (info, payload) = transition
        val origin = card.getJSONObject("readingOrigin").contentFields()
        val shift = info.getJSONObject("todoShift")
        check(shift.length() == 2)
        for ((key, side) in listOf("todoBefore" to "previous", "todoAfter" to "next")) {
            val values = payload.getJSONArray(key)
            val row = shift.getJSONObject(side)
            check(values.length() == 3 && values.getJSONObject(0).contentFields() == origin &&
                values.isNull(1) && values.isNull(2) && row.length() == 2 &&
                row.getJSONObject("origin").contentFields() == origin && row.get("pending") === JSONObject.NULL) {
                "改型退出的待办来源不一致。"
            }
        }
        val due = after.getJSONObject("reading").get("due_at")
        check(due is Long && due in 1L..9007199254740991L && card.get("readingReps") == 0)
        card.put("enabled", false).put("readingEnabled", true).put("readingDueAt", due)
    }

    fun verify() {
        check(pending.isEmpty() && initial.isEmpty()) { "卡片改型缺少对应的留存记录。" }
    }
}
