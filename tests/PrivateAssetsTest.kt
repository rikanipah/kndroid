package com.incremental.reading

import java.io.File
import org.json.JSONObject

/** 使用合成的单片图片和多片文件，核对私有缓存与重开行为。 */
internal fun checkPrivateAssets(root: File, ids: List<String>, step: String, read: (String, Long) -> JSONObject) {
    val store = PrivateAssets(root)
    val (image, binary) = ids
    val dir = File(root, "attachments")
    val none = emptySet<String>()
    val free = AssetReferences(none, none, none, none)
    val keep = setOf(image)
    fun count(n: Int) = check(dir.listFiles()?.size == n)
    when (step) {
        "receive" -> {
            check(runCatching { store.receive("../file", read) }.isFailure)
            store.receive(image, read)
            check(store.verified(image))
            store.receive(image) { _, _ -> error("重复下载") }
            count(1)
            for (mode in listOf("stop", "name", "size", "offset", "bytes", "hash")) {
                val failure = runCatching {
                    store.receive(binary) { id, offset ->
                        val chunk = read(id, offset)
                        if (offset > 0) when (mode) {
                            "stop" -> error("中断")
                            "name" -> chunk.put("filename", "changed.bin")
                            "size" -> chunk.put("size", 524302)
                            "offset" -> chunk.put("offset", 0)
                            "bytes" -> chunk.put("data", "AA==")
                            "hash" -> chunk.put("data", "Z" + chunk.getString("data").drop(1))
                        }
                        chunk
                    }
                }
                check(failure.isFailure) { mode }
                if (mode == "hash") check(failure.exceptionOrNull()?.message == "附件内容校验失败。")
                check(!store.verified(binary))
                count(1)
            }
            store.receive(binary, read)
            check(store.verified(binary))
            count(2)
        }
        "clean" -> {
            check(store.verified(image) && store.verified(binary))
            for (refs in listOf(free.copy(live = keep), free.copy(trash = keep), free.copy(conflicts = keep),
                free.copy(recovery = keep), free.copy(live = null), free.copy(trash = null),
                free.copy(conflicts = null), free.copy(recovery = null))) {
                check(!store.removeIfUnused(image, refs) && store.verified(image))
            }
            check(store.removeIfUnused(binary, free.copy(live = keep)))
            count(1)
            check(store.verified(image) && store.removeIfUnused(image, free))
            count(0)
        }
        "refill" -> {
            count(0)
            for (id in ids) store.receive(id, read)
            count(2)
            check(ids.all(store::verified))
        }
        "verify" -> {
            count(2)
            check(ids.all(store::verified))
        }
        else -> error("未知步骤")
    }
}

/** JVM 入口。与 PrivateAssets.kt 和 Android JSON 的 JVM 实现一起编译运行。 */
fun main() {
    val root = java.nio.file.Files.createTempDirectory("private-assets-").toFile()
    try {
        val bytes = listOf(byteArrayOf(1, 2, 3), ByteArray(524301) { 97 })
        val ids = bytes.map { file ->
            java.security.MessageDigest.getInstance("SHA-256").digest(file)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        for (step in listOf("receive", "clean", "refill", "verify")) {
            checkPrivateAssets(root, ids, step) { id, offset ->
                val data = bytes[ids.indexOf(id)]
                val part = data.copyOfRange(offset.toInt(), minOf(data.size, offset.toInt() + 262144))
                JSONObject().put("filename", "sample.bin").put("mime", "application/octet-stream")
                    .put("size", data.size).put("offset", offset)
                    .put("data", java.util.Base64.getEncoder().encodeToString(part))
            }
            println("PASS $step")
        }
    } finally {
        root.deleteRecursively()
    }
}
