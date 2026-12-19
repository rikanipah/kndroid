package com.incremental.reading

import java.io.File
import java.nio.file.Files

fun main() {
    val root = Files.createTempDirectory("restore-staging-test-").toFile()
    val marker = File(root, "restore-staging/active.lock")
    try {
        val outside = File(root, "originals/restore-100.part")
        outside.parentFile!!.mkdirs()
        outside.writeText("保留原件")
        val dir = RestoreStaging.use(root) { it }
        val temp = File(dir, "restore-100.part").apply { writeText("合成分片") }
        val checkDir = File(dir, "check-45").apply { mkdir() }
        val sql = File(checkDir, "library.sqlite").apply { writeText("合成副本") }
        val unknown = File(checkDir, "unknown").apply { writeText("未知文件") }
        check(runCatching { RestoreStaging.use(root) {} }.isFailure)
        check(temp.isFile && sql.isFile && unknown.readText() == "未知文件")
        check(unknown.delete())
        RestoreStaging.use(root) {
            check(!temp.exists() && !checkDir.exists())
            temp.writeText("使用中")
            check(runCatching { RestoreStaging.use(root) {} }.isFailure)
            check(temp.readText() == "使用中")
        }
        RestoreStaging.use(root) { check(!temp.exists() && marker.isFile) }
        check(outside.readText() == "保留原件")
        println("PASS interrupted transfer cleanup, unknown file, active lock and originals")
    } finally {
        root.deleteRecursively()
    }
}
