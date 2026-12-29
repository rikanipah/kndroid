package com.incremental.reading

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** 只搬运本库可离线使用的内容。连接配置、待发事件、授权和本机库 ID 均不进入新库。 */
internal object PortableLibrary {
    const val FOLDER_MAX = 32L * 1024 * 1024 + 4098
    private const val HEADER_LIMIT = 4096
    private const val LEGACY_DIRECTORY = "kn-android-1"
    private const val DIRECTORY = "kn-android-3"
    private const val FORMAT = "kn-android-2"
    private const val PAYLOAD_LIMIT = 16 * 1024 * 1024
    // 整库备份包（含强制同步快照）允许大资料库：真实 total 库的 snapshot/reviews JSON 已超过 16 MiB。
    private const val PACKAGE_LIMIT = 256 * 1024 * 1024
    const val ASSET_LIMIT = 200L * 1024 * 1024
    private val embed = Regex("""!\[\[asset:([0-9a-f]{64})(?:\|[^\]\r\n]*)?\]\]""")
    private val unsafe = setOf("__proto__", "constructor", "prototype")

    data class Plan(val name: String, val snapshot: String, val grades: JSONArray,
                    val ids: Set<String>, val count: Int, val referencesOnly: Boolean,
                    val desktopPaths: Map<String, String>? = null, val readings: Int = 0,
                    val recoveredCount: Int = 0, val kept: Plan? = null, val hiddenCount: Int = 0,
                    val fileHistory: List<JSONObject> = emptyList(), val snapshotHours: Int = 24) {
        fun entry(id: String): String {
            require(id in ids)
            return desktopPaths?.let { "library/assets/" + it.getValue(id) } ?: "assets/$id"
        }
    }

    fun fromDesktop(name: String, snapshot: String, grades: JSONArray, paths: Map<String, String>): Plan {
        check(snapshot.toByteArray().size <= PACKAGE_LIMIT && grades.toString().toByteArray().size <= PACKAGE_LIMIT) {
            "桌面资料库或学习记录超出当前导入限制。"
        }
        val data = plan(name, snapshot, grades, false)
        check(data.ids == paths.keys) { "正文引用与桌面附件清单不一致。" }
        return data.copy(desktopPaths = paths.toMap())
    }

    private fun validate(value: Any, depth: Int) {
        require(depth < 96)
        when (value) {
            is JSONObject -> for (key in value.keys()) {
                require(key is String && key !in unsafe)
                validate(value.get(key), depth + 1)
            }
            is JSONArray -> for (i in 0 until value.length()) validate(value.get(i), depth + 1)
        }
    }

    private fun collectAssets(row: JSONObject, refs: MutableSet<String>) {
        for (field in listOf("content", "answer")) {
            if (row.isNull(field)) continue
            val text = row.get(field) as String
            if ("![[asset:" !in text) continue
            check(!embed.replace(text, "").contains("![[asset:")) { "附件引用不完整，请检查卡片。" }
            for (token in embed.findAll(text)) refs.add(token.groupValues[1])
        }
    }

    fun cardAssets(snapshot: String): Set<String> {
        val root = JSONObject(snapshot)
        val cards = root.getJSONArray("cards")
        val refs = linkedSetOf<String>()
        for (i in 0 until cards.length()) collectAssets(cards.getJSONObject(i), refs)
        for (row in OfflineTrash.rows(root)) collectAssets(row, refs)
        return refs
    }

