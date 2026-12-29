package com.incremental.reading

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 增量同步游标与内容版本日志持久化（对齐 PC contentSeq / opStream / eventIdsDigest）：
 * - 在库内持久保存已校验的内容版本，跨重启免重拉与免重算全库 SHA-256；
 * - 按对端保存内容游标（indexId + seq）、事件流游标（opIndex + opSeq）及事件摘要缓存。
 */
internal object SyncCursorStore {
    private val decodedCache = ConcurrentHashMap<String, Pair<ContentChecks.Version, Long?>>()

    data class Cursor(val indexId: String, val seq: Long, val digest: String?)
    data class IdsCache(val digest: String, val ids: List<String>, val retiredIds: List<String>)

    private fun ensureTables(sql: SQLiteDatabase) {
        sql.execSQL(
            "CREATE TABLE IF NOT EXISTS sync_content_journal(" +
                "id TEXT PRIMARY KEY, node_id TEXT NOT NULL, raw_json TEXT NOT NULL, deleted_at INTEGER)"
        )
        sql.execSQL(
            "CREATE TABLE IF NOT EXISTS sync_peer_cursors(" +
                "peer_id TEXT NOT NULL, kind TEXT NOT NULL, index_id TEXT NOT NULL, " +
                "seq INTEGER NOT NULL, digest TEXT, extra_json TEXT, PRIMARY KEY(peer_id, kind))"
        )
    }

