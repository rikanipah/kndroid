package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 仅保存在当前库和本机回退副本，不进入工作文件、普通同步或选卡导出。 */
internal object FileHistory {
    private const val prefix = "fileHistory:"
    private const val stale = "快照已过期或卡片已变化，请重新打开快照列表。"

    private fun cards(root: JSONObject): Map<String, JSONObject> {
        val rows = root.getJSONArray("cards")
        return (0 until rows.length()).associate { i ->
            val card = rows.getJSONObject(i)
            card.getString("id") to card
        }.also { check(it.size == rows.length()) }
    }

    private fun body(card: JSONObject) = JSONObject()
        .put("content", card.optString("content", ""))
        .put("answer", card.optString("answer", ""))

    private fun same(a: JSONObject, b: JSONObject) =
        a.optString("content", "") == b.optString("content", "") &&
        a.optString("answer", "") == b.optString("answer", "")

    private fun <T> atomic(db: Db, action: () -> T): T {
        val sql = db.writableDatabase
        sql.beginTransaction()
        try {
            val result = action()
            sql.setTransactionSuccessful()
            return result
        } finally {
            sql.endTransaction()
        }
    }

    fun expire(db: Db, now: Long = System.currentTimeMillis()) {
        db.writableDatabase.delete("kv_store", "key GLOB 'fileHistory:*' AND key < ?",
            arrayOf("$prefix${now - LocalRetention.read(db.readableDatabase).duration + 1}:"))
    }

    private fun capture(db: Db, old: JSONObject, now: Long) {
        val row = body(old).put("nodeId", old.getString("id")).put("kind", old.getString("kind"))
            .put("title", old.optString("title", "")).put("createdAt", now)
        db.setKv("$prefix$now:${UUID.randomUUID()}", row.toString())
    }

    // commitSync 已持有写事务。仅读取即将被覆盖的本机版本，不接收对端历史。
    fun beforeSync(db: Db, old: JSONObject, value: Map<*, *>) {
        if (listOf("content", "answer").any { old.optString(it, "") != (value[it] ?: "") })
            capture(db, old, System.currentTimeMillis())
    }

    fun edit(db: Db, id: String, json: String) = atomic(db) {
        val old = checkNotNull(cards(JSONObject(db.loadSnapshot()))[id]) { stale }
        val next = checkNotNull(cards(JSONObject(json))[id]) { stale }
        check(next.getLong("revision") == old.optLong("revision", 0) + 1) { stale }
        val now = System.currentTimeMillis()
        expire(db, now)
        if (!same(old, next)) capture(db, old, now)
        db.saveSnapshot(json)
    }

    private fun valid(row: JSONObject, card: JSONObject?, now: Long, day: Long) =
        card != null && row.getString("kind") == card.getString("kind") &&
            row.optLong("retentionStart", row.getLong("createdAt")) in (now - day + 1)..now

    fun list(db: Db): JSONObject {
        val now = System.currentTimeMillis()
        expire(db, now)
        val current = cards(JSONObject(db.loadSnapshot()))
        val day = LocalRetention.read(db.readableDatabase).duration
        val items = JSONArray()
        db.readableDatabase.rawQuery("SELECT $KV_COLUMNS FROM kv_store WHERE key GLOB 'fileHistory:*' " +
            "ORDER BY substr(key,13,13) DESC, rowid DESC", null).use { rows ->
            while (rows.moveToNext()) {
                val key = rows.getString(0)
                val row = JSONObject(if (rows.isNull(1)) checkNotNull(db.getKv(key)) else rows.getString(1))
                val card = current[row.getString("nodeId")] ?: continue
                if (!valid(row, card, now, day)) continue
                val text = row.getString("content").ifBlank { row.getString("answer") }
                row.remove("content")
                row.remove("answer")
                items.put(row.put("id", key).put("revision", card.optLong("revision", 0))
                    .put("preview", text.take(100).trimEnd { it.isHighSurrogate() }))
            }
        }
        return JSONObject().put("items", items)
    }

    fun select(db: Db, selection: JSONObject, restore: Boolean, verify: (String) -> Boolean): JSONObject = atomic(db) {
        val key = selection.getString("id")
        check(key.startsWith(prefix)) { stale }
        val row = JSONObject(checkNotNull(db.getKv(key)) { stale })
        val root = JSONObject(db.loadSnapshot())
        val id = selection.getString("nodeId")
        val card = checkNotNull(cards(root)[id]) { stale }
        val now = System.currentTimeMillis()
        val revision = card.optLong("revision", 0)
        check(row.getString("nodeId") == id && valid(row, card, now, LocalRetention.read(db.readableDatabase).duration) &&
            selection.getLong("revision") == revision) { stale }
        if (!restore) return@atomic JSONObject().put("current", body(card)).put("selected", body(row))
            .put("same", same(card, row))
        if (same(card, row)) return@atomic JSONObject().put("changed", false)
        check(!card.optBoolean("readingPointsProtected") && (card.optJSONArray("readingPoints")?.length() ?: 0) == 0) {
            "卡片有阅读点或待核对记录，请在桌面端处理。"
        }
        val tags = card.optJSONArray("tags") ?: JSONArray()
        check((0 until tags.length()).none { tags.optString(it) == "hold" }) { "请先取消留存判断。" }
        val refs = PortableLibrary.cardAssets(JSONObject().put("cards", JSONArray().put(row)).toString())
        check(refs.all(verify)) { "快照附件缺失或损坏，未恢复。" }
        expire(db, now)
        capture(db, card, now)
        card.put("content", row.getString("content")).put("answer", row.getString("answer"))
            .put("revision", revision + 1).put("contentUpdatedAt", now)
        db.saveSnapshot(root.toString())
        JSONObject().put("changed", true)
    }
}
