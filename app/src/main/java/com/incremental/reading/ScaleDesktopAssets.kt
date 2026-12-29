package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.zip.ZipFile

/**
 * 桌面 `.kn` 整库包大库直导辅助模块：
 * - 还原 Schema 48 的 `\uFFFC` + `*_objects` 为移动端内嵌附件标记（完整保留 `ir-mask` 遮挡属性）；
 * - 扫描 `node_assets` 与存活卡片正文/答案/嵌入对象中的全部 64 位附件 ID，防止缺导附件；
 * - 负责 zip 完整性校验、附件路径匹配（含按哈希前缀回退）及 SHA-256 原子安装与失败回滚。
 */
internal object ScaleDesktopAssets {
    private val assetIdRegex = Regex("[0-9a-f]{64}")
    private val embedAssetRegex = Regex("!\\[\\[asset:([0-9a-f]{64})")

    private fun encodedName(name: String): String =
        URLEncoder.encode(name, "UTF-8")
            .replace("+", "%20")
            .replace("%21", "!")
            .replace("%27", "'")
            .replace("%28", "(")
            .replace("%29", ")")
            .replace("%7E", "~")

    /** 将桌面 Schema 48 的 `\uFFFC` + `*_objects` 还原为移动端可读的 `![[asset:id|...]]` 标记。 */
    internal fun expandDesktopEmbeds(raw: String, objectsJson: String?): String {
        if (objectsJson.isNullOrBlank() || objectsJson == "[]" || '\uFFFC' !in raw) return raw
        val objects = runCatching { JSONArray(objectsJson) }.getOrNull() ?: return raw
        if (objects.length() == 0) return raw
        return buildString(raw.length + objects.length() * 80) {
            var next = 0
            for (i in 0 until objects.length()) {
                val item = objects.optJSONObject(i) ?: continue
                val at = item.optInt("at", -1)
                if (at < next || at >= raw.length || raw[at] != '\uFFFC') continue
                append(raw, next, at)
                val data = item.optJSONObject("embed")
                fun text(key: String): String = if (data == null || data.isNull(key)) "" else data.optString(key, "")
                val assetId = text("assetId")
                if (assetId.length == 64) {
                    append("![[asset:").append(assetId)
                    val display = text("display")
                    if (display.isNotBlank()) append("|").append(display)
                    val name = text("name")
                    if (name.isNotBlank()) append("|ir-name=").append(encodedName(name))
                    val mask = text("mask")
                    if (mask.isNotBlank()) append("|ir-mask=").append(mask)
                    append("]]")
                } else {
                    append(raw[at])
                }
                next = at + 1
            }
            if (next < raw.length) append(raw, next, raw.length)
        }
    }

    internal fun extractEntry(zip: ZipFile, entryName: String, outFile: File) {
        val entry = checkNotNull(zip.getEntry(entryName)) { "备份包缺少 $entryName。" }
        zip.getInputStream(entry).use { input ->
            FileOutputStream(outFile).use { out ->
                val buf = ByteArray(262144)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
        }
    }

    internal fun readManifestName(zip: ZipFile, knFile: File): String {
        val manifestEntry = zip.getEntry("manifest.json")
        if (manifestEntry != null) {
            val text = zip.getInputStream(manifestEntry).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val meta = JSONObject(text)
            val fmt = meta.optString("format", "")
            check(fmt.isEmpty() || fmt in setOf("library-package", "library-backup")) {
                "不支持的桌面备份格式：$fmt"
            }
            val name = meta.optString("libraryName", "").trim().ifEmpty { meta.optString("name", "").trim() }
            if (name.isNotEmpty()) return name.take(80)
        }
        return knFile.nameWithoutExtension.ifBlank { "导入资料库" }.take(80)
    }

    internal fun checkSqliteIntegrity(dbFile: File) {
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY) { _ -> }.use { sql ->
            sql.rawQuery("PRAGMA quick_check", null).use { c ->
                check(c.moveToFirst() && c.getString(0).equals("ok", ignoreCase = true)) {
                    "备份包内数据库已损坏，已中止导入。"
                }
            }
        }
    }

