package com.incremental.reading

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

// 快照或同步索引可能超过 CursorWindow 的单行容量。标量查询不经游标，仅缺失键返回 null。
internal fun SQLiteDatabase.readKv(key: String): String? =
    compileStatement("SELECT (SELECT value FROM kv_store WHERE key=?)").use {
        it.bindString(1, key)
        it.simpleQueryForString()
    }

// 扫描小记录时保留批量读取，大字段单独取，避免每条事件都执行一次查询。
internal const val KV_COLUMNS =
    "key,CASE WHEN length(CAST(value AS BLOB)) <= 262144 THEN value ELSE NULL END"

private val legacyDeviceId = Regex("android-[0-9a-f]{8}")

/** 普通同步沿用原有编号。配对和已绑定的资料库使用持久化的完整 UUID。 */
internal fun JSONObject.pairingId(): String {
    val device = get("deviceId") as String
    val id = if (legacyDeviceId.matches(device)) get("pairingId") as String else device
    check(UUID.fromString(id).toString() == id && (!has("pairingId") || get("pairingId") == id)) {
        "设备配对编号不一致，请核对同步配置。"
    }
    return id
}

/**
 * 本地离线 SQLite 存储：保存牌组/卡片/关系/先修/复习状态快照、幂等 op 日志与同步配置。
 */
