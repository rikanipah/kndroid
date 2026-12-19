package com.incremental.reading

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest

/** 只有来源流正常关闭且已知长度相符，才允许发布手选附件草稿。 */
internal fun stageAttachment(
    drafts: File,
    expectedSize: Long?,
    open: () -> InputStream?,
    publish: (File, String) -> Unit
): String {
    val limit = 200L * 1024 * 1024
    require(expectedSize == null || expectedSize in 0..limit)
    check(drafts.isDirectory || drafts.mkdirs())
    val tmp = File.createTempFile("file-", ".part", drafts)
    try {
        val hash = MessageDigest.getInstance("SHA-256")
        checkNotNull(open()).use { input ->
            FileOutputStream(tmp).use { out ->
                val buffer = ByteArray(65536)
                var size = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    size += n
                    check(n > 0 && size <= (expectedSize ?: limit))
                    hash.update(buffer, 0, n)
                    out.write(buffer, 0, n)
                }
                check(expectedSize == null || size == expectedSize)
                out.fd.sync()
            }
        }
        val id = hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        publish(tmp, id)
        return id
    } finally {
        tmp.delete()
    }
}
