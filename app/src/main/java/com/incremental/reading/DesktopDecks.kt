package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** 保留已删除牌组的历史凭据，只向离线界面提供有效牌组。历史事件按桌面顺序核对最新投影。 */
internal class DesktopDecks(db: SQLiteDatabase, root: JSONObject, cards: Map<String, JSONObject>) {
    val systemProof: JSONObject
    val latestTitles = JSONObject()
    val prerequisiteHeads = JSONObject()
    val relationHeads = JSONObject()
    val events = linkedSetOf<String>()
    private val standard = "review-deck:default"
    private val decks = linkedMapOf<String, JSONObject>()
    private val titles = hashMapOf<String, Map<String, Any?>>()
    val memberships = JSONObject()
    private val moves = hashMapOf<String, MutableList<Pair<Long, String>>>()

    // 桌面按时间和事件编号排序。只用评价发生前已有的归属，默认牌组无需首次移入事件。
    fun deckAt(card: String, time: Long): String {
        val history = moves[card] ?: return standard
        var lo = 0
        var hi = history.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (history[mid].first <= time) lo = mid + 1 else hi = mid
        }
        return if (lo == 0) standard else history[lo - 1].second
    }

    init {
        val deleted = hashMapOf<String, Long>()
        db.rawQuery("SELECT id,parent_id,title,position,deleted_at FROM review_decks ORDER BY position,id", null).use { r ->
            while (r.moveToNext()) {
                val id = r.getString(0)
                val parent = if (r.isNull(1)) null else r.getString(1)
                val position = r.getString(3).toLong()
                if (!r.isNull(4)) {
                    val at = r.getString(4).toLong()
                    check(id != standard && at in 0L..9007199254740991L)
                    deleted[id] = at
                }
                check(id.startsWith("review-deck:") && id.length > 12 && r.getString(2).isNotBlank())
                check(if (id == standard) parent == null && position == -999999L
                    else position in -999998L..9007199254740991L)
                val row = JSONObject().put("id", id).put("parentId", parent ?: JSONObject.NULL)
                    .put("title", r.getString(2)).put("position", position)
                check(decks.put(id, row) == null)
            }
        }
        DeckTree.validate(decks)
        val system = SystemTree()
        val links = DesktopLinks(cards)
        db.rawQuery("""SELECT event_id,scope,a_id,b_id,state,payload,updated_at FROM memory_events
            ORDER BY updated_at,event_id""", null).use { r ->
            while (r.moveToNext()) {
                val id = r.getString(0)
                val scope = r.getString(1)
                val a = r.getString(2)
                val b = r.getString(3)
                val raw = r.getString(5)
                val at = r.getString(6).toLong()
                val state = r.getString(4)
                check((state == "on" || scope in setOf("relation", "prerequisite", "review_deck", "system_card_parent", "system_folder") && state == "off") && at in 0..9007199254740991L)
                val parts = listOf(scope, a, b, state).map(ContentChecks::quote) + raw + at.toString()
                val digest = MessageDigest.getInstance("SHA-256").digest(parts.joinToString(",", "[", "]").toByteArray())
                check(id == "memory:" + digest.joinToString("") { "%02x".format(it.toInt() and 255) } &&
                    events.add(id)) { if (scope in setOf("relation","prerequisite")) "关系事件摘要不一致。" else "牌组事件摘要不一致。" }
                val payload = JSONObject(raw)
                when (scope) {
                    "system_folder", "system_card", "system_card_parent" ->
                        system.record(scope, a, b, state, payload, at, id)
                    "relation" -> {
                        RelationSync.record(relationHeads, a, b, state, payload, at, id)
                        if (state == "off") links.remove(a, b) else links.accept(scope, a, b, payload)
                    }
                    "prerequisite" -> {
                        PrerequisiteSync.record(prerequisiteHeads, a, b, state, payload, at, id)
                        if (state == "off") links.removePrerequisite(a, b) else links.accept(scope, a, b, payload)
                    }
                    "review_deck" -> {
                        check(b == "__container__" && a in decks)
                        if (state == "off") {
                            check(raw == "{}")
                            latestTitles.put(a, DeckTree.deletedHead(a, latestTitles.optJSONObject(a), at, id))
                            continue
                        }
                        check(payload.length() == 3 &&
                            payload.get("title") is String && payload.getString("title").isNotBlank() &&
                            (payload.get("position") is Int || payload.get("position") is Long) &&
                            (payload.get("parentId") === JSONObject.NULL || payload.get("parentId") as String in decks.keys))
                        latestTitles.put(a, JSONObject(raw).put("time", at).put("event", id))
                        titles[a] = payload.contentFields()
                    }
                    "review_deck_card" -> {
                        check(b == "__membership__" && a in cards && payload.length() == 1)
                        val target = payload.get("containerId") as String
                        check(target in decks)
                        moves.getOrPut(a) { mutableListOf() }.add(at to target)
                        memberships.put(a, JSONObject().put("deck", target).put("at", at).put("event", id))
                    }
                    else -> error("尚不能完整恢复此类关系。")
                }
            }
        }
        for ((id, row) in decks) {
            if (id == standard && id !in titles) {
                latestTitles.put(id, JSONObject(row.toString()).put("time", -1))
                continue
            }
            val head = latestTitles.optJSONObject(id)
            check((head?.optBoolean("deleted") == true) == (id in deleted) &&
                (id !in deleted || deleted.getValue(id) <= head!!.getLong("time"))) {
                "牌组删除标记与最新事件不一致。"
            }
            val latest = titles[id] ?: error("缺少牌组事件。")
            check(latest["title"] == row.get("title") && latest["parentId"] == row.contentFields()["parentId"] &&
                (latest["position"] as Number).toLong() == row.getLong("position")) { "牌组与最新事件不一致。" }
        }
        for (id in deleted.keys) decks.remove(id)
        if (deleted.isNotEmpty()) DeckTree.validate(decks)
        val reviewed = mutableSetOf<String>()
        db.rawQuery("SELECT node_id,review_deck_id FROM review_cards", null).use { r ->
            while (r.moveToNext()) {
                val id = r.getString(0)
                check(reviewed.add(id))
                val deck = r.getString(1)
                check(deck in decks && deck == deckAt(id, Long.MAX_VALUE)) { "复习卡归属与牌组事件不一致。" }
                if (!memberships.has(id)) memberships.put(id, JSONObject().put("deck", standard)
                    .put("at", -1).put("event", ""))
                cards.getValue(id).put("deckId", deck)
            }
        }
        check(memberships.length() == reviewed.size && cards.all { (id, card) -> card.get("kind") != "cloze" || id in reviewed })
        systemProof = system.restore(db, root, cards)
        links.finish(db, root)
        root.put("decks", JSONArray(decks.values.toList()))
    }
}