    private fun tableExists(sql: SQLiteDatabase, name: String): Boolean =
        sql.rawQuery("SELECT 1 FROM main.sqlite_master WHERE type='table' AND name=?", arrayOf(name))
            .use { it.moveToFirst() }

    private fun columnExists(sql: SQLiteDatabase, table: String, column: String): Boolean =
        runCatching {
            sql.rawQuery("PRAGMA main.table_info($table)", null).use { c ->
                while (c.moveToNext()) if (c.getString(1) == column) return true
                false
            }
        }.getOrDefault(false)

    private fun collectEmbedIdsFromText(text: String?, out: MutableSet<String>) {
        if (text.isNullOrEmpty() || !text.contains("asset:")) return
        for (m in embedAssetRegex.findAll(text)) out.add(m.groupValues[1])
    }

    private fun collectEmbedIdsFromObjects(objectsJson: String?, out: MutableSet<String>) {
        if (objectsJson.isNullOrBlank() || objectsJson == "[]" || !objectsJson.contains("assetId")) return
        val arr = runCatching { JSONArray(objectsJson) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val id = arr.optJSONObject(i)?.optJSONObject("embed")?.optString("assetId", "")?.trim().orEmpty()
            if (assetIdRegex.matches(id)) out.add(id)
        }
    }

