package com.incremental.reading

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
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
    val names = tables.keys.map { "mobile-v2/$it.jsonl" }.toSet()
    private val asset = Regex("asset:([0-9a-f]{64})")

    fun write(db: SQLiteDatabase, output: ZipOutputStream) {
        val actual = mutableSetOf<String>()
        db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT GLOB 'sqlite_*'", null).use {
            while (it.moveToNext()) actual.add(it.getString(0))
        }
        check(actual - "android_metadata" == tables.keys) { "本机数据库表已变化，请先升级备份工具。" }
        for ((table, fields) in tables) {
            val columns = mutableListOf<String>()
            db.rawQuery("PRAGMA table_info($table)", null).use {
                while (it.moveToNext()) columns.add(it.getString(1))
            }
            check(columns == fields) { "本机数据库字段已变化，停止回溯。" }
            output.putNextEntry(ZipEntry("mobile-v2/$table.jsonl"))
            val filter = if (table == "kv_store") " WHERE key <> 'sync_config' OR key IS NULL" else ""
            db.rawQuery("SELECT * FROM $table$filter ORDER BY rowid", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val row = JSONArray()
                    for (i in fields.indices) row.put(if (cursor.isNull(i)) JSONObject.NULL else cursor.getString(i))
                    output.write(row.toString().toByteArray())
                    output.write(10)
                }
            }
            output.closeEntry()
        }
    }

    private fun validateSnapshot(raw: String) {
        val root = JSONObject(raw)
        val cards = root.getJSONArray("cards")
        val ids = hashSetOf<String>()
        for (i in 0 until cards.length()) {
            val item = cards.getJSONObject(i)
            val id = item.get("id")
            check(id is String && id.isNotBlank() && ids.add(id))
        }
        for (key in listOf("decks", "folders", "systemFolders", "relations", "prerequisites", "logs", "readingLogs"))
            if (root.has(key)) root.getJSONArray(key)
    }

    // 同一读取逻辑用于备份回读及事务内换入，保留 SQL NULL、空字符串、撤销时间和原事件编号。
    fun read(zip: ZipFile, target: SQLiteDatabase? = null): Set<String> {
        val refs = hashSetOf<String>()
        var snapshot = false
        for ((table, fields) in tables) {
            val entry = checkNotNull(zip.getEntry("mobile-v2/$table.jsonl"))
            val filter = if (table == "kv_store") " WHERE key <> 'sync_config'" else ""
            target?.execSQL("DELETE FROM $table$filter")
            zip.getInputStream(entry).bufferedReader().useLines { lines ->
                for (line in lines) {
                    val row = JSONArray(line)
                    check(row.length() == fields.size && (row.get(0) as String).isNotBlank())
                    val values = ContentValues()
                    for ((index, field) in fields.withIndex()) {
                        if (row.isNull(index)) values.putNull(field)
                        else {
                            val text = row.get(index) as String
                            values.put(field, text)
                            for (match in asset.findAll(text)) refs.add(match.groupValues[1])
                        }
                    }
                    when (table) {
                        "kv_store" -> when (row.getString(0)) {
                            "sync_config" -> error("备份中不应含本机连接配置。")
                            "library_snapshot" -> {
                                check(!snapshot)
                                validateSnapshot(row.getString(1))
                                snapshot = true
                            }
                            "content_heads" -> JSONObject(row.getString(1))
                        }
                        "sync_pending" -> check(JSONObject(row.getString(1)).get("id") == row.get(0))
                    }
                    if (target != null) check(target.insertOrThrow(table, null, values) != -1L)
                }
            }
        }
        check(snapshot) { "备份缺少本机资料库快照。" }
        return refs
    }
}
