package com.incremental.reading

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.io.StringReader
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** 仅处理本机 v2 业务表。逐行保存，不导出连接配置，不接受包内生成的表名或 SQL。 */
internal object RecoveryRows {
    private val tables = linkedMapOf(
        "kv_store" to listOf("key", "value"),
        "review_log" to listOf("event_id", "node_id", "reviewed_at", "rating", "algorithm_version",
            "before_state", "after_state", "details", "undone_at"),
        "sync_pending" to listOf("event_id", "op")
    )
    // 整库回溯仅替换业务状态。本机存档目录和共用块由存档保留策略独立维护。
    const val replaceable = "key <> 'sync_config' AND key NOT GLOB 'archiveShelf:*'"
    private const val history = "mobile-v2/file-history.jsonl"
    private const val day = 86_400_000L
    val names = tables.keys.map { "mobile-v2/$it.jsonl" }.toSet() + history
    private val asset = Regex("asset:([0-9a-f]{64})")

    private fun writeJsonString(w: BufferedWriter, s: String) {
        w.write('"'.code)
        var start = 0
        val len = s.length
        for (i in 0 until len) {
            val c = s[i]
            val esc = when (c) {
                '"' -> "\\\""
                '\\' -> "\\\\"
                '\b' -> "\\b"
                '\u000C' -> "\\f"
                '\n' -> "\\n"
                '\r' -> "\\r"
                '\t' -> "\\t"
                else -> if (c.code < 0x20) String.format("\\u%04x", c.code) else null
            }
            if (esc != null) {
                if (i > start) w.write(s, start, i - start)
                w.write(esc)
                start = i + 1
            }
        }
        if (start < len) w.write(s, start, len - start)
        w.write('"'.code)
    }

