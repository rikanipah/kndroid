package com.incremental.reading

import org.json.JSONObject

/** 整库恢复时核对触发难记的评价和后续学习，分开重放算法状态与队列变化。 */
internal class DesktopLeeches {
    private data class Effect(val event: String, val at: Long, val undone: Boolean, val pauseDue: Long?)
    private val effects = mutableMapOf<String, Effect>()

    // 复习按评分时间读取。仅标注时可继续复习，暂停后只能进入待办。
    fun markedBefore(id: String, at: Long): Boolean {
        val previous = effects[id] ?: return false
        check(!previous.undone && previous.pauseDue == null && previous.at < at) { "难记后复习队列不一致。" }
        return true
    }

    fun pausedBefore(id: String, at: Long): Boolean {
        val effect = effects[id] ?: return false
        check(!effect.undone && effect.pauseDue != null && effect.at < at) { "难记后待办队列不一致。" }
        return true
    }

    fun checkGrade(op: JSONObject, card: JSONObject, before: JSONObject, after: JSONObject): JSONObject {
        val details = JSONObject(op.getString("details"))
        val settings = details.optJSONObject("settings")
        val threshold = settings?.opt("leechThreshold") as? Int ?: 0
        val lapses = after.getInt("lapses")
        val triggered = op.get("rating") == 1 && lapses > before.getInt("lapses") &&
            threshold in 1..1000000 && lapses >= threshold && (lapses - threshold) % ((threshold + 1) / 2) == 0
        check(triggered == details.has("leechEffect")) { "难记触发条件与评价不一致。" }
        if (!triggered) {
            check(!before.has("_pauseOrigin") && !after.has("_pauseOrigin"))
            return op
        }
        val id = op.getString("nodeId")
        val effect = details.getJSONObject("leechEffect")
        val action = checkNotNull(settings).get("leechAction")
        val paused = action == "suspend"
        check(action in setOf("tag", "suspend") &&
            before.get("stage") == 2 && lapses == before.getInt("lapses") + 1 &&
            effect.length() == 2 && !after.has("_pauseOrigin") && (id !in effects || op.isNull("undoneAt"))) { "难记评价与复习状态不一致。" }
        for ((key, step) in listOf("previous" to before, "after" to after)) {
            val side = effect.getJSONObject(key)
            val push = step.getJSONObject("_push")
            check(side.length() == 7 && side.get("tag") == step.get("_leech") &&
                side.get("reviewEnabled") == step.get("enabled") && side.get("pushEnabled") == push.get("enabled") &&
                side.get("pushDueAt") == push.get("due_at") && side.get("pushIntervalMs") == push.get("interval_ms") &&
                side.get("pushReps") == push.get("reps") && side.get("pushLastReadAt") == push.get("last_read_at")) {
                "难记记录与操作快照不一致。"
            }
        }
        val due = after.getJSONObject("_push").get("due_at")
        val pauseDue = if (paused) {
            val origin = card.getJSONObject("readingOrigin")
            val change = before.optJSONObject("_pauseOrigin")
            check(due is Long && due in 1L..9007199254740991L && origin.get("paused") == false &&
                change != null && change.length() == 2 &&
                change.getJSONObject("before").contentFields() == origin.contentFields() &&
                change.getJSONObject("after").contentFields() == JSONObject(origin.toString()).put("paused", true).contentFields()) {
                "难记暂停来源不一致。"
            }
            due
        } else {
            check(!before.has("_pauseOrigin"))
            null
        }
        effects[id] = Effect(op.getString("id"), op.getLong("reviewedAt"), !op.isNull("undoneAt"), pauseDue)
        // 只向普通复习重放器传递算法部分，写入本机日志的原始评价保留完整副作用。
        details.remove("leechEffect")
        return JSONObject(op.toString()).put("details", details.toString())
    }

    fun prepare(ops: List<JSONObject>, cards: Map<String, JSONObject>, history: DesktopQueueHistory) {
        if (effects.isEmpty()) return
        for (op in ops) {
            val id = op.getString("nodeId")
            val effect = effects[id] ?: continue
            check(!history.hasSteps(id)) { "难记与其他队列操作交错。" }
            if (op.get("id") == effect.event) continue
            if (op.get("kind") != "schedule") continue
            val target = JSONObject(op.getString("details")).getJSONObject("target")
            if (target.get("id") != effect.event) {
                check(op.getLong("reviewedAt") < effect.at)
                continue
            }
            val before = JSONObject(op.getString("beforeState"))
            val review = before.getJSONObject("review")
            val push = before.getJSONObject("reading")
            val paused = effect.pauseDue != null
            val due = cards.getValue(id).get("readingDueAt")
            check(effect.undone && before.get("leech") == true && review.get("enabled") == (if (paused) 0 else 1) &&
                push.get("enabled") == (if (paused) 1 else 0) && push.get("due_at") == (effect.pauseDue ?: due) &&
                push.get("reps") == 0 && push.get("interval_ms") == 0 && push.get("last_read_at") === JSONObject.NULL) {
                "难记撤销前的排程不一致。"
            }
            // 撤销前先还原本次标签与队列变化，原评价与撤销的算法快照继续双向校验。
            before.put("leech", false)
            review.put("enabled", 1)
            push.put("enabled", 0).put("due_at", due)
            op.put("beforeState", before.toString())
        }
    }

    fun restore(cards: Map<String, JSONObject>): Set<String> {
        val tagged = mutableSetOf<String>()
        for ((id, effect) in effects) {
            if (effect.undone) continue
            val card = cards.getValue(id)
            check(card.getInt("lapses") > 0 && card.getBoolean("enabled"))
            tagged.add(id)
            if (effect.pauseDue != null) {
                card.put("enabled", false).put("readingEnabled", true).put("readingDueAt", effect.pauseDue)
                card.getJSONObject("readingOrigin").put("paused", true)
            }
        }
        return tagged
    }
}