    private fun plan(name: String, raw: String, grades: JSONArray, referencesOnly: Boolean): Plan {
        require(name.isNotBlank() && name.length <= 80 && name.none { it.isISOControl() })
        val root = JSONObject(raw)
        validate(root, 0)
        SyncProtocol.priorityScale(root)
        val refs = linkedSetOf<String>()
        val parents = hashMapOf<String, String>()
        val trash = OfflineTrash.rows(root)
        for (key in listOf("cards", "folders", "systemFolders", "decks", "offlineTrash")) {
            if (!root.has(key) && key != "cards" && key != "decks") continue
            val rows = root.getJSONArray(key)
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val id = row.get("id") as String
                require(id.isNotBlank() && id !in unsafe && id.none { it.isISOControl() || it in "\"<>\\'" })
                require(row.get("title") is String)
                val parent = if (!row.isNull("parentId")) row.get("parentId") as String
                    else if (key == "offlineTrash" && row.has("kind")) row.getString("folderId") else ""
                require(parents.put(id, parent) == null) { "同一资料库中发现重复编号。" }
                if (key == "cards" || (key == "offlineTrash" && row.has("kind"))) {
                    require(row.get("kind") is String)
                    collectAssets(row, refs)
                }
            }
        }
        if (trash.isNotEmpty()) OfflineTrash.checkParents(root, trash)
        val done = hashSetOf<String>()
        for (id in parents.keys) {
            val path = hashSetOf<String>()
            var cursor = id
            while (cursor in parents && cursor !in done) {
                require(path.add(cursor)) { "资料库包含循环层级。" }
                cursor = parents.getValue(cursor)
            }
            done.addAll(path)
        }
        for (key in listOf("logs", "readingLogs", "relations", "prerequisites")) {
            if (root.has(key)) root.getJSONArray(key)
        }
        val seen = hashSetOf<String>()
        for (i in 0 until grades.length()) validateGrade(grades.getJSONObject(i), seen)
        return Plan(name, raw, grades, refs, root.getJSONArray("cards").length(), referencesOnly,
            readings = root.optJSONArray("readingLogs")?.length() ?: 0, hiddenCount = trash.size + listOfNotNull(OfflineTrash.defaultEntry(root)).size)
    }

    private fun validateGrade(op: JSONObject, seen: MutableSet<String>) {
        require(op.get("kind") == "fsrs" && (op.get("rating") as? Int ?: 0) in 1..4)
        for (key in listOf("id", "nodeId", "algorithmVersion", "beforeState", "afterState", "details")) {
            require(op.get(key) is String)
        }
        require(op.getString("id").isNotBlank() && seen.add(op.getString("id")))
        require(op.get("reviewedAt") is Long || op.get("reviewedAt") is Int)
        require(op.isNull("undoneAt") || op.get("undoneAt") is Long || op.get("undoneAt") is Int)
    }

    private fun hex(md: MessageDigest) = md.digest().joinToString("") { "%02x".format(it) }
    private fun hash(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").apply { update(bytes) })

    val sink = object : OutputStream() {
        override fun write(b: Int) {}
        override fun write(bytes: ByteArray, offset: Int, length: Int) {}
    }

    fun copy(input: InputStream, output: OutputStream, limit: Long, onChunk: ((Int) -> Unit)? = null): String {
        val md = MessageDigest.getInstance("SHA-256")
        var count = 0L
        val buffer = ByteArray(262144)
        while (true) {
            val size = input.read(buffer)
            if (size < 0) break
            count += size
            check(size > 0 && count <= limit) { "文件过大，已停止处理。" }
            md.update(buffer, 0, size)
            output.write(buffer, 0, size)
            onChunk?.invoke(size)
        }
        return hex(md)
    }

    // 工作目录保存离线业务数据。只有用户主动导出时才打包附件原件。
    fun directory(id: String, name: String, snapshot: String, grades: JSONArray): ByteArray {
        val reviews = grades.toString()
        check(snapshot.toByteArray().size <= PAYLOAD_LIMIT && reviews.toByteArray().size <= PAYLOAD_LIMIT) {
            "资料库或复习记录过大，已保留应用内数据。"
        }
        val body = reviews + "\n" + snapshot
        val header = JSONObject().put("format", DIRECTORY).put("id", id).put("name", name)
            .put("checksum", hash("$id\n$name\n$body".toByteArray()))
        return (header.toString() + "\n" + body).toByteArray()
    }

    data class Document(val id: String, val data: Plan)

    fun readDirectory(bytes: ByteArray): Document {
        require(bytes.size.toLong() in 1..FOLDER_MAX)
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        val header = JSONObject(text.substringBefore('\n'))
        val body = text.substringAfter('\n', "")
        val name = header.get("name") as String
        val id = header.get("id") as String
        if (header.get("format") == LEGACY_DIRECTORY) return Document(id, plan(name, body, JSONArray(), true))
        require(header.get("format") == DIRECTORY && java.util.UUID.fromString(id).toString() == id)
        check(hash("$id\n$name\n$body".toByteArray()) == header.get("checksum")) {
            "资料库文件不完整或已被修改，未打开。"
        }
        return Document(id, plan(name, body.substringAfter('\n', ""), JSONArray(body.substringBefore('\n')), true))
    }

    fun historyOwners(snapshot: String, inspect: ((JSONObject) -> Unit)? = null): Map<String, String> {
        val root = JSONObject(snapshot)
        inspect?.invoke(root)
        val cards = root.getJSONArray("cards")
        val owners = mutableMapOf<String, String>()
        fun add(row: JSONObject) {
            if (row.has("kind")) owners[row.getString("id")] = row.getString("kind")
        }
        for (i in 0 until cards.length()) add(cards.getJSONObject(i))
        OfflineTrash.rows(root).forEach(::add)
        return owners
    }

    private fun withHistory(data: Plan, history: JSONObject): Plan {
        validate(history, 0)
        fun time(row: JSONObject, key: String): Long {
            val value = row.get(key)
            require(value is Int || value is Long)
            return row.getLong(key).also { require(it in 0L..8640000000000000L) }
        }
        val saved = time(history, "savedAt")
        val hours = if (history.has("snapshotHours")) history.get("snapshotHours") as Int else 24
        val duration = LocalRetention(hours).duration
        val owners = historyOwners(data.snapshot)
        val refs = data.ids.toMutableSet()
        val versions = history.getJSONArray("versions")
        val rows = List(versions.length()) { i ->
            val row = versions.getJSONObject(i)
            require(row.length() == 7 && row.get("title") is String && row.get("content") is String && row.get("answer") is String)
            require(owners[row.get("nodeId") as String] == (row.get("kind") as String))
            val age = time(row, "ageMs")
            require(age < duration && age <= saved - time(row, "createdAt"))
            collectAssets(row, refs)
            row
        }
        return data.copy(ids = refs, fileHistory = rows, snapshotHours = hours)
    }

    fun write(file: File, name: String, raw: String, grades: JSONArray, asset: (String) -> File) =
        writePackage(file, name, raw, grades, null, asset)

    fun writePackage(
        file: File,
        name: String,
        raw: String,
        grades: JSONArray,
        history: JSONObject?,
        asset: (String) -> File,
        onProgress: ((Long, Long) -> Unit)? = null,
        streamGrades: (((JSONObject) -> Unit) -> Unit)? = null,
        archives: ((JSONObject, ZipOutputStream) -> Unit)? = null,
    ) {
        val versions = history?.toString()?.toByteArray()
        check(versions == null || versions.size <= PACKAGE_LIMIT) { "单文件历史超出当前导出限制。" }
        val base = plan(name, raw, grades, false)
        val data = if (history == null) base else withHistory(base, history)
        // 先按固定缓冲计量，再按同样编码写 ZIP；不同时分配整份快照和全部复习记录的 UTF-8 副本。
        val snapshot = PortablePayload { out ->
            var offset = 0
            while (offset < data.snapshot.length) {
                val count = minOf(16384, data.snapshot.length - offset)
                out.write(data.snapshot, offset, count)
                offset += count
            }
        }
        val reviews = PortablePayload { out ->
            out.write("[")
            var first = true
            fun append(row: JSONObject) {
                if (!first) out.write(",")
                first = false
                out.write(row.toString())
            }
            if (streamGrades == null) {
                for (i in 0 until grades.length()) append(grades.getJSONObject(i))
            } else {
                check(grades.length() == 0)
                val seen = hashSetOf<String>()
                streamGrades { row -> validateGrade(row, seen); append(row) }
            }
            out.write("]")
        }
        val meta = JSONObject().put("format", FORMAT).put("name", name)
            .put("snapshot", snapshot.digest).put("reviews", reviews.digest)
        if (versions != null) meta.put("fileHistory", hash(versions))
        var totalBytes = snapshot.size + reviews.size + (versions?.size?.toLong() ?: 0L)
        val assetFiles = LinkedHashMap<String, File>(data.ids.size)
        for (id in data.ids) {
            val source = asset(id)
            check(source.isFile) { "附件未下载或已缺失，请下载附件或从含原件的备份恢复。未导出不完整的资料库。" }
            assetFiles[id] = source
            totalBytes += source.length()
        }
        var doneBytes = 0L
        var lastEmitAt = 0L
        fun emit(force: Boolean = false) {
            if (onProgress == null) return
            val now = System.currentTimeMillis()
            if (force || now - lastEmitAt >= 80L) {
                lastEmitAt = now
                onProgress(doneBytes.coerceAtMost(totalBytes), totalBytes)
            }
        }
        val space = file.absoluteFile.parentFile?.usableSpace ?: 0L
        check(space == 0L || space >= totalBytes) { "可用空间不足，已停止导出。" }
        emit(true)
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            // 建流后只设一次 NO_COMPRESSION，避免 Android Deflater 中途切级损坏流，同时跳过媒体二次压缩大幅提速。
            zip.setLevel(Deflater.NO_COMPRESSION)
            fun entry(key: String, content: ByteArray) {
                zip.putNextEntry(ZipEntry(key))
                zip.write(content)
                zip.closeEntry()
                doneBytes += content.size
                emit(false)
            }
            archives?.invoke(meta, zip)
            entry("manifest.json", meta.toString().toByteArray())
            for ((key, payload) in listOf("snapshot.json" to snapshot, "reviews.json" to reviews)) {
                zip.putNextEntry(ZipEntry(key))
                payload.write(zip) { n -> doneBytes += n; emit(false) }
                zip.closeEntry()
            }
            if (versions != null) entry("file-history.json", versions)
            for ((id, source) in assetFiles) {
                zip.putNextEntry(ZipEntry("assets/$id"))
                check(source.inputStream().use { copy(it, zip, ASSET_LIMIT) { n -> doneBytes += n; emit(false) } } == id) {
                    "附件内容校验失败。"
                }
                zip.closeEntry()
            }
            emit(true)
        }
    }

    // 只识别工作文件首行，不解析正文或复习记录。完整性校验仍由 readDirectory 负责。
    private fun workingHeader(bytes: ByteArray, size: Int): Boolean {
        val header = try {
            val source = JSONTokener(bytes.decodeToString(0, size, throwOnInvalidSequence = true))
            val row = source.nextValue() as? JSONObject ?: return false
            if (source.nextClean() != 0.toChar()) return false
            row
        } catch (_: Exception) {
            return false
        } catch (_: StackOverflowError) {
            return false
        }
        val id = header.opt("id") as? String ?: return false
        val name = header.opt("name") as? String ?: return false
        if (id.isBlank() || name.isBlank() || name.length > 80 || name.any { it.isISOControl() }) return false
        return when (header.opt("format")) {
            LEGACY_DIRECTORY -> true
            DIRECTORY -> runCatching { java.util.UUID.fromString(id).toString() == id }.getOrDefault(false) &&
                (header.opt("checksum") as? String)?.matches(Regex("[0-9a-f]{64}")) == true
            else -> false
        }
    }

    private fun rejectJson(file: File) {
        val prefix = ByteArray(minOf(file.length(), HEADER_LIMIT + 1L).toInt())
        java.io.DataInputStream(file.inputStream()).use { it.readFully(prefix) }
        val first = prefix.firstOrNull { it.toInt().toChar() !in " \t\r\n" } ?: return
        if (first.toInt() != '{'.code && first.toInt() != '['.code) return
        val end = prefix.indexOf('\n'.code.toByte())
        if (end > 0 && workingHeader(prefix, end)) {
            throw IllegalArgumentException("这是安卓工作文件，附件另存。请先在安卓端导出含附件的整库备份，再导入。")
        }
        throw IllegalArgumentException("无法识别此 JSON 文件，请选择有效的 .kn 整库备份。")
    }

    /** 只读取固定条目，附件另按正文引用及内容摘要取出，绝不将归档路径当成本机路径。 */
    fun inspect(file: File, desktop: ((File) -> Plan)? = null): Plan {
        rejectJson(file)
        ZipFile(file).use { zip ->
            fun read(key: String, limit: Int, expected: String? = null): String {
                val entry = checkNotNull(zip.getEntry(key))
                require(entry.size in 1..limit.toLong())
                val bytes = ByteArray(entry.size.toInt())
                java.io.DataInputStream(zip.getInputStream(entry)).use {
                    it.readFully(bytes)
                    require(it.read() < 0)
                }
                check(expected == null || hash(bytes) == expected) { "资料库内容校验失败。" }
                return bytes.decodeToString(throwOnInvalidSequence = true)
            }
            val meta = JSONObject(read("manifest.json", 65536))
            if (desktop != null && meta.opt("format") in setOf("library-package", "library-backup")) {
                return desktop(file)
            }
            require(meta.getString("format") == FORMAT)
            val base = plan(meta.getString("name"), read("snapshot.json", PACKAGE_LIMIT, meta.getString("snapshot")),
                JSONArray(read("reviews.json", PACKAGE_LIMIT, meta.getString("reviews"))), false)
            val required = mutableSetOf("manifest.json", "snapshot.json", "reviews.json")
            val data = if (meta.has("fileHistory")) {
                required.add("file-history.json")
                withHistory(base, JSONObject(read("file-history.json", PACKAGE_LIMIT, meta.get("fileHistory") as String)))
            } else base
            for (id in data.ids) required.add("assets/$id")
            if (meta.has("archiveHash")) {
                val versions = DesktopArchives.list(file)
                require(versions.isNotEmpty())
                required.addAll(ArchiveShelf.entries(versions))
                ArchiveShelf.time(meta)
            } else require(!meta.has("archiveAt"))
            for (entry in zip.entries()) {
                require(required.remove(entry.name) && entry.size in 0..ASSET_LIMIT)
            }
            check(required.isEmpty()) { "资料库缺少附件。" }
            return data
        }
    }

    // 两遍必须逐字节一致。关闭编码器仅刷新当前条目，不关闭外层 ZIP。
    internal class PortablePayload(private val encode: (java.io.Writer) -> Unit) {
        private fun stream(target: OutputStream?, progress: ((Int) -> Unit)?): Pair<Long, String> {
            var count = 0L
            val hash = MessageDigest.getInstance("SHA-256")
            val sink = object : OutputStream() {
                override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    count += length
                    check(count <= PACKAGE_LIMIT) { "资料库内容或日志超出当前导出限制。" }
                    hash.update(bytes, offset, length)
                    target?.write(bytes, offset, length)
                    progress?.invoke(length)
                }
            }
            sink.writer(Charsets.UTF_8).buffered(16384).use(encode)
            return count to hex(hash)
        }
        private val measured = stream(null, null)
        val size get() = measured.first
        val digest get() = measured.second
        fun write(target: OutputStream, progress: (Int) -> Unit) {
            check(stream(target, progress) == measured) { "导出期间资料库内容发生变化。" }
        }
    }
}