    fun write(db: SQLiteDatabase, output: ZipOutputStream) {
        val savedAt = System.currentTimeMillis()
        val actual = mutableSetOf<String>()
        db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT GLOB 'sqlite_*'", null).use {
            while (it.moveToNext()) actual.add(it.getString(0))
        }
        // scale_* 与 sync_peer_cursors/sync_content_journal 等同步运行态表可由同步重建，不属于本机业务备份。
        val businessTables = actual.filterNot {
            it == "android_metadata" || it.startsWith("scale_") || (it.startsWith("sync_") && it != "sync_pending")
        }.toSet()
        check(businessTables == tables.keys) { "本机数据库表已变化，请先升级备份工具。" }
        for ((table, fields) in tables) {
            val columns = mutableListOf<String>()
            db.rawQuery("PRAGMA table_info($table)", null).use {
                while (it.moveToNext()) columns.add(it.getString(1))
            }
            check(columns == fields) { "本机数据库字段已变化，停止回溯。" }
            output.putNextEntry(ZipEntry("mobile-v2/$table.jsonl"))
            val writer = BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8), 65536)
            val filter = if (table == "kv_store") " WHERE ($replaceable AND key NOT GLOB 'assetCleanup:*' AND key NOT GLOB 'fileHistory:*') OR key IS NULL" else ""
            val projection = if (table == "kv_store") KV_COLUMNS else "*"
            db.rawQuery("SELECT $projection FROM $table$filter ORDER BY rowid", null).use { cursor ->
                while (cursor.moveToNext()) {
                    writer.write('['.code)
                    for (i in fields.indices) {
                        if (i > 0) writer.write(','.code)
                        val v: String? = when {
                            !cursor.isNull(i) -> cursor.getString(i)
                            table == "kv_store" && i == 1 -> checkNotNull(db.readKv(cursor.getString(0)))
                            else -> null
                        }
                        if (v == null) writer.write("null") else writeJsonString(writer, v)
                    }
                    writer.write("]\n")
                }
            }
            writer.flush()
            output.closeEntry()
        }
        writeHistory(db, output, savedAt)
    }

    // 保护副本直接读全部未到期记录，保留同毫秒的写入顺序。
    private fun writeHistory(db: SQLiteDatabase, output: ZipOutputStream, savedAt: Long) {
        output.putNextEntry(ZipEntry(history))
        val policy = LocalRetention.read(db)
        output.write((JSONObject().put("snapshotHours", policy.snapshotHours).put("savedAt", savedAt).toString() + "\n").toByteArray())
        db.rawQuery("SELECT $KV_COLUMNS FROM kv_store WHERE key GLOB 'fileHistory:*' ORDER BY rowid", null).use { rows ->
            while (rows.moveToNext()) {
                val key = rows.getString(0)
                val raw = if (rows.isNull(1)) checkNotNull(db.readKv(key)) else rows.getString(1)
                val row = JSONObject(raw)
                val start = row.optLong("retentionStart", row.getLong("createdAt"))
                if (start <= savedAt - policy.duration) continue
                check(key.startsWith("fileHistory:$start:"))
                output.write((JSONArray().put(key.substringAfterLast(':')).put(row).toString() + "\n").toByteArray())
            }
        }
        output.closeEntry()
    }

    // 旧版副本没有这个独立条目。只换算保留期起点，界面仍显示原始创建时间。
    private fun readHistory(zip: ZipFile, target: SQLiteDatabase?, refs: MutableSet<String>) {
        val entry = zip.getEntry(history) ?: return
        val now = System.currentTimeMillis()
        val seen = hashSetOf<String>()
        zip.getInputStream(entry).bufferedReader().use { input ->
            val header = JSONObject(checkNotNull(input.readLine()))
            val savedAt = header.getLong("savedAt")
            val duration = LocalRetention(if (header.has("snapshotHours")) header.get("snapshotHours") as Int else 24).duration
            check(savedAt > day && savedAt <= now)
            input.forEachLine { line ->
                val record = JSONArray(line)
                val suffix = record.get(0) as String
                check(record.length() == 2 && java.util.UUID.fromString(suffix).toString() == suffix && seen.add(suffix))
                val row = record.getJSONObject(1)
                val created = row.getLong("createdAt")
                val start = if (row.has("retentionStart")) row.getLong("retentionStart") else created
                check(created in 1..start && start in (savedAt - duration + 1)..savedAt)
                check((row.get("nodeId") as String).isNotBlank() && row.get("kind") in setOf("topic", "material", "cloze"))
                check(row.get("title") is String)
                for (field in listOf("content", "answer")) {
                    for (match in asset.findAll(row.get(field) as String)) refs.add(match.groupValues[1])
                }
                if (target != null) {
                    val resumed = now - (savedAt - start)
                    val values = ContentValues().apply {
                        put("key", "fileHistory:$resumed:$suffix")
                        put("value", row.put("retentionStart", resumed).toString())
                    }
                    check(target.insertOrThrow("kv_store", null, values) != -1L)
                }
            }
        }
    }

    private fun validateSnapshot(raw: String) {
        val arrayKeys = setOf("decks", "folders", "systemFolders", "relations", "prerequisites", "logs", "readingLogs")
        var sawCards = false
        JsonReader(StringReader(raw)).use { jr ->
            jr.beginObject()
            while (jr.hasNext()) {
                val name = jr.nextName()
                when {
                    name == "cards" -> {
                        sawCards = true
                        val ids = hashSetOf<String>()
                        jr.beginArray()
                        while (jr.hasNext()) {
                            jr.beginObject()
                            var id: String? = null
                            while (jr.hasNext()) {
                                if (jr.nextName() == "id") {
                                    check(jr.peek() == JsonToken.STRING)
                                    id = jr.nextString()
                                } else {
                                    jr.skipValue()
                                }
                            }
                            jr.endObject()
                            check(id != null && id.isNotBlank() && ids.add(id))
                        }
                        jr.endArray()
                    }
                    name in arrayKeys -> {
                        check(jr.peek() == JsonToken.BEGIN_ARRAY)
                        jr.skipValue()
                    }
                    else -> jr.skipValue()
                }
            }
            jr.endObject()
        }
        check(sawCards)
    }

    // 同一读取逻辑用于备份回读及事务内换入，保留 SQL NULL、空字符串、撤销时间和原事件编号。
    fun read(zip: ZipFile, target: SQLiteDatabase? = null): Set<String> {
        val refs = hashSetOf<String>()
        var snapshot = false
        // 旧保护副本可能带有存档。仅在本机没有存档索引时沿用，避免覆盖后来的版本。
        val keepShelf = target?.readKv("archiveShelf:index") != null
        for ((table, fields) in tables) {
            val entry = checkNotNull(zip.getEntry("mobile-v2/$table.jsonl"))
            val filter = if (table == "kv_store") " WHERE $replaceable" else ""
            target?.execSQL("DELETE FROM $table$filter")
            JsonReader(zip.getInputStream(entry).bufferedReader(Charsets.UTF_8)).use { jr ->
                jr.isLenient = true
                while (true) {
                    val tok = try { jr.peek() } catch (_: java.io.EOFException) { break }
                    if (tok == JsonToken.END_DOCUMENT) break
                    jr.beginArray()
                    val cols = ArrayList<String?>(fields.size)
                    while (jr.hasNext()) {
                        if (jr.peek() == JsonToken.NULL) {
                            jr.nextNull()
                            cols.add(null)
                        } else {
                            check(jr.peek() == JsonToken.STRING)
                            cols.add(jr.nextString())
                        }
                    }
                    jr.endArray()
                    check(cols.size == fields.size && !cols[0].isNullOrBlank())
                    val firstCol = cols[0]!!
                    if (table == "kv_store" && firstCol.startsWith("archiveShelf:") && keepShelf) continue
                    val values = ContentValues()
                    for ((index, field) in fields.withIndex()) {
                        val text = cols[index]
                        if (text == null) values.putNull(field)
                        else {
                            values.put(field, text)
                            for (match in asset.findAll(text)) refs.add(match.groupValues[1])
                        }
                    }
                    when (table) {
                        "kv_store" -> when (firstCol.also {
                            check(!it.startsWith("fileHistory:")) { "备份中不应含本机单文件快照。" }
                            check(!it.startsWith("assetCleanup:")) { "备份中不应含本机清理任务。" }
                        }) {
                            "sync_config" -> error("备份中不应含本机连接配置。")
                            "library_snapshot" -> {
                                check(!snapshot)
                                validateSnapshot(checkNotNull(cols[1]))
                                snapshot = true
                            }
                            "content_heads" -> JSONObject(checkNotNull(cols[1]))
                        }
                        "sync_pending" -> check(JSONObject(checkNotNull(cols[1])).get("id") == firstCol)
                    }
                    if (target != null) check(target.insertOrThrow(table, null, values) != -1L)
                }
            }
        }
        check(snapshot) { "备份缺少本机资料库快照。" }
        readHistory(zip, target, refs)
        return refs
    }
}
