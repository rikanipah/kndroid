package com.incremental.reading

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 本地离线 SQLite 存储：保存牌组/卡片/关系/先修/复习状态快照、幂等 op 日志与同步配置。
 */
class Db(context: Context) : SQLiteOpenHelper(context, "library.sqlite", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS kv_store(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS review_log(event_id TEXT PRIMARY KEY, node_id TEXT, reviewed_at INTEGER, rating INTEGER," +
                "algorithm_version TEXT, before_state TEXT, after_state TEXT, details TEXT, undone_at INTEGER)"
        )
        db.execSQL("CREATE TABLE IF NOT EXISTS sync_pending(event_id TEXT PRIMARY KEY, op TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    fun getKv(key: String): String? {
        readableDatabase.rawQuery("SELECT value FROM kv_store WHERE key=?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun setKv(key: String, value: String) {
        val cv = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        writableDatabase.insertWithOnConflict("kv_store", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun loadSnapshot(): String {
        val existing = getKv("library_snapshot")
        if (!existing.isNullOrBlank()) return existing
        val init = JSONObject().apply {
            put("decks", JSONArray().put(
                JSONObject().put("id", "review-deck:default").put("parentId", JSONObject.NULL).put("title", "默认牌组").put("position", -999999)
            ))
            put("cards", JSONArray())
            put("relations", JSONArray())
            put("prerequisites", JSONArray())
        }
        val text = init.toString()
        setKv("library_snapshot", text)
        return text
    }

    fun saveSnapshot(json: String) {
        setKv("library_snapshot", json)
    }

    fun queueOp(opJson: String) {
        val op = JSONObject(opJson)
        val id = op.optString("id", UUID.randomUUID().toString())
        val cv = ContentValues().apply {
            put("event_id", id)
            put("op", opJson)
        }
        writableDatabase.insertWithOnConflict("sync_pending", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        recordReviewOp(op)
    }

    fun recordReviewOp(op: JSONObject): Boolean {
        if (op.optString("kind") != "fsrs") return false
        val cv = ContentValues().apply {
            put("event_id", op.getString("id"))
            put("node_id", op.optString("nodeId"))
            put("reviewed_at", op.optLong("reviewedAt"))
            put("rating", op.optInt("rating", 1))
            put("algorithm_version", op.optString("algorithmVersion", "ts-fsrs/6.0.0:FSRS-6"))
            put("before_state", op.optString("beforeState", "null"))
            put("after_state", op.optString("afterState", "null"))
            put("details", op.optString("details", "{}"))
            if (op.isNull("undoneAt")) putNull("undone_at") else put("undone_at", op.optLong("undoneAt"))
        }
        return writableDatabase.insertWithOnConflict("review_log", null, cv, SQLiteDatabase.CONFLICT_IGNORE) > 0L
    }

    fun knownOpIds(): Set<String> {
        val ids = mutableSetOf<String>()
        readableDatabase.rawQuery("SELECT event_id FROM review_log", null).use { c ->
            while (c.moveToNext()) ids.add(c.getString(0))
        }
        return ids
    }

    fun pendingOps(): List<Pair<String, JSONObject>> {
        val list = mutableListOf<Pair<String, JSONObject>>()
        readableDatabase.rawQuery("SELECT event_id, op FROM sync_pending", null).use { c ->
            while (c.moveToNext()) list.add(c.getString(0) to JSONObject(c.getString(1)))
        }
        return list
    }

    fun clearPendingIds(ids: Collection<String>) {
        val db = writableDatabase
        for (id in ids) db.delete("sync_pending", "event_id=?", arrayOf(id))
    }

    fun loadSyncConfig(): JSONObject {
        val existing = getKv("sync_config")
        if (!existing.isNullOrBlank()) return JSONObject(existing)
        val cfg = JSONObject().apply {
            put("deviceId", "android-" + UUID.randomUUID().toString().take(8))
            put("deviceName", "安卓手机")
            put("enabled", false)
            put("port", 38641)
            put("passphrase", "")
            put("peers", JSONArray())
            put("connected", false)
            put("lastOk", 0L)
            put("pulled", 0)
            put("pushed", 0)
            put("conflicts", 0)
            put("failures", 0)
        }
        setKv("sync_config", cfg.toString())
        return cfg
    }

    fun saveSyncConfig(cfg: JSONObject) {
        setKv("sync_config", cfg.toString())
    }

    /** 将同步拉取到的内容版本与操作归并进本地离线快照。 */
    fun mergeSyncedData(versions: List<JSONObject>, ops: List<JSONObject>) {
        val root = JSONObject(loadSnapshot())
        val decksArr = root.optJSONArray("decks") ?: JSONArray()
        val cardsArr = root.optJSONArray("cards") ?: JSONArray()
        val relArr = root.optJSONArray("relations") ?: JSONArray()
        val preArr = root.optJSONArray("prerequisites") ?: JSONArray()

        val decksById = linkedMapOf<String, JSONObject>()
        for (i in 0 until decksArr.length()) {
            val d = decksArr.getJSONObject(i)
            decksById[d.getString("id")] = d
        }
        if (!decksById.containsKey("review-deck:default")) {
            decksById["review-deck:default"] = JSONObject()
                .put("id", "review-deck:default").put("parentId", JSONObject.NULL)
                .put("title", "默认牌组").put("position", -999999)
        }

        val cardsById = linkedMapOf<String, JSONObject>()
        for (i in 0 until cardsArr.length()) {
            val c = cardsArr.getJSONObject(i)
            cardsById[c.getString("id")] = c
        }

        // 1. 归并内容版本（标题、正面、背面、卡片类型、直属父级）
        for (v in versions) {
            val nodeId = v.optString("nodeId", "")
            if (nodeId.isEmpty() || v.optBoolean("deleted", false)) continue
            val kind = v.optString("kind", "cloze")
            if (kind == "folder") continue
            val existing = cardsById[nodeId] ?: JSONObject().apply {
                put("id", nodeId)
                put("kind", kind)
                put("parentId", JSONObject.NULL)
                put("title", "")
                put("content", "")
                put("answer", "")
                put("revision", 1)
                put("deckId", "review-deck:default")
                put("enabled", kind == "cloze")
                put("stage", 0)
                put("dueAt", 0L)
                put("buriedUntil", 0L)
                put("state", JSONObject.NULL)
                put("tags", JSONArray())
                put("lapses", 0)
            }
            existing.put("kind", kind)
            existing.put("title", v.optString("title", existing.optString("title")))
            existing.put("content", v.optString("content", existing.optString("content")))
            existing.put("answer", v.optString("answer", existing.optString("answer")))
            if (!v.isNull("parentId")) existing.put("parentId", v.optString("parentId"))
            cardsById[nodeId] = existing
        }

        // 2. 归并复习/记忆事件操作
        val relSet = linkedSetOf<String>()
        val relList = mutableListOf<JSONObject>()
        for (i in 0 until relArr.length()) {
            val r = relArr.getJSONObject(i)
            val key = "${r.optString("parentId")}|${r.optString("childId")}|${r.optString("kind")}"
            if (relSet.add(key)) relList.add(r)
        }
        val preSet = linkedSetOf<String>()
        val preList = mutableListOf<JSONObject>()
        for (i in 0 until preArr.length()) {
            val p = preArr.getJSONObject(i)
            val key = "${p.optString("prerequisiteId")}|${p.optString("dependentId")}"
            if (preSet.add(key)) preList.add(p)
        }

        for (op in ops) {
            val kind = op.optString("kind")
            if (kind == "fsrs") {
                recordReviewOp(op)
                if (op.isNull("undoneAt")) {
                    val nodeId = op.optString("nodeId")
                    val card = cardsById[nodeId]
                    val afterText = op.optString("afterState", "")
                    if (card != null && afterText.startsWith("{")) {
                        val after = JSONObject(afterText)
                        card.put("state", after)
                        card.put("stage", after.optInt("state", card.optInt("stage", 0)))
                        val dueRaw = after.opt("dueAt")
                        if (dueRaw is Number) card.put("dueAt", dueRaw.toLong())
                    }
                }
            } else if (kind == "memory") {
                val scope = op.optString("scope")
                val aId = op.optString("aId")
                val bId = op.optString("bId")
                val stateOn = op.optString("state") == "on"
                val payload = op.optJSONObject("payload") ?: JSONObject()
                when (scope) {
                    "review_deck" -> {
                        if (stateOn) {
                            decksById[aId] = JSONObject()
                                .put("id", aId)
                                .put("parentId", if (payload.isNull("parentId")) JSONObject.NULL else payload.optString("parentId"))
                                .put("title", payload.optString("title", "牌组"))
                                .put("position", payload.optInt("position", 0))
                        } else if (aId != "review-deck:default") {
                            decksById.remove(aId)
                        }
                    }
                    "review_deck_card" -> {
                        val c = cardsById[aId]
                        if (c != null && stateOn) {
                            c.put("deckId", payload.optString("containerId", "review-deck:default"))
                        }
                    }
                    "prerequisite" -> {
                        val key = "$bId|$aId"
                        if (stateOn && preSet.add(key)) {
                            preList.add(JSONObject().put("prerequisiteId", bId).put("dependentId", aId))
                        } else if (!stateOn) {
                            preSet.remove(key)
                            preList.removeAll { it.optString("prerequisiteId") == bId && it.optString("dependentId") == aId }
                        }
                    }
                    "relation" -> {
                        val relKind = payload.optString("kind", "related")
                        val key = "$aId|$bId|$relKind"
                        if (stateOn && relSet.add(key)) {
                            relList.add(JSONObject().put("parentId", aId).put("childId", bId).put("kind", relKind))
                        } else if (!stateOn) {
                            relSet.remove(key)
                            relList.removeAll { it.optString("parentId") == aId && it.optString("childId") == bId && it.optString("kind") == relKind }
                        }
                    }
                }
            }
        }

        val out = JSONObject().apply {
            put("decks", JSONArray(decksById.values.toList()))
            put("cards", JSONArray(cardsById.values.toList()))
            put("relations", JSONArray(relList))
            put("prerequisites", JSONArray(preList))
        }
        saveSnapshot(out.toString())
    }
}
