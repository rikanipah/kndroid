package com.incremental.reading

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

/** 独立新库按摘要保存桌面存档。分块仅在整库导出时读取，不加入当前卡片或同步队列。 */
internal object ArchiveShelf {
    private const val index = "archiveShelf:index"
    private const val prefix = "archiveShelf:block:"
    private const val day = 86400000L
    private val key = Regex("[0-9a-f]{64}")

    fun time(meta: JSONObject): Long {
        if (meta.getString("format") == "library-backup")
            return Instant.parse(meta.getString("exportedAt")).toEpochMilli().also { check(it > 0) }
        val value = meta.get("archiveAt")
        check(value is Long || value is Int)
        return meta.getLong("archiveAt").also { check(it in 1L..8640000000000000L) }
    }

    private fun blocks(rows: List<String>): Set<String> {
        val keys = linkedSetOf<String>()
        for (raw in rows) {
            val files = JSONObject(raw).getJSONArray("files")
            for (i in 0 until files.length()) {
                val chunks = files.getJSONObject(i).getJSONArray("chunks")
                for (j in 0 until chunks.length()) {
                    val id = chunks.get(j) as String
                    check(key.matches(id))
                    keys.add(id)
                }
            }
        }
        return keys
    }

    private fun path(raw: String): String {
        val id = JSONObject(raw).getString("id")
        check(java.util.UUID.fromString(id).toString() == id)
        return "archives/$id-${DesktopArchives.sha(raw.toByteArray())}.json"
    }

    fun entries(versions: List<DesktopArchives.Version>): Set<String> {
        val rows = versions.map { it.raw }
        return rows.mapTo(mutableSetOf(), ::path).apply {
            for (id in blocks(rows)) add("archives/objects/$id")
        }
    }

    private fun digest(rows: List<String>) = DesktopArchives.sha(rows.joinToString(",", "[", "]").toByteArray())

    fun install(db: Db, file: File, now: Long = System.currentTimeMillis()) {
        val rows = DesktopArchives.list(file).map { it.raw }
        check(rows.isNotEmpty() && db.getKv(index) == null)
        ZipFile(file).use { zip ->
            val meta = JSONObject(String(DesktopArchives.read(zip, zip.getEntry("manifest.json"), 65536), Charsets.UTF_8))
            val pause = (now - time(meta)).coerceAtLeast(0L)
            val sql = db.writableDatabase
            sql.beginTransaction()
            try {
                for (id in blocks(rows)) {
                    val entry = checkNotNull(zip.getEntry("archives/objects/$id")) { "存档缺少文件块，未导入。" }
                    val bytes = DesktopArchives.read(zip, entry, 256 * 1024)
                    check(DesktopArchives.sha(bytes) == id) { "存档文件块损坏，未导入。" }
                    db.setKv(prefix + id, Base64.getEncoder().encodeToString(bytes))
                }
                db.setKv(index, JSONObject().put("rows", JSONArray(rows)).put("pause", pause)
                    .put("hash", digest(rows)).toString())
                sql.setTransactionSuccessful()
            } finally {
                sql.endTransaction()
            }
        }
    }

    private data class Retention(val at: Long, val all: List<String>, val rows: List<String>)

    private fun retention(saved: JSONObject, now: Long, policy: LocalRetention): Retention {
        val items = saved.getJSONArray("rows")
        val all = List(items.length()) { items.getString(it) }
        check(digest(all) == saved.getString("hash")) { "本库存档索引损坏。" }
        // 原始清单不重写。用扣除历次离线存放时长的时间点计算年龄，接收端只补一次暂停。
        val at = now - saved.getLong("pause").also { check(it in 0L until now) }
        val dates = mutableSetOf<java.time.LocalDate>()
        // DesktopArchives.list 按时间降序写入，三类操作前存档共享保底份数。
        var protectedCount = 0
        val rows = all.filter { raw ->
            val row = JSONObject(raw)
            val reason = row.getString("reason")
            val stamp = row.getLong("at")
            val paused = row.getLong("paused")
            check(reason in setOf("manual", "daily", "restore", "upgrade", "force"))
            check(stamp in 1L..8640000000000000L && paused in 0L..(8640000000000000L - stamp))
            val age = at - stamp - paused
            when {
                reason == "manual" -> true
                reason != "daily" && ++protectedCount <= policy.protectionCount -> true
                age > policy.archiveDays * day -> false
                reason != "daily" || age <= day -> true
                else -> {
                    val local = Instant.ofEpochMilli(stamp).atZone(ZoneId.of("UTC")).toLocalDateTime()
                    dates.add(local.minusMinutes(policy.archiveDayStartMinutes.toLong()).toLocalDate())
                }
            }
        }
        return Retention(at, all, rows)
    }

    private const val compact = "archiveShelf:compact"

    private fun verified(db: Db, id: String): ByteArray {
        val data = Base64.getDecoder().decode(checkNotNull(db.getKv(prefix + id)) { "本库存档缺少文件块。" })
        check(DesktopArchives.sha(data) == id) { "本库存档文件块损坏。" }
        return data
    }

    // 与导出使用同一保留规则。仅删除被淘汰版本独占的块，其他资料库及当前正文的原件不在此处。
    fun prune(db: Db, now: Long, usableSpace: () -> Long) {
        val raw = db.getKv(index)
        if (raw != null) {
            val saved = JSONObject(raw)
            val (_, all, rows) = retention(saved, now, LocalRetention.read(db.readableDatabase))
            if (rows.size < all.size) {
                val keep = blocks(rows)
                val obsolete = blocks(all) - keep
                val sql = db.writableDatabase
                sql.beginTransaction()
                try {
                    check(db.getKv(index) == raw)
                    for (id in keep) verified(db, id)
                    for (id in obsolete) check(sql.delete("kv_store", "key=?", arrayOf(prefix + id)) == 1)
                    if (rows.isEmpty()) check(sql.delete("kv_store", "key=?", arrayOf(index)) == 1)
                    else db.setKv(index, saved.put("rows", JSONArray(rows)).put("hash", digest(rows)).toString())
                    if (obsolete.isNotEmpty()) db.setKv(compact, "1")
                    sql.setTransactionSuccessful()
                } finally {
                    sql.endTransaction()
                }
            }
        }
        // VACUUM 必须在事务外执行。空间不足或执行失败时保留标记，下次维护重试。
        if (db.getKv(compact) != "1") return
        val sql = db.writableDatabase
        fun pragma(name: String) = sql.rawQuery("PRAGMA $name", null).use {
            check(it.moveToFirst())
            it.getLong(0)
        }
        if (pragma("freelist_count") > 0) {
            val size = pragma("page_count") * pragma("page_size")
            if (usableSpace() < size * 2 + 8L * 1024 * 1024) return
            sql.execSQL("VACUUM")
        }
        sql.delete("kv_store", "key=?", arrayOf(compact))
    }

    fun export(db: Db, now: Long, meta: JSONObject, out: ZipOutputStream) {
        val saved = JSONObject(db.getKv(index) ?: return)
        val (at, _, rows) = retention(saved, now, LocalRetention.read(db.readableDatabase))
        if (rows.isEmpty()) return
        meta.put("archiveHash", digest(rows)).put("archiveAt", at)
        fun write(name: String, data: ByteArray) {
            out.putNextEntry(ZipEntry(name))
            out.write(data)
            out.closeEntry()
        }
        for (raw in rows) write(path(raw), raw.toByteArray())
        for (id in blocks(rows)) write("archives/objects/$id", verified(db, id))
    }
}
