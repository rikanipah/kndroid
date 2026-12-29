package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.security.MessageDigest
import java.util.zip.ZipFile

/** 只读检查桌面 schema 48 分库。主库与历史库分别打开，不向安卓业务库附加外部文件。 */
internal object DesktopRestoreChecks {
    private val historyTables = setOf("review_log", "reading_log", "study_operations", "anki_review_log",
        "review_log_node_rollup", "review_log_global_rollup")
    private val mainTables = setOf("nodes", "settings", "assets", "review_cards", "reading_state",
        "card_relations", "system_cards", "system_folders", "review_decks", "node_assets", "sync_op_stream",
        "sync_op_peer_cursor", "node_tags", "creation_undo", "trash", "memory_events", "retired_memory_events",
        "deck_settings", "card_dependency_overrides", "external_links", "sync_content_dirty", "sync_content_versions",
        "sync_content_local", "sync_content_pending", "sync_content_peer_seq", "sync_content_deleted_schedule",
        "anki_sources", "asset_ref_counts", "asset_totals", "review_deck_totals", "node_kind_totals",
        "settings_meta", "sync_discarded_events", "fts_unindexed", "local_restore_counts")
    private val digest = Regex("[0-9a-f]{64}")

    private fun SQLiteDatabase.scalar(sql: String, args: Array<String>? = null) = rawQuery(sql, args).use {
        check(it.moveToFirst())
        it.getString(0)
    }

    private fun tables(db: SQLiteDatabase): Set<String> {
        check(db.scalar("PRAGMA integrity_check(1)") == "ok")
        db.rawQuery("PRAGMA foreign_key_check", null).use { check(!it.moveToFirst()) }
        val names = hashSetOf<String>()
        db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use {
            while (it.moveToNext()) names.add(it.getString(0))
        }
        return names
    }

    private fun history(main: SQLiteDatabase, logs: SQLiteDatabase) {
        check(tables(logs).containsAll(historyTables))
        val batch = mutableListOf<String>()
        fun flush() {
            if (batch.isEmpty()) return
            val query = "SELECT count(*) FROM nodes WHERE id IN (" + batch.joinToString(",") { "?" } + ")"
            check(main.scalar(query, batch.toTypedArray()).toInt() == batch.size) { "历史记录引用的卡片不存在。" }
            batch.clear()
        }
        for (table in historyTables - "review_log_global_rollup") {
            logs.rawQuery("SELECT DISTINCT node_id FROM $table WHERE node_id IS NOT NULL", null).use {
                while (it.moveToNext()) {
                    batch.add(it.getString(0))
                    if (batch.size == 400) flush()
                }
            }
            flush()
        }
    }

    private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun assets(main: SQLiteDatabase, zip: ZipFile, expected: String, onProgress: RecoveryProgress = { _, _, _ -> }) {
        val index = MessageDigest.getInstance("SHA-256")
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        val total = main.scalar("SELECT count(*) FROM assets").toLong()
        var done = 0L
        if (total > 0L) onProgress("校验快照附件", 0L, total)
        main.rawQuery("SELECT id,size,relative_path FROM assets ORDER BY id", null).use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getString(0)
                val size = rows.getString(1).toLong()
                val path = rows.getString(2)
                check(digest.matches(id) && size in 0L..9007199254740991L)
                val entry = checkNotNull(zip.getEntry("library/assets/" + path.replace(92.toChar(), '/')))
                check(!entry.isDirectory && entry.size == size)
                var count = 0L
                zip.getInputStream(entry).use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        count += n
                        check(count <= size)
                        sha.update(buffer, 0, n)
                    }
                }
                check(count == size && sha.hex() == id) { "附件内容与摘要不符。" }
                val line = listOf(ContentChecks.quote(id), size.toString(), ContentChecks.quote(path),
                    ContentChecks.quote(id)).joinToString(",", "[", "]")
                index.update(line.toByteArray())
                done++
                onProgress("校验快照附件", done, total)
            }
        }
        check(index.hex() == expected) { "附件清单摘要不一致。" }
        main.rawQuery("SELECT 1 FROM node_assets a WHERE NOT EXISTS (SELECT 1 FROM assets b WHERE b.id=a.asset_id) LIMIT 1",
            null).use { check(!it.moveToFirst()) }
    }

    fun verify(main: SQLiteDatabase, logs: SQLiteDatabase, zip: ZipFile, manifest: JSONObject, offer: JSONObject?,
        onProgress: RecoveryProgress = { _, _, _ -> }) {
        onProgress("校验快照数据库结构", 0L, 0L)
        val actual = tables(main)
        val required = if (offer == null) mainTables - "local_restore_counts" else mainTables
        check(actual.containsAll(required) && actual.intersect(historyTables).isEmpty())
        check(main.scalar("PRAGMA user_version") == "48")
        if (offer != null) {
            check(main.scalar("SELECT uses FROM local_restore_counts WHERE source=?",
                arrayOf(offer.getString("source"))) == offer.get("uses").toString()) { "回溯次数与资料库不一致。" }
        } else if (manifest.get("format") == "library-backup") {
            val at = java.time.Instant.parse(manifest.getString("exportedAt")).toEpochMilli()
            check(at > 0 && main.scalar("SELECT value FROM settings WHERE key='localBackupAt'") == at.toString() &&
                main.scalar("SELECT value FROM settings WHERE key='localBackupHistory'") ==
                    ContentChecks.quote(manifest.getString("historySha256"))) { "备份时间或历史库与主库不匹配。" }
        }
        if (offer != null || manifest.get("format") in setOf("library-backup", "desktop-archive")) {
            val privateKeys = "'syncSettings','syncSecret','syncDeviceName','backupSettings','localRestoreGeneration'"
            main.rawQuery("SELECT 1 FROM settings WHERE key IN ($privateKeys) OR key GLOB 'syncContentEditChoice:*' LIMIT 1",
                null).use { check(!it.moveToFirst()) }
        }
        history(main, logs)
        assets(main, zip, manifest.getString("assetsSha256"), onProgress)
    }
}
