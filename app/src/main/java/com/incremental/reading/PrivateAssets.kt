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
internal class PrivateAssets(privateRoot: File) {
    val invites = ShareInvites(privateRoot)
    private val originals = File(privateRoot, "originals")
    private val dir = File(privateRoot, "attachments")
    private val digestId = Regex("[a-f0-9]{64}")

    fun cachedIds(): Set<String> = dir.listFiles()?.filter {
        digestId.matches(it.name) && it.isFile && !Files.isSymbolicLink(it.toPath())
    }?.mapTo(linkedSetOf()) { it.name } ?: emptySet()

    private fun target(id: String): File {
        require(digestId.matches(id))
        return File(dir, id)
    }

    private fun digest(hash: MessageDigest) = hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }

    fun verified(id: String): Boolean {
        val cached = target(id)
        return matches(File(originals, id), id) || matches(cached, id)
    }

    private fun matches(file: File, id: String): Boolean {
        if (!file.isFile) return false
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(65536)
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

