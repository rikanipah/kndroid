package com.incremental.reading

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/** 桌面整库包内的保留版本。只重建用户选中的版本，路径始终作为 ZIP 条目处理。 */
internal object DesktopArchives {
    private val uuid = Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}")
    private val hash = Regex("[a-f0-9]{64}")
    private val labels = mapOf("manual" to "手动", "daily" to "每日自动", "restore" to "回溯前",
        "upgrade" to "升级前", "force" to "强制")
    private const val block = 256 * 1024
    private const val limit = 16 * 1024 * 1024

    data class Version(val id: String, val at: Long, val label: String, val raw: String, val library: String)

    fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    fun read(zip: ZipFile, entry: ZipEntry, max: Int): ByteArray {
        check(entry.size in 1L..max.toLong())
        val data = ByteArray(entry.size.toInt())
        java.io.DataInputStream(zip.getInputStream(entry)).use {
            it.readFully(data)
            check(it.read() < 0)
        }
        return data
    }

    fun list(file: File): List<Version> {
        if (file.inputStream().use { it.read() } == '{'.code) return emptyList()
        ZipFile(file).use { zip ->
            val meta = JSONObject(read(zip, checkNotNull(zip.getEntry("manifest.json")), 65536)
                .decodeToString(throwOnInvalidSequence = true))
            val android = meta.optString("format") == "kn-android-2"
            if (android && !meta.has("archiveHash")) return emptyList()
            if (!android && meta.optString("format") != "library-backup") return emptyList()
            if (!android) check(meta.get("app") == "kasaneri")
            val library = meta.get(if (android) "name" else "libraryName") as String
            val rows = mutableListOf<Version>()
            val seen = hashSetOf<String>()
            val ids = hashSetOf<String>()
            var remaining = limit
            for (entry in zip.entries()) {
                val name = entry.name
                check(seen.add(name))
                if (!name.startsWith("archives/") || entry.isDirectory) continue
                if (name.startsWith("archives/objects/")) {
                    check(hash.matches(name.removePrefix("archives/objects/")) && entry.size in 1L..block.toLong())
                    continue
                }
                val bytes = read(zip, entry, remaining)
                remaining -= bytes.size
                val raw = bytes.decodeToString(throwOnInvalidSequence = true)
                val row = JSONObject(raw)
                val id = row.get("id") as String
                check(uuid.matches(id) && ids.add(id) && name == "archives/$id-${sha(bytes)}.json")
                val at = row.getLong("at")
                val paused = row.getLong("paused")
                check(row.get("at") is Long || row.get("at") is Int)
                check(row.get("paused") is Long || row.get("paused") is Int)
                check(at in 1L..8640000000000000L && paused in 0L..(8640000000000000L - at))
                check(row.has("parent") && (row.isNull("parent") || uuid.matches(row.get("parent") as String)))
                check(row.get("revision") is String && row.getJSONArray("files").length() > 0)
                rows.add(Version(id, at, labels.getValue(row.getString("reason")), raw, library))
            }
            if (rows.isEmpty() && !meta.has("archiveHash")) return emptyList()
            rows.sortWith(compareByDescending<Version> { it.at }.thenBy { it.id })
            // 桌面按时间和编号排序后，对紧凑 JSON 数组取摘要。保留各项原字节和键序。
            val digest = sha(rows.joinToString(",", "[", "]") { it.raw }.toByteArray())
            check(meta.opt("archiveHash") == digest) { "存档清单校验失败，未导入。" }
            return rows
        }
    }

    fun materialize(source: File, version: Version, output: File) {
        val files = JSONObject(version.raw).getJSONArray("files")
        val names = hashSetOf<String>()
        var remaining = minOf(output.parentFile!!.usableSpace / 2, 4L * 1024 * 1024 * 1024)
        ZipFile(source).use { zip ->
            ZipOutputStream(output.outputStream().buffered()).use { out ->
                for (i in 0 until files.length()) {
                    val item = files.getJSONObject(i)
                    val path = item.get("path") as String
                    check(names.add(path.lowercase()) && path.split('/').none { part ->
                        part.isEmpty() || part.endsWith('.') || part.endsWith(' ') ||
                            part.any { it.isISOControl() || it in "\\:*?\"<>|" }
                    })
                    check(path in setOf("manifest.json", "library/library.sqlite", "library/history.sqlite") ||
                        listOf("library/assets/", "library/cache/", "trash/assets/", "sync/conflicts/").any { path.startsWith(it) })
                    out.putNextEntry(ZipEntry(path))
                    val chunks = item.getJSONArray("chunks")
                    for (j in 0 until chunks.length()) {
                        val key = chunks.get(j) as String
                        check(hash.matches(key))
                        val entry = checkNotNull(zip.getEntry("archives/objects/$key")) { "存档缺少文件块，未导入。" }
                        val data = read(zip, entry, block)
                        remaining -= data.size
                        check(remaining >= 0) { "存档过大或可用空间不足，未导入。" }
                        check(sha(data) == key) { "存档文件块校验失败，未导入。" }
                        out.write(data)
                    }
                    out.closeEntry()
                }
            }
        }
        check(names.containsAll(listOf("manifest.json", "library/library.sqlite", "library/history.sqlite")))
    }
}
