package com.incremental.reading

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Markdown 体系树导入导出编解码器（支持 .zip 与 SAF 文件夹，保留目录层级与引用附件，不含算法参数）。 */
internal object MarkdownTransferCodec {
    private const val DAY_MS = 86_400_000L
    private const val DEFAULT_TODO_FOLDER_ID = "folder:unfiled"
    private const val DEFAULT_SYSTEM_FOLDER_ID = "system-folder:default"
    private val assetRefRegex = Regex("""!\[\[asset:([a-f0-9]{64})(?:\|([^\]]*))?\]\]""")
    private val mdImageRegex = Regex("""!\[([^\]]*)\]\(([^)\r\n]+)\)""")
    private val wikiEmbedRegex = Regex("""!\[\[([^\]|\r\n]+)(?:\|([^\]]*))?\]\]""")
    private val frontmatterRegex = Regex("""\A---[ \t]*\r?\n([\s\S]*?)^---[ \t]*(?:\r?\n|$)""", RegexOption.MULTILINE)

    data class ImportResult(val folders: Int, val cards: Int, val media: Int, val batchTitle: String)
    data class ExportResult(val folders: Int, val cards: Int, val media: Int)

    private data class SourceFile(
        val relPath: String,
        val open: () -> InputStream?,
    )

    fun exportZip(
        root: JSONObject,
        outZipFile: File,
        resolveAssetFile: (String) -> File?,
        resolveAssetKind: (String) -> String,
    ): ExportResult {
        val sysFolders = root.optJSONArray("systemFolders") ?: JSONArray()
        val cardsArr = root.optJSONArray("cards") ?: JSONArray()
        val folderMap = LinkedHashMap<String, JSONObject>()
        for (i in 0 until sysFolders.length()) {
            val f = sysFolders.getJSONObject(i)
            folderMap[f.getString("id")] = f
        }
        val cardMap = LinkedHashMap<String, JSONObject>()
        for (i in 0 until cardsArr.length()) {
            val c = cardsArr.getJSONObject(i)
            if (c.optString("kind") == "material" && !c.isNull("systemFolderId")) {
                cardMap[c.getString("id")] = c
            }
        }

        val usedPaths = HashSet<String>(listOf("_media"))
        val resolvedPaths = HashMap<String, String>()
        fun pathFor(id: String, isCard: Boolean, stack: MutableSet<String> = HashSet()): String {
            val key = (if (isCard) "c:" else "f:") + id
            resolvedPaths[key]?.let { return it }
            if (!stack.add(key)) return ""
            val obj = (if (isCard) cardMap[id] else folderMap[id]) ?: return ""
            val parentCard = if (isCard) obj.optString("systemParentId", "").takeIf { it.isNotBlank() && it != "null" } else null
            val parentFolder = if (isCard) {
                obj.optString("systemFolderId", "").takeIf { it.isNotBlank() && it != "null" }
            } else {
                obj.optString("parentId", "").takeIf { it.isNotBlank() && it != "null" }
            }
            val dir = when {
                parentCard != null && cardMap.containsKey(parentCard) -> pathFor(parentCard, true, stack)
                parentFolder != null && folderMap.containsKey(parentFolder) -> pathFor(parentFolder, false, stack)
                else -> ""
            }
            val safe = safeName(obj.optString("title", "未命名"))
            val base = if (dir.isEmpty()) safe else "$dir/$safe"
            var candidate = base
            var seq = 1
            while (usedPaths.contains(candidate.lowercase()) || usedPaths.contains("${candidate.lowercase()}.md")) {
                candidate = "$base (${++seq})"
            }
            usedPaths.add(candidate.lowercase())
            if (isCard) usedPaths.add("${candidate.lowercase()}.md")
            resolvedPaths[key] = candidate
            return candidate
        }

        val mediaMap = LinkedHashMap<String, Pair<String, File>>()
        fun rewriteBody(body: String, depth: Int): String = assetRefRegex.replace(body) { m ->
            val aid = m.groupValues[1]
            val alias = m.groupValues[2]
            val file = resolveAssetFile(aid) ?: return@replace m.value
            if (!file.isFile) return@replace m.value
            val pair = mediaMap.getOrPut(aid) {
                val idx = mediaMap.size + 1
                val ext = guessExt(file, resolveAssetKind(aid))
                "${idx}-${aid.take(12)}$ext" to file
            }
            val prefix = if (depth <= 0) "_media/" else "../".repeat(depth) + "_media/"
            val suffix = if (alias.isNotBlank()) "|$alias" else ""
            "![[$prefix${pair.first}$suffix]]"
        }

        var folderCount = 0
        var cardCount = 0
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outZipFile))).use { zip ->
            for (id in folderMap.keys) {
                val p = pathFor(id, false)
                if (p.isNotEmpty()) {
                    zip.putNextEntry(ZipEntry("$p/"))
                    zip.closeEntry()
                    folderCount++
                }
            }
            for ((id, card) in cardMap) {
                val p = pathFor(id, true)
                if (p.isEmpty()) continue
                val depth = p.count { it == '/' }
                val body = rewriteBody(card.optString("content", ""), depth)
                zip.putNextEntry(ZipEntry("$p.md"))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                cardCount++
            }
            for ((_, pair) in mediaMap) {
                val (name, file) = pair
                if (!file.isFile) continue
                zip.putNextEntry(ZipEntry("_media/$name"))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return ExportResult(folderCount, cardCount, mediaMap.size)
    }

    fun importZip(
        zipFile: File,
        root: JSONObject,
        originalsDir: File,
        onAssetImported: (String) -> Unit,
    ): ImportResult {
        ZipFile(zipFile).use { zip ->
            val files = ArrayList<SourceFile>()
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.isDirectory) continue
                val norm = normalizeRelPath(e.name)
                if (norm.isEmpty() || shouldSkipPath(norm)) continue
                files.add(SourceFile(norm) { zip.getInputStream(e) })
            }
            return importSources(files, root, originalsDir, onAssetImported)
        }
    }

    fun importDocumentTree(
        resolver: ContentResolver,
        treeUri: Uri,
        root: JSONObject,
        originalsDir: File,
        onAssetImported: (String) -> Unit,
    ): ImportResult {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val files = ArrayList<SourceFile>()
        fun walk(docId: String, prefix: String) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            resolver.query(childrenUri, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val childId = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    if (name.startsWith(".") || name == "node_modules" || name == "__pycache__") continue
                    val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walk(childId, rel)
                    } else {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        files.add(SourceFile(rel) { resolver.openInputStream(docUri) })
                    }
                }
            }
        }
        walk(rootDocId, "")
        return importSources(files, root, originalsDir, onAssetImported)
    }

    private fun importSources(
        allFiles: List<SourceFile>,
        root: JSONObject,
        originalsDir: File,
        onAssetImported: (String) -> Unit,
    ): ImportResult {
        val mdFiles = allFiles.filter { it.relPath.endsWith(".md", ignoreCase = true) }.sortedBy { it.relPath }
        check(mdFiles.isNotEmpty()) { "所选位置未找到可导入的 Markdown（.md）文件。" }

        val byRel = HashMap<String, SourceFile>()
        val byName = HashMap<String, SourceFile>()
        for (f in allFiles) {
            byRel[f.relPath.lowercase()] = f
            byName.putIfAbsent(f.relPath.substringAfterLast('/').lowercase(), f)
        }

        val settings = root.optJSONObject("settings") ?: JSONObject()
        val defaultSysEnabled = settings.optBoolean("defaultSystemEnabled", true)
        val defaultTodoEnabled = settings.optBoolean("defaultTodoEnabled", true)
        val sysFolders = root.optJSONArray("systemFolders") ?: JSONArray().also { root.put("systemFolders", it) }
        val foldersArr = root.optJSONArray("folders") ?: JSONArray().also { root.put("folders", it) }
        val cardsArr = root.optJSONArray("cards") ?: JSONArray().also { root.put("cards", it) }

        val batchTitle = nextBatchTitle(sysFolders, if (defaultSysEnabled) DEFAULT_SYSTEM_FOLDER_ID else null)
        val newCardIds = CoreNative.importCardIds()
        val batchSysId = "system-folder:md-${UUID.randomUUID()}"
        sysFolders.put(
            JSONObject()
                .put("id", batchSysId)
                .put("parentId", if (defaultSysEnabled) DEFAULT_SYSTEM_FOLDER_ID else JSONObject.NULL)
                .put("title", batchTitle)
                .put("position", sysFolders.length() + 1),
        )

        val todoFolderId = if (defaultTodoEnabled) DEFAULT_TODO_FOLDER_ID else {
            val newTodoId = "folder:md-${UUID.randomUUID()}"
            foldersArr.put(
                JSONObject()
                    .put("id", newTodoId)
                    .put("parentId", JSONObject.NULL)
                    .put("title", batchTitle)
                    .put("position", foldersArr.length() + 1),
            )
            newTodoId
        }

        val folderCache = HashMap<String, String>()
        var importedFolders = 1
        var importedCards = 0
        var importedMedia = 0
        val installedByRel = HashMap<String, String>()

        fun ensureSysFolder(dirRel: String): String {
            if (dirRel.isEmpty()) return batchSysId
            var parentId = batchSysId
            val acc = StringBuilder()
            for (seg in dirRel.split('/').filter { it.isNotBlank() }) {
                if (acc.isNotEmpty()) acc.append('/')
                acc.append(seg)
                val key = acc.toString()
                parentId = folderCache.getOrPut(key) {
                    val fid = "system-folder:md-${UUID.randomUUID()}"
                    sysFolders.put(
                        JSONObject()
                            .put("id", fid)
                            .put("parentId", parentId)
                            .put("title", seg)
                            .put("position", sysFolders.length() + 1),
                    )
                    importedFolders++
                    fid
                }
            }
            return parentId
        }

        fun installAttachment(refPath: String, currentDir: String): String? {
            val clean = refPath.trim().substringBefore('#').substringBefore('?')
            if (clean.isEmpty() || clean.startsWith("http://") || clean.startsWith("https://") || clean.startsWith("asset:")) return null
            val resolved = resolveRelative(currentDir, clean)
            val target = byRel[resolved.lowercase()] ?: byName[clean.substringAfterLast('/').lowercase()] ?: return null
            installedByRel[target.relPath]?.let { return it }
            val input = target.open() ?: return null
            if (!originalsDir.isDirectory) originalsDir.mkdirs()
            val part = File.createTempFile("md-media-", ".part", originalsDir)
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                input.use { stream ->
                    part.outputStream().use { out ->
                        val buf = ByteArray(16384)
                        while (true) {
                            val n = stream.read(buf)
                            if (n <= 0) break
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                    }
                }
                val hex = digest.digest().joinToString("") { "%02x".format(it) }
                val dest = File(originalsDir, hex)
                if (!dest.exists()) {
                    check(part.renameTo(dest)) { "保存 Markdown 附件失败。" }
                    importedMedia++
                    onAssetImported(hex)
                } else {
                    part.delete()
                }
                installedByRel[target.relPath] = hex
                return hex
            } catch (e: Exception) {
                part.delete()
                throw e
            }
        }

        val nowMs = System.currentTimeMillis()
        for (file in mdFiles) {
            val rawText = file.open()?.use { it.bufferedReader(Charsets.UTF_8).readText() } ?: continue
            val dirRel = if ('/' in file.relPath) file.relPath.substringBeforeLast('/') else ""
            val fallbackTitle = file.relPath.substringAfterLast('/').removeSuffix(".md").removeSuffix(".MD").ifBlank { "未命名" }
            val (title, rawBody, tags) = parseMarkdown(rawText, fallbackTitle)
            val sysFolderId = ensureSysFolder(dirRel)

            var body = wikiEmbedRegex.replace(rawBody) { m ->
                val target = m.groupValues[1]
                val aid = installAttachment(target, dirRel) ?: return@replace m.value
                val baseName = target.substringAfterLast('/')
                val enc = runCatching { URLEncoder.encode(baseName, "UTF-8") }.getOrDefault(baseName)
                "![[asset:$aid|ir-name=$enc]]"
            }
            body = mdImageRegex.replace(body) { m ->
                val target = m.groupValues[2].trim().trim('<', '>')
                val aid = installAttachment(target, dirRel) ?: return@replace m.value
                val baseName = target.substringAfterLast('/')
                val enc = runCatching { URLEncoder.encode(baseName, "UTF-8") }.getOrDefault(baseName)
                "![[asset:$aid|ir-name=$enc]]"
            }

            val cardId = newCardIds.next()
            val tagArr = JSONArray()
            tags.forEach { if (it != "hold" && it != "buried") tagArr.put(it) }
            cardsArr.put(
                JSONObject()
                    .put("id", cardId)
                    .put("kind", "material")
                    .put("parentId", todoFolderId)
                    .put("folderId", todoFolderId)
                    .put("deckId", "review-deck:default")
                    .put("systemFolderId", sysFolderId)
                    .put("systemParentId", JSONObject.NULL)
                    .put("systemPosition", importedCards + 1)
                    .put("title", title)
                    .put("content", body)
                    .put("answer", "")
                    .put("revision", 1)
                    .put("enabled", false)
                    .put("stage", 0)
                    .put("dueAt", nowMs)
                    .put("buriedUntil", 0)
                    .put("readingEnabled", false)
                    .put("readingDueAt", nowMs)
                    .put("readingIntervalMs", DAY_MS)
                    .put("readingReps", 0)
                    .put("readingBuriedUntil", 0)
                    .put("state", JSONObject())
                    .put("tags", tagArr)
                    .put("lapses", 0)
                    .put("priority", settings.optInt("defaultPriority", 5))
                    .put("contentUpdatedAt", nowMs)
                    .put("createdAt", java.time.Instant.ofEpochMilli(nowMs).toString()),
            )
            importedCards++
        }
        return ImportResult(importedFolders, importedCards, importedMedia, batchTitle)
    }

    private fun parseMarkdown(raw: String, fallbackTitle: String): Triple<String, String, List<String>> {
        val text = raw.removePrefix("\uFEFF")
        val m = frontmatterRegex.find(text)
        var title = fallbackTitle
        val tags = LinkedHashSet<String>()
        var body = text
        if (m != null && m.range.first == 0) {
            body = text.substring(m.range.last + 1)
            val lines = m.groupValues[1].lines()
            var inTagsList = false
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.startsWith("title:", ignoreCase = true)) {
                    inTagsList = false
                    val v = trimmed.substringAfter(':').trim().trim('"', '\'')
                    if (v.isNotBlank()) title = v
                } else if (trimmed.startsWith("tags:", ignoreCase = true)) {
                    val rest = trimmed.substringAfter(':').trim()
                    if (rest.isEmpty()) {
                        inTagsList = true
                    } else {
                        inTagsList = false
                        rest.trim('[', ']').split(',', ' ').map { it.trim().trim('"', '\'', '#') }
                            .filter { it.isNotBlank() }.forEach { tags.add(it) }
                    }
                } else if (inTagsList && trimmed.startsWith("-")) {
                    val v = trimmed.removePrefix("-").trim().trim('"', '\'', '#')
                    if (v.isNotBlank()) tags.add(v)
                } else if (trimmed.isNotEmpty() && !line.startsWith(" ") && !line.startsWith("\t")) {
                    inTagsList = false
                }
            }
        }
        return Triple(title.take(120), body.replace("\r\n", "\n"), tags.toList())
    }

    private fun nextBatchTitle(arr: JSONArray, parentId: String?): String {
        val existing = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val p = o.optString("parentId", "").takeIf { it.isNotBlank() && it != "null" }
            if (p == parentId) existing.add(o.optString("title", ""))
        }
        var n = 1
        while (existing.contains("导入($n)")) n++
        return "导入($n)"
    }

    private fun normalizeRelPath(raw: String): String =
        raw.replace('\\', '/').trimStart('/').split('/').filter { it.isNotEmpty() && it != "." && it != ".." }.joinToString("/")

    private fun shouldSkipPath(norm: String): Boolean =
        norm.split('/').any { it.startsWith(".") || it == "__MACOSX" || it == "node_modules" || it == "__pycache__" }

    private fun resolveRelative(baseDir: String, rel: String): String {
        val parts = ArrayList<String>()
        if (baseDir.isNotEmpty() && !rel.startsWith("/")) parts.addAll(baseDir.split('/').filter { it.isNotEmpty() })
        for (seg in rel.replace('\\', '/').split('/')) {
            when {
                seg.isEmpty() || seg == "." -> {}
                seg == ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    private fun safeName(value: String): String =
        value.replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_").trim().take(60).trimEnd('.', ' ').ifBlank { "未命名" }

    private fun guessExt(file: File, kind: String): String {
        val head = ByteArray(12)
        val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (n >= 4 && head[0] == 0x89.toByte() && head[1] == 0x50.toByte()) return ".png"
        if (n >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()) return ".jpg"
        if (n >= 4 && head[0] == 0x47.toByte() && head[1] == 0x49.toByte()) return ".gif"
        if (n >= 12 && String(head, 0, 4) == "RIFF" && String(head, 8, 4) == "WEBP") return ".webp"
        if (n >= 4 && String(head, 0, 4) == "%PDF") return ".pdf"
        return when (kind) {
            "audio" -> ".mp3"; "video" -> ".mp4"; "image" -> ".png"; else -> ".bin"
        }
    }
}
