package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.json.JSONArray
import org.json.JSONObject

/** 分发包只读预检。仅将两份数据库写入独立暂存目录，不按 ZIP 文件名解包。 */
internal fun checkRestoreArchive(file: File, offer: JSONObject,
    onProgress: RecoveryProgress = { _, _, _ -> },
    inspect: (SQLiteDatabase, SQLiteDatabase, ZipFile) -> Unit = { _, _, _ -> }) {
    inspectArchive(file, offer, null, onProgress) { main, logs, zip, _ -> inspect(main, logs, zip) }
}

/** 手动导入没有同步回溯凭据。只取当前业务数据，不生成回溯绑定。 */
internal fun readDesktopPackage(file: File): PortableLibrary.Plan = readDesktop(file, false)

internal fun readDesktopBackup(file: File): PortableLibrary.Plan = readDesktop(file, true)

internal fun readDesktopVersion(file: File, library: String) = readDesktop(file, true, library)

// 历史评分没有可撤销的本机排程快照。仅在摘要、表结构和引用校验通过后转交流式导入。
internal sealed interface ImportVersion {
    class Standard(val plan: PortableLibrary.Plan) : ImportVersion
    class Stream(val preview: JSONObject) : ImportVersion
}

private fun isHugeDesktopKn(file: File): Boolean = runCatching {
    ZipFile(file).use { zip ->
        val entry = zip.getEntry("library/library.sqlite") ?: zip.getEntry("library.sqlite")
        entry != null && entry.size > 12L * 1024 * 1024
    }
}.getOrDefault(false)

internal fun inspectImportVersion(file: File, library: String?, cache: File): ImportVersion {
    if (library == null && isHugeDesktopKn(file))
        return ImportVersion.Stream(ScaleDesktopImport.inspectKnFile(file, cache))
    return try {
        ImportVersion.Standard(if (library == null) PortableLibrary.inspect(file, ::readDesktopBackup)
            else readDesktopVersion(file, library))
    } catch (history: AnkiHistoryImport) {
        ImportVersion.Stream(ScaleDesktopImport.inspectKnFile(file, cache).put("name", history.libraryName))
    }
}

private class AnkiHistoryImport(val libraryName: String) : Exception()

private fun readDesktop(file: File, includeHistory: Boolean, archiveName: String? = null): PortableLibrary.Plan {
    try {
        return inspectArchive(file, null, archiveName) { main, logs, zip, manifest ->
            if (includeHistory && logs.rawQuery("SELECT 1 FROM anki_review_log LIMIT 1", null).use { it.moveToFirst() })
                throw AnkiHistoryImport(manifest.getString("libraryName"))
            val source = DesktopImport(main, logs, independent = true)
            for (path in source.files.values) {
                val entry = checkNotNull(zip.getEntry("library/assets/$path"))
                check(entry.size in 0..PortableLibrary.ASSET_LIMIT) { "单个附件超过 200 MiB，未导入。" }
            }
            val plan = PortableLibrary.fromDesktop(manifest.get("libraryName") as String, source.snapshot.toString(),
                JSONArray(source.reviews.grades.values.toList()), source.files)
            val recovered = source.trash.rows.length() + if (source.trash.defaultAt == null) 0 else 1
            val result = if (recovered == 0) plan
            else {
                val deleted = source.trash.rows
                val kept = OfflineTrash.keep(plan, deleted, source.trash.defaultAt)
                DesktopPromotions.restore(source.snapshot, deleted)
                PortableLibrary.fromDesktop(plan.name, source.snapshot.toString(), plan.grades, source.files)
                    .copy(recoveredCount = recovered, kept = kept)
            }
            if (includeHistory && (archiveName != null || manifest.getString("format") == "library-backup"))
                withDesktopHistory(result, source, main, zip, manifest)
            else result
        }
    } catch (e: AnkiHistoryImport) {
        throw e
    } catch (e: Exception) {
        if (e is IllegalStateException && e.message?.any { it.code > 255 } == true) throw e
        throw IllegalStateException("桌面资料库校验失败或包含暂不支持的数据，未导入。", e)
    }
}

private fun <T> inspectArchive(file: File, offer: JSONObject?, archiveName: String? = null,
    onProgress: RecoveryProgress = { _, _, _ -> },
    inspect: (SQLiteDatabase, SQLiteDatabase, ZipFile, JSONObject) -> T): T {
    ZipFile(file).use { zip ->
        val seen = hashSetOf<String>()
        val digest = Regex("[a-f0-9]{64}")
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            val name = entry.name
            check(seen.add(name) && !name.contains(92.toChar()))
            check(name.removeSuffix("/").split('/').none { it.isEmpty() || it == "." || it == ".." })
            check(name == "manifest.json" || name == "library/" || name == "library/library.sqlite" ||
                name == "library/history.sqlite" || name.startsWith("library/assets/") || name.startsWith("library/cache/") ||
                (offer == null && listOf("archives/", "pre-restore/", "trash/", "sync/conflicts/").any { name.startsWith(it) }))
        }
        val meta = checkNotNull(zip.getEntry("manifest.json"))
        check(meta.size in 1L..65536L)
        val data = ByteArray(meta.size.toInt())
        zip.getInputStream(meta).use { input ->
            java.io.DataInputStream(input).readFully(data)
            check(input.read() == -1)
        }
        val manifest = JSONObject(data.decodeToString(throwOnInvalidSequence = true))
        check(manifest.get("app") == "kasaneri" && manifest.get("snapshotVersion") == 1 &&
            manifest.get("schemaVersion") == 48 && digest.matches(manifest.get("assetsSha256") as String))
        if (archiveName != null) {
            check(!manifest.has("format") && offer == null)
            manifest.put("libraryName", archiveName).put("format", "desktop-archive")
        } else if (offer == null) {
            check(manifest.get("format") in setOf("library-package", "library-backup"))
            check(manifest.get("libraryName") is String)
        }
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        val dir = java.nio.file.Files.createTempDirectory(file.parentFile!!.toPath(), "check-").toFile()
        try {
            fun extract(db: String): File {
                val entry = checkNotNull(zip.getEntry("library/$db.sqlite"))
                val expected = manifest.get(db + "Sha256") as String
                check(digest.matches(expected) && entry.size in 100L..dir.usableSpace)
                val staged = File(dir, "$db.sqlite")
                var count = 0L
                staged.outputStream().use { output ->
                    zip.getInputStream(entry).use { input ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            count += n
                            check(count <= entry.size)
                            sha.update(buffer, 0, n)
                            output.write(buffer, 0, n)
                        }
                    }
                }
                check(count == entry.size && sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == expected) {
                    "资料库文件摘要不匹配，已停止导入。"
                }
                return staged
            }
            onProgress("解包并校验数据库", 0L, 0L)
            val flags = SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            SQLiteDatabase.openDatabase(extract("library").path, null, flags).use { main ->
                SQLiteDatabase.openDatabase(extract("history").path, null, flags).use { logs ->
                    DesktopRestoreChecks.verify(main, logs, zip, manifest, offer, onProgress)
                    return inspect(main, logs, zip, manifest)
                }
            }
        } finally {
            check(dir.deleteRecursively())
        }
    }
}

