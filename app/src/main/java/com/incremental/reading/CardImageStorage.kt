package com.incremental.reading

import java.io.File
import java.nio.file.Files

/** 同一存储范围内跨 Activity 共享，避免重建页面时清理仍在使用的草稿。 */
internal class DraftState {
    val owners = mutableMapOf<String, Int>()
    var initialized = false
}

/** 仪器测试独占一份存储，不读取应用的附件偏好，也不复用进程级元数据连接。 */
internal class CardImageStorage(cacheDir: File) : AutoCloseable {
    val root: File = Files.createTempDirectory(cacheDir.toPath(), "kn-test-images-").toFile()
    val drafts = File(root, "attachment-drafts")
    val state = DraftState()
    val names = mutableMapOf<String, String>()
    val metaDb = AssetMetaDb.isolated(root)

    override fun close() {
        metaDb.closeIsolated()
        check(root.deleteRecursively()) { "未能清理测试附件目录。" }
    }
}
