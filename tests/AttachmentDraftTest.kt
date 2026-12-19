package com.incremental.reading

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest

/** 仅注入合成流故障，不代替系统选择器的实际撤权测试。 */
fun main(args: Array<String>) {
    val root = if (args.isEmpty()) Files.createTempDirectory("draft-").toFile()
        else Files.createTempDirectory(File(args.single()).toPath(), "draft-").toFile()
    try {
        val drafts = root.resolve("attachment-drafts")
        val bytes = ByteArray(131073) { (it % 251).toByte() }
        val size = bytes.size.toLong()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val original = root.resolve("originals").also { check(it.mkdir()) }.resolve(digest)
        original.writeBytes(bytes)
        val old = drafts.also { check(it.mkdir()) }.resolve("a".repeat(64))
        old.writeText("kept")
        fun reject(label: String, expected: Long?, open: () -> InputStream?) {
            var published = false
            val error = runCatching { stageAttachment(drafts, expected, open) { _, _ -> published = true } }.exceptionOrNull()
            check(error != null && !published && drafts.listFiles()!!.single() == old)
            check(original.readBytes().contentEquals(bytes) && old.readText() == "kept")
            println("PASS $label")
        }
        reject("denied before open", size) { throw SecurityException() }
        reject("no stream", null) { null }
        reject("denied during copy", null) {
            object : ByteArrayInputStream(bytes) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos > 0) throw SecurityException()
                    return super.read(b, off, len)
                }
            }
        }
        reject("close failure", size) {
            object : ByteArrayInputStream(bytes) { override fun close() { throw IOException() } }
        }
        reject("early EOF", size) { ByteArrayInputStream(bytes, 0, 65536) }
        reject("longer than reported", size - 1) { bytes.inputStream() }
        var opened = false
        reject("over limit", 200L * 1024 * 1024 + 1) { opened = true; bytes.inputStream() }
        check(!opened)
        for (length in listOf(size, null, 0L)) {
            val data = if (length == 0L) byteArrayOf() else bytes
            val id = stageAttachment(drafts, length, { data.inputStream() }) { file, key ->
                check(file.readBytes().contentEquals(data))
                Files.move(file.toPath(), drafts.resolve(key).toPath())
            }
            if (length != 0L) check(id == digest)
            check(drafts.resolve(id).readBytes().contentEquals(data) && drafts.resolve(id).delete())
            println("PASS length=$length")
        }
    } finally {
        root.deleteRecursively()
    }
}
