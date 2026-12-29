package com.incremental.reading

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** 本机恢复前存档与桌面分发包分开。只接收本机私有目录里的编号，不接受外部路径。 */
internal class RecoveryStore(private val root: File) {
    private val folder = File(root, "pre-restore")
    private val hash = Regex("[a-f0-9]{64}")
    private val idPattern = Regex("[0-9]+-[a-f0-9-]{36}-([a-f0-9]{64})[.]zip")
    private val media = listOf("originals", "attachments")

    private fun directory(dir: File) {
        check(!Files.isSymbolicLink(dir.toPath()) && (dir.isDirectory || dir.mkdir())) { "无法使用恢复目录。" }
    }

    fun checkDrafts() {
        val dir = File(root, "attachment-drafts")
        check(!Files.isSymbolicLink(dir.toPath()) && (!dir.exists() || dir.list()?.isEmpty() == true)) {
            "仍有未保存的附件，请先处理草稿。"
        }
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun copy(input: InputStream, output: OutputStream? = null): String {
        val sha = MessageDigest.getInstance("SHA-256")
        val bytes = ByteArray(65536)
        while (true) {
            val count = input.read(bytes)
            if (count == -1) break
            output?.write(bytes, 0, count)
            sha.update(bytes, 0, count)
        }
        return hex(sha.digest())
    }

    fun save(db: android.database.sqlite.SQLiteDatabase, onProgress: RecoveryProgress = { _, _, _ -> }): String {
        directory(folder)
        val temp = File.createTempFile("writing-", ".part", folder)
        try {
            val mediaItems = mutableListOf<Pair<String, File>>()
            for (area in media) {
                val dir = File(root, area)
                check(!Files.isSymbolicLink(dir.toPath()))
                if (!dir.exists()) continue
                for (item in checkNotNull(dir.listFiles())) {
                    if (area == "attachments" && item.name.startsWith("incoming-") && item.name.endsWith(".part"))
                        continue
                    check(hash.matches(item.name) && item.isFile && !Files.isSymbolicLink(item.toPath()))
                    mediaItems.add(area to item)
                }
            }
            val sha = MessageDigest.getInstance("SHA-256")
            FileOutputStream(temp).use { file ->
                ZipOutputStream(DigestOutputStream(file.buffered(), sha)).use { zip ->
                    // 建流后只设置一次压缩级别（避免 Android Deflater 中途切换级别损坏流），媒体原件已压缩，禁用 DEFLATE 可大幅加速。
                    zip.setLevel(Deflater.NO_COMPRESSION)
                    onProgress("存档本机资料库数据", 0L, 0L)
                    RecoveryRows.write(db, zip)
                    val totalMedia = mediaItems.size.toLong()
                    if (totalMedia > 0L) onProgress("存档本机附件", 0L, totalMedia)
                    var doneMedia = 0L
                    for ((area, item) in mediaItems) {
                        zip.putNextEntry(ZipEntry("$area/${item.name}"))
                        check(item.inputStream().use { copy(it, zip) } == item.name) { "存档附件摘要不一致。" }
                        zip.closeEntry()
                        doneMedia++
                        onProgress("存档本机附件", doneMedia, totalMedia)
                    }
                    zip.finish()
                    zip.flush()
                    file.fd.sync()
                }
            }
            onProgress("校验本机存档完整性", 0L, 0L)
            val digest = hex(sha.digest())
            check(temp.inputStream().use { copy(it) } == digest)
            val diskMedia = mediaItems.mapTo(hashSetOf()) { it.second.name }
            ZipFile(temp).use { validate(it, onProgress, diskMedia) }
            val name = "${System.currentTimeMillis()}-${UUID.randomUUID()}-$digest.zip"
            Files.move(temp.toPath(), File(folder, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
            return name
        } finally {
            temp.delete()
        }
    }

    private fun validate(
        zip: ZipFile,
        onProgress: RecoveryProgress = { _, _, _ -> },
        expectedDiskMedia: Set<String>? = null,
    ) {
        val seen = hashSetOf<String>()
        val files = hashSetOf<String>()
        val total = zip.size().toLong()
        var done = 0L
        if (total > 0L) onProgress("校验本机存档", 0L, total)
        for (entry in zip.entries().asSequence()) {
            check(seen.add(entry.name) && !entry.isDirectory)
            if (entry.name in RecoveryRows.names) {
                done++
                onProgress("校验本机存档", done, total)
                continue
            }
            val parts = entry.name.split('/')
            check(parts.size == 2 && parts[0] in media && hash.matches(parts[1]))
            check(zip.getInputStream(entry).use { copy(it) } == parts[1])
            files.add(parts[1])
            done++
            onProgress("校验本机存档", done, total)
        }
        val refs = RecoveryRows.read(zip)
        if (expectedDiskMedia != null) {
            check(files.containsAll(refs.filter { it in expectedDiskMedia })) { "存档缺少被引用的附件。" }
        }
    }

    fun <T> open(name: String, onProgress: RecoveryProgress = { _, _, _ -> }, action: (ZipFile) -> T): T {
        val expected = checkNotNull(idPattern.matchEntire(name)).groupValues[1]
        directory(folder)
        val file = File(folder, name)
        check(file.isFile && !Files.isSymbolicLink(file.toPath()))
        onProgress("校验本机存档文件", 0L, 0L)
        check(file.inputStream().use { copy(it) } == expected) { "存档文件校验失败。" }
        return ZipFile(file).use {
            validate(it, onProgress)
            action(it)
        }
    }

    // 先补齐内容寻址文件，再提交引用。中断只可能多出校验过的文件，不覆盖原件。
    fun fill(zip: ZipFile, desktop: Map<String, String>? = null, onProgress: RecoveryProgress = { _, _, _ -> }) {
        val paths = desktop?.entries?.associate { "library/assets/" + it.value to it.key }
        check(paths?.size == desktop?.size)
        val remaining = paths?.keys?.toMutableSet()
        val total = (paths?.size ?: zip.size()).toLong()
        var done = 0L
        if (total > 0L) onProgress("写入附件原件", 0L, total)
        for (entry in zip.entries().asSequence()) {
            if (entry.name in RecoveryRows.names) continue
            val (area, id) = if (paths == null) entry.name.split('/')
                else listOf("attachments", paths[entry.name] ?: continue)
            if (remaining != null) check(remaining.remove(entry.name))
            check(area in media && hash.matches(id))
            val dir = File(root, area)
            directory(dir)
            val target = File(dir, id)
            check(!Files.isSymbolicLink(target.toPath()))
            if (target.exists()) {
                check(target.isFile && target.inputStream().use { copy(it) } == id)
                done++
                onProgress("写入附件原件", done, total)
                continue
            }
            val temp = File.createTempFile("incoming-", ".part", folder)
            try {
                FileOutputStream(temp).use { out ->
                    check(zip.getInputStream(entry).use { copy(it, out) } == id)
                    out.fd.sync()
                }
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } finally {
                temp.delete()
            }
            done++
            onProgress("写入附件原件", done, total)
        }
        check(remaining.isNullOrEmpty())
    }
}