// 只用于独立新库。同步回溯、普通资料包和选卡合并不读取本机历史。
private fun withDesktopHistory(plan: PortableLibrary.Plan, source: DesktopImport, db: SQLiteDatabase,
                               zip: ZipFile, manifest: JSONObject): PortableLibrary.Plan {
    fun exists(table: String) = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
        arrayOf(table)).use { it.moveToFirst() }
    if (!exists("local_file_snapshots")) return plan
    val exported = java.time.Instant.parse(manifest.getString("exportedAt")).toEpochMilli()
    check(exported > 0)
    val paused = db.rawQuery("PRAGMA table_info(local_file_snapshots)", null).use { rows ->
        var found = false
        while (rows.moveToNext()) if (rows.getString(1) == "paused_ms") found = true
        if (found) "s.paused_ms" else "0"
    }
    val hours = if (exists("settings")) db.rawQuery("SELECT value FROM settings WHERE key='snapshotHours'", null).use {
        if (it.moveToFirst()) it.getString(0).toInt() else 24
    } else 24
    val duration = LocalRetention(hours).duration
    val versions = mutableListOf<JSONObject>()
    val paths = checkNotNull(plan.desktopPaths).toMutableMap()
    val refs = mutableSetOf<String>()
    val links = mutableMapOf<String, MutableSet<String>>()
    var bytes = 0L
    db.rawQuery("""SELECT s.id,s.node_id,s.kind,s.title,s.created_at,$paused,
        s.content,s.content_objects,s.answer,s.answer_objects,n.id
        FROM local_file_snapshots s LEFT JOIN nodes n ON n.id=s.node_id
        ORDER BY s.created_at,s.rowid""", null).use { rows ->
        while (rows.moveToNext()) {
            val created = rows.getLong(4)
            val delay = rows.getLong(5)
            check(created in 1..exported && delay in 0..(exported - created))
            val age = exported - created - delay
            if (age >= duration) continue
            val id = rows.getString(0)
            val node = rows.getString(1)
            val kind = rows.getString(2)
            check(!rows.isNull(10) && kind in setOf("topic","cloze","material") && !links.containsKey(id))
            val version = JSONObject().put("nodeId", node).put("kind", kind).put("title", rows.getString(3))
                .put("createdAt", created).put("ageMs", age)
                .put("content", source.historyBody(node, rows.getString(6), JSONArray(rows.getString(7))))
                .put("answer", source.historyBody(node, rows.getString(8), JSONArray(rows.getString(9))))
            bytes += version.toString().toByteArray().size
            check(bytes <= 16L * 1024 * 1024) { "历史快照超出当前导入容量，未导入。" }
            val assets = PortableLibrary.cardAssets(JSONObject().put("cards", JSONArray().put(version)).toString())
            refs.addAll(assets)
            links[id] = assets.toMutableSet()
            versions.add(version)
        }
    }
    if (versions.isEmpty()) return plan.copy(snapshotHours = hours)
    db.rawQuery("SELECT snapshot_id,asset_id FROM local_snapshot_assets", null).use { rows ->
        while (rows.moveToNext()) {
            val expected = links[rows.getString(0)] ?: continue
            check(expected.remove(rows.getString(1))) { "历史快照附件引用不一致。" }
        }
    }
    check(links.values.all { it.isEmpty() }) { "历史快照附件清单不完整。" }
    db.rawQuery("SELECT id,relative_path FROM assets", null).use { rows ->
        while (rows.moveToNext()) {
            val id = rows.getString(0)
            if (!refs.remove(id)) continue
            val path = rows.getString(1).replace(92.toChar(), '/')
            val entry = checkNotNull(zip.getEntry("library/assets/$path"))
            check(entry.size in 0..PortableLibrary.ASSET_LIMIT)
            paths[id] = path
        }
    }
    check(refs.isEmpty()) { "历史快照缺少附件原件。" }
    fun attach(data: PortableLibrary.Plan) = data.copy(ids = paths.keys.toSet(), desktopPaths = paths,
        fileHistory = versions, snapshotHours = hours)
    return attach(plan).copy(kept = plan.kept?.let(::attach))
}