class Db(context: Context, dbName: String = "library.sqlite") : SQLiteOpenHelper(context, dbName, null, 2) {
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        // Android SQLiteDatabase 的 ATTACH DATABASE（hist/fts 冷热分库）与 WAL 连接池互斥，
        // 提前关闭 WAL 连接池可避免冷启动首次 ATTACH 触发 SQLiteConnectionPool.reconfigure() 竞态异常。
        db.disableWriteAheadLogging()
        db.rawQuery("PRAGMA synchronous = NORMAL", null).use { }
        db.rawQuery("PRAGMA temp_store = MEMORY", null).use { }
    }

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

    fun getKv(key: String): String? = readableDatabase.readKv(key)

    fun setKv(key: String, value: String) {
        val cv = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        check(writableDatabase.insertWithOnConflict("kv_store", null, cv, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
        if (key == "library_snapshot") ScaleStore.invalidateProbeCache(writableDatabase.path)
    }

    fun loadSnapshot(): String {
        val existing = getKv("library_snapshot")
        if (!existing.isNullOrBlank()) return existing
        val init = JSONObject().apply {
            put("decks", JSONArray().put(
                JSONObject().put("id", "review-deck:default").put("parentId", JSONObject.NULL).put("title", "默认牌组").put("position", -999999)
            ))
            put("cards", JSONArray())
            put("priorityScale", SyncProtocol.ASCENDING)
            put("relations", JSONArray())
            put("prerequisites", JSONArray())
        }
        val text = init.toString()
        setKv("library_snapshot", text)
        return text
    }

    fun saveSnapshot(json: String) {
        preparedCache = null
        setKv("library_snapshot", json)
    }

    fun isIndependent(): Boolean =
        getKv("desktop_restore") == null && getKv("content_heads") == null &&
            getKv("sync_config")?.let { GlobalSyncIdentity.overlay(JSONObject(it)).optBoolean("enabled") } != true

    fun exportReviewsForCards(cardIds: Set<String>?): JSONArray {
        val out = JSONArray()
        if (cardIds != null && cardIds.isEmpty()) return out
        readableDatabase.rawQuery(
            "SELECT event_id,node_id,reviewed_at,rating,algorithm_version," +
                "before_state,after_state,details,undone_at FROM review_log ORDER BY rowid",
            null
        ).use { rows ->
            while (rows.moveToNext()) {
                val nodeId = rows.getString(1)
                if (cardIds != null && nodeId !in cardIds) continue
                out.put(
                    JSONObject().put("kind", "fsrs").put("id", rows.getString(0)).put("nodeId", nodeId)
                        .put("reviewedAt", rows.getLong(2)).put("rating", rows.getInt(3))
                        .put("algorithmVersion", rows.getString(4))
                        .put("beforeState", rows.getString(5)).put("afterState", rows.getString(6))
                        .put("details", rows.getString(7))
                        .put("undoneAt", if (rows.isNull(8)) JSONObject.NULL else rows.getLong(8))
                )
            }
        }
        return out
    }

    fun commitSelectiveMove(
        nextSnapshot: String,
        removedCardIds: Set<String>,
        removedAssetIds: Set<String>,
        expectedSnapshot: String? = null,
        capture: ((Set<String>) -> Unit)? = null
    ) {
        val sql = writableDatabase
        sql.beginTransaction()
        try {
            if (expectedSnapshot != null) {
                check(loadSnapshot() == expectedSnapshot) { "导出期间资料库已变化，原卡片未删除。" }
            }
            if (removedAssetIds.isNotEmpty() && capture != null) {
                capture(removedAssetIds)
            }
            if (removedCardIds.isNotEmpty()) {
                for ((event, op) in pendingOps()) {
                    if (op.opt("nodeId") in removedCardIds) {
                        check(sql.delete("sync_pending", "event_id=?", arrayOf(event)) == 1)
                    }
                }
                for (id in removedCardIds) {
                    sql.delete("review_log", "node_id=?", arrayOf(id))
                }
            }
            saveSnapshot(nextSnapshot)
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
        }
    }

    fun commitMerge(mergedSnapshot: String, remappedGrades: JSONArray) {
        val sql = writableDatabase
        sql.beginTransaction()
        try {
            for (i in 0 until remappedGrades.length()) {
                val op = remappedGrades.getJSONObject(i)
                check(recordReviewOp(op)) { "导入复习日志冲突，已取消合并。" }
            }
            saveSnapshot(mergedSnapshot)
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
        }
    }

    fun clearCardAlgorithm(snapshot: String, cardId: String) {
        require(cardId.isNotBlank()) { "卡片编号无效。" }
        val sql = writableDatabase
        sql.beginTransaction()
        try {
            for ((event, op) in pendingOps()) if (op.opt("nodeId") == cardId) {
                check(op.get("kind") in setOf("fsrs", "reading", "schedule") && op.get("id") == event)
                check(sql.delete("sync_pending", "event_id=?", arrayOf(event)) == 1)
            }
            sql.delete("review_log", "node_id=?", arrayOf(cardId))
            saveSnapshot(snapshot)
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
        }
    }

    // 待发事件、复习日志与快照必须一起提交，任意一条失败就回滚整次评价。
    private fun changeStudy(snapshot: String, change: (SQLiteDatabase) -> Unit): Boolean {
        return try {
            val database = writableDatabase
            database.beginTransaction()
            try {
                change(database)
                val values = ContentValues().apply {
                    put("key", "library_snapshot")
                    put("value", snapshot)
                }
                check(database.insertWithOnConflict("kv_store", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            ScaleStore.invalidateProbeCache(database.path)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun commitStudy(snapshot: String, events: JSONArray, kind: String): Boolean = changeStudy(snapshot) { database ->
        check(events.length() > 0)
        if (kind == "later") {
            check(events.length() == 2)
            val reading = events.getJSONObject(0)
            val effect = events.getJSONObject(1)
            check(reading.get("action") == "later" && effect.get("action") in setOf("tags", "queue") &&
                reading.get("nodeId") == effect.get("nodeId") && reading.get("reviewedAt") == effect.get("reviewedAt"))
        }
        for (i in 0 until events.length()) {
            val op = events.getJSONObject(i)
            val id = op.getString("id")
            val expected = if (kind != "later") kind else if (i == 0) "reading" else "schedule"
            check(id.isNotBlank() && op.getString("kind") == expected)
            val values = ContentValues().apply {
                put("event_id", id)
                put("op", op.toString())
            }
            database.insertOrThrow("sync_pending", null, values)
            if (kind == "fsrs") check(recordReviewOp(op))
        }
    }

    // 任何一条已发出的评价都不能再靠还原旧快照撤回。
    fun undoStudy(snapshot: String, ids: JSONArray, kind: String): Boolean = changeStudy(snapshot) { database ->
        check(ids.length() > 0 && (kind != "later" || ids.length() == 2))
        var reading: JSONObject? = null
        for (i in 0 until ids.length()) {
            val args = arrayOf(ids.getString(i))
            database.rawQuery("SELECT op FROM sync_pending WHERE event_id=?", args).use { cursor ->
                check(cursor.moveToFirst())
                val op = JSONObject(cursor.getString(0))
                val expected = if (kind != "later") kind else if (i == 0) "reading" else "schedule"
                check(op.getString("kind") == expected)
                if (kind == "later") {
                    if (i == 0) reading = op else {
                        val prior = checkNotNull(reading)
                        check(prior.get("action") == "later" && prior.get("nodeId") == op.get("nodeId") &&
                            prior.get("reviewedAt") == op.get("reviewedAt"))
                    }
                }
                if (expected == "schedule") check(getKv("seen:" + args[0]) == null)
            }
            check(database.delete("sync_pending", "event_id=?", args) == 1)
            if (kind == "fsrs") check(database.delete("review_log", "event_id=?", args) == 1)
        }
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

    // 发送待发记录前和提交撤销时，使用同一组条件核对原评价。
    internal val activeReview = "event_id=? AND node_id=? AND reviewed_at=? AND rating=? AND algorithm_version=? AND " +
        "before_state=? AND after_state=? AND details=? AND undone_at IS NULL"

    internal fun reviewArgs(grade: JSONObject) = arrayOf("id", "nodeId", "reviewedAt", "rating",
        "algorithmVersion", "beforeState", "afterState", "details").map { grade.get(it).toString() }.toTypedArray()

    internal fun markReviewUndone(grade: JSONObject) {
        val values = ContentValues().apply { put("undone_at", grade.getLong("undoneAt")) }
        val rows = writableDatabase.update("review_log", values, activeReview, reviewArgs(grade))
        check(rows == 1) { "本机复习日志与撤销凭据不一致，已停止同步。" }
    }

    internal fun syncPriorityScale(): String = SyncProtocol.priorityScale(JSONObject(loadSnapshot()))

    fun knownOpIds(snapshotRoot: JSONObject? = null): Set<String> {
        val ids = mutableSetOf<String>()
        readableDatabase.rawQuery("SELECT event_id FROM review_log", null).use { c ->
            while (c.moveToNext()) ids.add(c.getString(0))
        }
        readableDatabase.rawQuery("SELECT key FROM kv_store WHERE key GLOB 'seen:schedule:*'", null).use { c ->
            while (c.moveToNext()) ids.add(c.getString(0).removePrefix("seen:"))
        }
        val reading = (snapshotRoot ?: JSONObject(loadSnapshot())).optJSONArray("readingLogs")
        if (reading != null) for (i in 0 until reading.length()) {
            val event = reading.getJSONObject(i)
            if (event.optString("action") in setOf("read", "later", "dismiss")) {
                val eid = event.optString("eventId").ifBlank { event.optString("id") }
                if (eid.isNotBlank()) ids.add(eid)
            }
        }
        return ids
    }

    fun knownImportedOpIds(): Set<String> {
        val ids = hashSetOf<String>()
        runCatching {
            readableDatabase.rawQuery("SELECT event_id FROM scale_sync_op_stream", null).use { c ->
                while (c.moveToNext()) ids.add(c.getString(0))
            }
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

    internal class PreparedCacheEntry(val sig: String, val prepared: PreparedContent)
    @Volatile internal var preparedCache: java.lang.ref.SoftReference<PreparedCacheEntry>? = null

    internal data class PreparedContent(val snapshot: String, val bases: String?, val plans: List<ContentChecks.Plan>,
        val uploads: List<AttachmentUpload> = emptyList(), val root: JSONObject = JSONObject(snapshot),
        val textEdits: List<SyncExtendedData.TextEditUpload> = emptyList())

    fun loadSyncConfig(): JSONObject {
        fun read() = getKv("sync_config")?.let { JSONObject(it) }
        fun needsId(cfg: JSONObject) = legacyDeviceId.matches(cfg.optString("deviceId")) && !cfg.has("pairingId")
        read()?.let { if (!needsId(it)) return GlobalSyncIdentity.overlay(it) }
        // 持写锁后重读，避免两个首次打开同时生成不同的配对编号。
        val sql = writableDatabase
        sql.beginTransaction()
        try {
            val current = read()
            val cfg = current ?: newSyncConfig()
            val overlaid = GlobalSyncIdentity.overlay(cfg)
            if (current == null || needsId(cfg)) {
                if (current != null) overlaid.put("pairingId", overlaid.optString("pairingId").ifBlank { UUID.randomUUID().toString() })
                setKv("sync_config", JSONObject(overlaid.toString()).put("enabled", false).toString())
            }
            sql.setTransactionSuccessful()
            return overlaid
        } finally {
            sql.endTransaction()
        }
    }

    private fun newSyncConfig() = JSONObject().apply {
        put("deviceId", UUID.randomUUID().toString())
        put("deviceName", "安卓手机")
        put("enabled", false)
        put("port", SyncCategory.port)
        put("passphrase", "")
        put("peers", JSONArray())
        put("connected", false)
        put("lastOk", 0L)
        put("pulled", 0)
        put("pushed", 0)
        put("conflicts", 0)
        put("failures", 0)
    }

    fun saveSyncConfig(cfg: JSONObject) {
        val toStore = GlobalSyncIdentity.persist(cfg)
        setKv("sync_config", toStore.toString())
    }
}
