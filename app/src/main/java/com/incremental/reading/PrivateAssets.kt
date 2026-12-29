package com.incremental.reading

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64

/** 调用方在同一资料库写锁内提供完整引用。任一来源未知时不清理。 */
internal data class AssetReferences(
    val live: Set<String>?,
    val trash: Set<String>?,
    val conflicts: Set<String>?,
    val recovery: Set<String>?
) {
    fun canRemove(id: String) = listOf(live, trash, conflicts, recovery).all { it != null && id !in it }
}

/** 根目录由宿主提供应用私有的 noBackupFilesDir。仅用摘要命名，校验后原子替换。 */
internal class PrivateAssets(
    privateRoot: File,
    private val identity: (File) -> String = { error("无法识别私有附件来源。") },
    internal val otherReferences: () -> Set<String> = { emptySet() }
) {
    val invites = ShareInvites(privateRoot)
    private val originals = File(privateRoot, "originals")
    private val dir = File(privateRoot, "attachments")
    private val metaDb = AssetMetaDb.forRoot(privateRoot)
    private val digestId = Regex("[a-f0-9]{64}")

    fun cachedIds(): Set<String> = AssetPaths.listAssetIds(dir)

    // 只统计当前库实际引用的文件。相同摘要优先计入原件，不重复计算缓存。
    fun usage(all: Set<String>, live: Set<String>): JSONObject {
        require(all.containsAll(live) && all.all(digestId::matches))
        var originalsCount = 0
        var cachedCount = 0
        var bytes = 0L
        val missing = org.json.JSONArray()
        val origDirSafe = originals.isDirectory && !Files.isSymbolicLink(originals.toPath())
        val cacheDirSafe = dir.isDirectory && !Files.isSymbolicLink(dir.toPath())
        fun regularFileSize(file: File): Long {
            val attrs = try {
                Files.readAttributes(
                    file.toPath(),
                    java.nio.file.attribute.BasicFileAttributes::class.java,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS
                )
            } catch (_: Exception) {
                return -1L
            }
            return if (attrs.isRegularFile && !attrs.isSymbolicLink && file.canRead()) attrs.size() else -1L
        }
        for (id in all) {
            val origFile = if (origDirSafe) AssetPaths.findExisting(originals, id) else null
            val origSize = if (origFile != null) regularFileSize(origFile) else -1L
            if (origSize >= 0L) {
                originalsCount++; bytes += origSize
                continue
            }
            val cacheFile = if (cacheDirSafe) AssetPaths.findExisting(dir, id) else null
            val cacheSize = if (cacheFile != null) regularFileSize(cacheFile) else -1L
            if (cacheSize >= 0L) {
                cachedCount++; bytes += cacheSize
            } else {
                missing.put(id)
            }
        }
        return JSONObject().put("live", live.size).put("trashOnly", all.size - live.size)
            .put("originals", originalsCount).put("cached", cachedCount)
            .put("bytes", bytes).put("missing", missing)
    }

    fun fileMeta(id: String): Pair<String, Long> {
        if (!digestId.matches(id)) return "missing" to 0L
        fun available(file: File) = !Files.isSymbolicLink(file.parentFile!!.toPath()) &&
            !Files.isSymbolicLink(file.toPath()) && file.isFile && file.canRead()
        val original = File(originals, id)
        if (available(original)) return "original" to original.length()
        val cache = target(id)
        if (available(cache)) return "cached" to cache.length()
        return "missing" to 0L
    }

    private fun target(id: String): File {
        require(digestId.matches(id))
        return File(dir, id)
    }

    private fun digest(hash: MessageDigest) = AssetPaths.hexDigest(hash.digest())

    fun verified(id: String): Boolean {
        val orig = AssetPaths.findExisting(originals, id)
        if (orig != null && matchesCached(orig, id)) return true
        val cached = AssetPaths.findExisting(dir, id)
        return cached != null && matchesCached(cached, id)
    }

    private fun matchesCached(file: File, id: String): Boolean {
        if (!file.isFile) return false
        val len = file.length()
        val mod = file.lastModified()
        if (metaDb.isVerified(id, len, mod)) return true
        if (!matches(file, id)) return false
        metaDb.markVerified(id, len, mod)
        return true
    }

    private fun matches(file: File, id: String): Boolean {
        if (!file.isFile) return false
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(262144)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        return digest(hash) == id
    }

    @Synchronized
    fun removeIfUnused(id: String, refs: AssetReferences): Boolean {
        val file = target(id)
        return refs.canRemove(id) && file.isFile && file.delete()
    }

    fun originalStamp(id: String): String? {
        require(digestId.matches(id))
        val file = File(originals, id)
        if (!file.isFile || Files.isSymbolicLink(originals.toPath()) || Files.isSymbolicLink(file.toPath())) return null
        return identity(file)
    }

    // 只从永久删除的候选中移除已验明的原件。损坏、被替换或路径异常时不动文件。
    @Synchronized
    fun retireOriginal(id: String, protected: Set<String>): Boolean {
        require(digestId.matches(id))
        if (id in protected || Files.isSymbolicLink(originals.toPath())) return false
        val file = File(originals, id)
        if (Files.isSymbolicLink(file.toPath()) || !matches(file, id)) return false
        return file.delete()
    }

    private fun number(chunk: JSONObject, key: String): Long = when (val n = chunk.get(key)) {
        is Int -> n.toLong()
        is Long -> n
        else -> error("附件分片参数无效。")
    }

    @Synchronized
    fun receive(id: String, read: (String, Long) -> JSONObject) {
        if (verified(id)) return
        check(dir.isDirectory || dir.mkdirs())
        val file = target(id)
        val temp = File.createTempFile("incoming-", ".part", dir)
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            var metadata: Triple<String, String, Long>? = null
            var offset = 0L
            FileOutputStream(temp).use { out ->
                do {
                    val chunk = read(id, offset)
                    val size = number(chunk, "size")
                    val name = chunk.get("filename") as String
                    val mime = chunk.get("mime") as String
                    val meta = Triple(name, mime, size)
                    check(size in 0L..9007199254740991L && number(chunk, "offset") == offset &&
                        name.length in 1..255 && name.none { it.isISOControl() || it == '/' || it.code == 92 } &&
                        mime.length <= 127 && Regex("[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+").matches(mime) &&
                        (metadata == null || metadata == meta)) { "附件分片信息不一致。" }
                    metadata = meta
                    val data = chunk.get("data") as String
                    val expected = minOf(262144L, size - offset).toInt()
                    check(data.length == (expected + 2) / 3 * 4)
                    val bytes = Base64.getDecoder().decode(data)
                    check(bytes.size == expected && Base64.getEncoder().encodeToString(bytes) == data)
                    hash.update(bytes)
                    out.write(bytes)
                    offset += bytes.size
                } while (offset < size)
                check(digest(hash) == id) { "附件内容校验失败。" }
                out.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }
}