    /** 汇总全部在用附件：`node_assets` 关系与存活卡片正文/答案/嵌入对象中引用的 64 位附件 ID 取并集。 */
    internal fun collectRequiredAssets(srcMain: SQLiteDatabase): LinkedHashMap<String, String> {
        val assetPathById = HashMap<String, String>()
        if (tableExists(srcMain, "assets")) {
            srcMain.rawQuery("SELECT id, relative_path FROM assets", null).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)?.trim()?.lowercase().orEmpty()
                    val rel = c.getString(1)?.replace('\\', '/')?.trim().orEmpty()
                    if (assetIdRegex.matches(id) && rel.isNotEmpty()) assetPathById[id] = rel
                }
            }
        }
        val required = LinkedHashMap<String, String>()
        val hasNodeAssets = tableExists(srcMain, "node_assets")
        if (hasNodeAssets && tableExists(srcMain, "assets")) {
            srcMain.rawQuery(
                """
                SELECT DISTINCT a.id, a.relative_path
                FROM assets a
                JOIN node_assets na ON na.asset_id = a.id
                JOIN nodes n ON n.id = na.node_id
                WHERE n.deleted_at IS NULL
                """.trimIndent(),
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)?.trim()?.lowercase().orEmpty()
                    val rel = c.getString(1)?.replace('\\', '/')?.trim().orEmpty()
                    if (assetIdRegex.matches(id) && rel.isNotEmpty()) required[id] = rel
                }
            }
        } else {
            required.putAll(assetPathById)
        }

        // 补扫存活卡片正文/答案与 content_objects/answer_objects，防止 node_assets 漏记导致直导缺附件
        if (tableExists(srcMain, "nodes")) {
            val hasObjs = columnExists(srcMain, "nodes", "content_objects")
            val q = if (hasObjs) {
                "SELECT content, answer, content_objects, answer_objects FROM nodes WHERE kind <> 'folder' AND deleted_at IS NULL"
            } else {
                "SELECT content, answer, NULL, NULL FROM nodes WHERE kind <> 'folder' AND deleted_at IS NULL"
            }
            val extraIds = LinkedHashSet<String>()
            srcMain.rawQuery(q, null).use { c ->
                while (c.moveToNext()) {
                    collectEmbedIdsFromText(if (c.isNull(0)) null else c.getString(0), extraIds)
                    collectEmbedIdsFromText(if (c.isNull(1)) null else c.getString(1), extraIds)
                    collectEmbedIdsFromObjects(if (c.isNull(2)) null else c.getString(2), extraIds)
                    collectEmbedIdsFromObjects(if (c.isNull(3)) null else c.getString(3), extraIds)
                }
            }
            for (id in extraIds) {
                if (!required.containsKey(id)) {
                    required[id] = assetPathById[id] ?: "${id.take(2)}/$id"
                }
            }
        }
        return required
    }

    internal fun zipAssetEntryName(zip: ZipFile, relPath: String, id: String): String {
        val norm = relPath.replace('\\', '/').trimStart('/')
        val stripped = norm.removePrefix("assets/").removePrefix("library/assets/")
        val candidates = listOf(
            "library/assets/$stripped",
            "assets/$stripped",
            "library/$norm",
            norm,
            "library/assets/$id",
            "assets/$id",
        )
        candidates.firstOrNull { zip.getEntry(it) != null }?.let { return it }
        val prefixes = listOf("library/assets/${id.take(2)}/$id/", "assets/${id.take(2)}/$id/")
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val name = entries.nextElement().name
            if (prefixes.any { name.startsWith(it) && !name.endsWith("/") }) return name
        }
        error("备份包缺少附件文件（$relPath），已中止导入。")
    }

    internal fun installDesktopAssets(
        zip: ZipFile,
        requiredAssets: Map<String, String>,
        noBackupFilesDir: File,
        onProgress: RecoveryProgress = { _, _, _ -> },
    ): Set<String> {
        if (requiredAssets.isEmpty()) return emptySet()
        val originalsDir = File(noBackupFilesDir, "originals")
        check(originalsDir.isDirectory || originalsDir.mkdirs()) { "无法创建附件存储目录。" }
        val stagedParts = LinkedHashMap<File, Pair<String, File>>()
        val newlyInstalled = LinkedHashSet<String>()
        val total = requiredAssets.size.toLong()
        var done = 0L
        onProgress("安装桌面附件", 0L, total)
        try {
            for ((id, relPath) in requiredAssets) {
                val entryName = zipAssetEntryName(zip, relPath, id)
                val entry = checkNotNull(zip.getEntry(entryName))
                check(entry.size in 0..PortableLibrary.ASSET_LIMIT) { "附件大小异常，已中止导入。" }
                val dest = File(originalsDir, id)
                if (dest.isFile) {
                    check(dest.length() == entry.size) { "附件长度与本机原件不一致，已停止导入。" }
                    val existingHash = dest.inputStream().use { PortableLibrary.copy(it, PortableLibrary.sink, entry.size) }
                    check(existingHash == id) { "本机同名附件损坏，已停止导入。" }
                    val zipHash = zip.getInputStream(entry).use { PortableLibrary.copy(it, PortableLibrary.sink, entry.size) }
                    check(zipHash == id) { "备份包附件内容校验失败，已停止导入。" }
                    done++
                    onProgress("安装桌面附件", done, total)
                    continue
                }
                check(!dest.exists()) { "本机同名附件路径异常，已停止导入。" }
                val part = File.createTempFile("scale-asset-", ".part", originalsDir)
                stagedParts[part] = id to dest
                part.outputStream().use { out ->
                    val actual = zip.getInputStream(entry).use { PortableLibrary.copy(it, out, entry.size) }
                    check(actual == id && part.length() == entry.size) { "备份包附件内容校验失败，已停止导入。" }
                    out.fd.sync()
                }
                done++
                onProgress("安装桌面附件", done, total)
            }
            for ((part, pair) in stagedParts) {
                val (id, dest) = pair
                check(!dest.exists() && part.renameTo(dest)) { "无法保存附件原件，已停止导入。" }
                newlyInstalled.add(id)
            }
            return newlyInstalled
        } catch (e: Exception) {
            for (id in newlyInstalled) runCatching { File(originalsDir, id).delete() }
            throw e
        } finally {
            stagedParts.keys.forEach { it.delete() }
        }
    }
}