    /** 对齐 PC eventIdsDigest：对去重并按字典序排序后的事件 ID 数组做 SHA-256。 */
    fun eventIdsDigest(ids: Collection<String>): String {
        val sorted = ids.distinct().sorted()
        val sb = StringBuilder(sorted.size * 38 + 2)
        sb.append('[')
        for (i in sorted.indices) {
            if (i > 0) sb.append(',')
            sb.append(ContentChecks.quote(sorted[i]))
        }
        sb.append(']')
        val md = MessageDigest.getInstance("SHA-256")
        val hash = md.digest(sb.toString().toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun getCachedVersion(id: String): Pair<ContentChecks.Version, Long?>? = decodedCache[id]

    fun putCachedVersion(id: String, decoded: ContentChecks.Version, deletedAt: Long?) {
        if (decodedCache.size > 32768) decodedCache.clear()
        decodedCache[id] = decoded to deletedAt
    }

    fun readCursor(db: Db, peerId: String, kind: String): Cursor? {
        if (peerId.isBlank()) return null
        val sql = db.writableDatabase
        ensureTables(sql)
        return sql.query(
            "sync_peer_cursors", arrayOf("index_id", "seq", "digest"),
            "peer_id=? AND kind=?", arrayOf(peerId, kind), null, null, null,
        ).use { c ->
            if (!c.moveToFirst()) null
            else Cursor(
                c.getString(0),
                c.getLong(1),
                if (c.isNull(2)) null else c.getString(2),
            )
        }
    }

    fun saveCursor(db: Db, peerId: String, kind: String, indexId: String, seq: Long, digest: String? = null, extra: String? = null) {
        if (peerId.isBlank()) return
        val sql = db.writableDatabase
        ensureTables(sql)
        val cv = ContentValues().apply {
            put("peer_id", peerId)
            put("kind", kind)
            put("index_id", indexId)
            put("seq", seq)
            if (digest == null) putNull("digest") else put("digest", digest)
            if (extra == null) putNull("extra_json") else put("extra_json", extra)
        }
        sql.insertWithOnConflict("sync_peer_cursors", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun clearCursor(db: Db, peerId: String, kind: String) {
        if (peerId.isBlank()) return
        val sql = db.writableDatabase
        ensureTables(sql)
        sql.delete("sync_peer_cursors", "peer_id=? AND kind=?", arrayOf(peerId, kind))
    }

    fun loadJournalVersions(db: Db): Map<String, Pair<ContentChecks.Version, Long?>> {
        val sql = db.writableDatabase
        ensureTables(sql)
        val out = LinkedHashMap<String, Pair<ContentChecks.Version, Long?>>()
        sql.rawQuery("SELECT id, raw_json, deleted_at FROM sync_content_journal", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val cached = decodedCache[id]
                if (cached != null) {
                    out[id] = cached
                    continue
                }
                val entryJson = c.getString(1)
                val deletedAt = if (c.isNull(2)) null else c.getLong(2)
                val parsed = runCatching {
                    val obj = JSONObject(entryJson)
                    ContentChecks.decode(obj.contentFields()) to deletedAt
                }.getOrNull() ?: continue
                putCachedVersion(id, parsed.first, parsed.second)
                out[id] = parsed
            }
        }
        return out
    }

    fun saveJournalBatch(db: Db, entries: List<Triple<String, JSONObject, ContentChecks.Version>>) {
        if (entries.isEmpty()) return
        val sql = db.writableDatabase
        ensureTables(sql)
        sql.beginTransaction()
        try {
            val stmt = sql.compileStatement(
                "INSERT OR REPLACE INTO sync_content_journal(id, node_id, raw_json, deleted_at) VALUES(?,?,?,?)"
            )
            for ((id, rawObj, decoded) in entries) {
                val deletedAt = if (decoded.value == null && rawObj.has("createdAt")) rawObj.getLong("createdAt") else null
                stmt.clearBindings()
                stmt.bindString(1, id)
                stmt.bindString(2, decoded.node)
                stmt.bindString(3, rawObj.toString())
                if (deletedAt == null) stmt.bindNull(4) else stmt.bindLong(4, deletedAt)
                stmt.executeInsert()
                putCachedVersion(id, decoded, deletedAt)
            }
            stmt.close()
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
        }
    }

    fun pruneJournalNotIn(db: Db, keepIds: Set<String>) {
        val sql = db.writableDatabase
        ensureTables(sql)
        val existing = ArrayList<String>()
        sql.rawQuery("SELECT id FROM sync_content_journal", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                if (id !in keepIds) existing.add(id)
            }
        }
        if (existing.isEmpty()) return
        sql.beginTransaction()
        try {
            val stmt = sql.compileStatement("DELETE FROM sync_content_journal WHERE id=?")
            for (id in existing) {
                stmt.clearBindings()
                stmt.bindString(1, id)
                stmt.executeUpdateDelete()
            }
            stmt.close()
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
        }
    }

    fun readIdsCache(db: Db, peerId: String): IdsCache? {
        val cur = readCursor(db, peerId, "ids_digest") ?: return null
        val digest = cur.digest?.takeIf { it.length == 64 } ?: return null
        // ID 列表可超过 CursorWindow；按同一摘要和序号读取标量，期间换代则按未命中处理。
        val cacheJson = db.readableDatabase.compileStatement(
            "SELECT (SELECT extra_json FROM sync_peer_cursors WHERE peer_id=? AND kind='ids_digest' AND digest=? AND seq=?)"
        ).use { stmt ->
            stmt.bindString(1, peerId)
            stmt.bindString(2, digest)
            stmt.bindLong(3, cur.seq)
            stmt.simpleQueryForString()
        } ?: return null
        return runCatching {
            val obj = JSONObject(cacheJson)
            val idsArr = obj.getJSONArray("ids")
            val retArr = obj.getJSONArray("retiredIds")
            IdsCache(
                digest = digest,
                ids = List(idsArr.length()) { idsArr.getString(it) },
                retiredIds = List(retArr.length()) { retArr.getString(it) },
            )
        }.getOrNull()
    }

    fun saveIdsCache(db: Db, peerId: String, ids: List<String>, retiredIds: List<String>) {
        val digest = eventIdsDigest(ids)
        val payload = JSONObject().put("ids", JSONArray(ids)).put("retiredIds", JSONArray(retiredIds)).toString()
        saveCursor(db, peerId, "ids_digest", "", ids.size.toLong(), digest, payload)
    }
}
