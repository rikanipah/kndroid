package com.incremental.reading

import java.io.File
import java.util.UUID
import java.util.zip.ZipFile

/** 与 tests/restore-loop.cjs 共同检查回溯包暂存，不换库。 */
fun main(args: Array<String>) {
    val dir = File(args[0])
    val client = SyncClient(args[1], "fixture", "test", args[3], SyncProtocol.ASCENDING)
    var inspections = 0
    var revokeDuringDownload = false
    fun run(from: String? = null, invite: String = args[5], revoked: Int = -1, uses: Long = 0): Boolean {
        var checks = 0
        val transfer = RestoreTransfer(client,args[2],args[3],args[4],invite,from) {
            if (revokeDuringDownload && dir.listFiles()!!.any { it.extension == "part" && it.length() == 524288L }) {
                revokeDuringDownload = false
                println("revoke")
                check(readlnOrNull() == "revoked")
            }
            check(++checks != revoked) { "撤销共享" }
        }
        return transfer.receive(dir, { uses }) { file, offer ->
            val mismatch = org.json.JSONObject(offer.toString()).put("uses", 3)
            check(runCatching { checkRestoreArchive(file, mismatch) }.exceptionOrNull()
                ?.message == "回溯次数与资料库不一致。")
            val bad = File(dir, "changed.zip")
            val history = File(args[8]).readBytes()
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(history)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            for (orphan in listOf(false, true)) try {
                ZipFile(file).use { input ->
                    java.util.zip.ZipOutputStream(bad.outputStream()).use { out ->
                        for (entry in input.entries().asSequence()) {
                            out.putNextEntry(java.util.zip.ZipEntry(entry.name))
                            var bytes = input.getInputStream(entry).use { it.readBytes() }
                            if (orphan && entry.name == "library/history.sqlite") bytes = history
                            if (orphan && entry.name == "manifest.json") bytes = org.json.JSONObject(bytes.decodeToString())
                                .put("historySha256", hash).toString().toByteArray()
                            if (!orphan && entry.name.endsWith(args[7])) bytes[0] = (bytes[0].toInt() xor 1).toByte()
                            out.write(bytes)
                            out.closeEntry()
                        }
                    }
                }
                check(runCatching { checkRestoreArchive(bad, offer) }.exceptionOrNull()
                    ?.message == if (orphan) "历史记录引用的卡片不存在。" else "附件内容与摘要不符。")
            } finally {
                bad.delete()
            }
            inspections++
            check(offer.getString("generation") == args[6])
            ZipFile(file).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toList()
                check(names.any { it.endsWith("manifest.json") } && names.any { it.endsWith(args[7]) }) { names.toString() }
            }
        }
    }
    fun rejected(action: () -> Unit) {
        check(runCatching(action).isFailure)
        check(inspections == 0 && dir.listFiles()!!.isEmpty())
    }
    val wrong = org.json.JSONObject().put("deviceId", args[3]).put("targetId", UUID.randomUUID().toString())
        .put("sharedId", args[2]).put("inviteId", args[5])
    check(runCatching { client.verifyDevice(wrong) }.exceptionOrNull()?.message == "共享设备身份核对失败，已停止传输。")
    rejected { run(invite = UUID.randomUUID().toString()) }
    check(!run(from = "f".repeat(64)))
    rejected { run(uses = Long.MAX_VALUE) }
    rejected { run(revoked = 4) }
    rejected { run() } // 服务端在第二块模拟中断
    rejected { run() } // 服务端在第二块返回内容损坏的分片
    check(run() && inspections == 1 && dir.listFiles()!!.isEmpty())
    revokeDuringDownload = true
    check(runCatching { run() }.exceptionOrNull()?.message?.contains("HTTP 403") == true)
    check(!revokeDuringDownload && dir.listFiles()!!.isEmpty())
    check(runCatching { run() }.exceptionOrNull()?.message?.contains("HTTP 403") == true)
    check(inspections == 1 && dir.listFiles()!!.isEmpty())
    System.err.println("PASS desktop identity and persisted grant revocation")
    System.err.println("PASS SQLite, orphan history, uses, asset bytes, grant, ancestry, replay, revoke, interrupt, digest, retry and staged ZIP")
}
