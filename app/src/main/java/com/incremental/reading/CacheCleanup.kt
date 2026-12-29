package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** 仅清理已获全部桌面许可的下载缓存。网络往返期间不占写锁。 */
internal fun Db.cleanDownloadedAssets(assets: PrivateAssets, peers: List<(List<String>) -> Set<String>>) {
    if (peers.isEmpty()) return
    try {
        val cached = assets.cachedIds()
        if (cached.isEmpty()) return
        val possible = cached - readableDatabase.localAssetIds()
        if (possible.isEmpty()) return
        // 限制一次全量同步的后台核查量，避免大量历史记录反复扫描。
        val batch = if (possible.size > 64) possible.shuffled().take(64) else possible.toList()
        var allowed = batch.toSet()
        for (peer in peers) {
            allowed = allowed.intersect(peer(allowed.toList()))
            if (allowed.isEmpty()) return
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            // 对端许可同时排除活卡、回收站、所有版本分支及恢复快照。
            // 本机存储不按这四类分表，整库引用的并集保护每一类。
            val protected = db.localAssetIds() + assets.otherReferences()
            val refs = AssetReferences(protected, protected, protected, protected)
            for (id in allowed) assets.removeIfUnused(id, refs)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    } catch (restore: RestoreRequired) {
        throw restore
    } catch (_: Exception) {
        // 旧端、断线、签名不符或本机记录不可读时保留缓存，不改变已提交的同步结果。
    }
}

private val hashRun = Regex("[a-fA-F0-9]{64,}")

internal fun SQLiteDatabase.localAssetIds(): Set<String> {
    val ids = hashSetOf<String>()
    fun scan(text: String) {
        // 嵌套序列化的 Unicode 转义可能拆开摘要，无法核实时停止整批。
        check(!text.contains("\\u00", ignoreCase = true))
        for (match in hashRun.findAll(text)) {
            check(match.value.length == 64)
            ids.add(match.value.lowercase())
        }
    }
    val duration = LocalRetention.read(this).duration
    var snapshot = false
    rawQuery("SELECT $KV_COLUMNS FROM kv_store", null).use { rows ->
        while (rows.moveToNext()) {
            val key = rows.getString(0)
            val value = if (rows.isNull(1)) checkNotNull(readKv(key)) else rows.getString(1)
            when {
                key == "local_recovery_hold" -> check(Regex("[0-9]+-[0-9a-f-]{36}-[0-9a-f]{64}[.]zip").matches(value))
                key.startsWith(RETIRE_PREFIX) -> check(validRetirement(key, value))
                key.startsWith("fileHistory:") -> {
                    val row = JSONObject(value)
                    val start = row.optLong("retentionStart", row.getLong("createdAt"))
                    if (start > System.currentTimeMillis() - duration) scan(row.toString())
                }
                key == "library_snapshot" -> {
                    val root = JSONObject(value)
                    root.getJSONArray("cards")
                    scan(root.toString())
                    snapshot = true
                }
                key == "desktop_restore" || key == "content_heads" || key == "sync_config" -> scan(JSONObject(value).toString())
                key.startsWith("seen:") || key.startsWith("readingFact:") -> scan(value)
                else -> error("未知本机记录，保留附件。")
            }
        }
    }
    check(snapshot)
    rawQuery("SELECT op FROM sync_pending", null).use { rows ->
        while (rows.moveToNext()) scan(JSONObject(rows.getString(0)).toString())
    }
    rawQuery("SELECT before_state,after_state,details FROM review_log", null).use { rows ->
        while (rows.moveToNext()) for (column in 0..2) {
            val value = rows.getString(column)
            if (value != "null") scan(JSONObject(value).toString())
        }
    }
    return ids
}
