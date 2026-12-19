package com.incremental.reading

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/** 进程中断时 finally 不执行。下次换库前只回收专用目录里的分片和只读双库副本。 */
internal object RestoreStaging {
    private val partial = Regex("restore--?[0-9]+[.]part")
    private val inspection = Regex("check--?[0-9]+")
    private val database = Regex("(library|history)[.]sqlite(-journal|-wal|-shm)?")

    fun <T> use(root: File, action: (File) -> T): T {
        val dir = File(root, "restore-staging")
        check(!Files.isSymbolicLink(dir.toPath()) && (dir.isDirectory || dir.mkdir()))
        val marker = File(dir, "active.lock")
        check(!Files.isSymbolicLink(marker.toPath()))
        RandomAccessFile(marker, "rw").use { file ->
            val lock = checkNotNull(file.channel.tryLock()) { "正在换库，请稍后重试。" }
            try {
                val entries = checkNotNull(dir.listFiles()).filter { it != marker }
                val cleanup = mutableListOf<File>()
                for (entry in entries) {
                    check(!Files.isSymbolicLink(entry.toPath()))
                    if (entry.isDirectory && inspection.matches(entry.name)) {
                        for (copy in checkNotNull(entry.listFiles())) {
                            check(!Files.isSymbolicLink(copy.toPath()) && copy.isFile && database.matches(copy.name))
                            cleanup.add(copy)
                        }
                    } else check(entry.isFile && partial.matches(entry.name)) { "恢复暂存目录含未知文件，已停止换库。" }
                    cleanup.add(entry)
                }
                cleanup.forEach { check(it.delete()) { "无法清理上次换库暂存。" } }
                return action(dir)
            } finally {
                lock.release()
            }
        }
    }
}
