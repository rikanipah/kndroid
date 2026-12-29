package com.incremental.reading

import java.nio.file.Files
import java.security.MessageDigest
import org.json.JSONObject

/** 用合成原件模拟中断续传，也可连接隔离桌面服务校验版本回读。 */
fun main(args: Array<String>) {
    val root = Files.createTempDirectory("mobile-attachment").toFile()
    try {
        val bytes = ByteArray(620000) { (it % 251).toByte() }
        val id = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val file = root.resolve("originals").also { it.mkdir() }.resolve(id).also { it.writeBytes(bytes) }
        val assets = PrivateAssets(root)
        assets.receive(id) { _, _ -> error("已有原件不应再下载") }
        check(!root.resolve("attachments").exists())
        val client = args.firstOrNull()?.let { SyncClient(it, "synthetic-attachment", "test", "phone", SyncProtocol.ASCENDING) }
        client?.assertClockAligned()
        val rows = client?.pullContentVersions() ?: listOf(ContentChecks.Version("v", "c", emptyList(),
            mapOf("kind" to "topic", "title" to "素材", "content" to "原文", "answer" to "")))
        val base = ContentChecks.heads(rows).single { it.value?.get("kind") == "topic" }
        val original = base.value!!.entries.associate { it.key to it.value }
        val text = "原文 ![[asset:$id|ir-name=sample.bin]]"
        val card = original + mapOf("content" to text, "answer" to "![[asset:$id]]")
        val local = mapOf(base.node to card)
        val bases = mapOf(base.node to base.id)
        val item = AttachmentUpload.pending(rows, local, bases).single()
        check(item.ids == setOf(id))
        check(AttachmentUpload.pending(rows, local, emptyMap<String,String>()).isEmpty())
        // 桌面共同基线不带后缀，旧库本地同附件带 |ir-mask=null：同标识同顺序不算删除或替换。
        val suffixed = original + mapOf("content" to "原文 ![[asset:$id|ir-mask=null]]", "answer" to "![[asset:$id|ir-mask=null]]")
        val withAssetBase = listOf(ContentChecks.Version("v2", "c", emptyList(),
            original + mapOf("content" to "原文 ![[asset:$id]]", "answer" to "![[asset:$id]]")))
        val suffixedBases = mapOf(base.node to "v2")
        check(AttachmentUpload.pending(withAssetBase, mapOf(base.node to suffixed), suffixedBases).isEmpty())
        val other = "f".repeat(64)
        check(runCatching {
            AttachmentUpload.pending(withAssetBase, mapOf(base.node to (suffixed + ("content" to "原文 ![[asset:$other]]"))), suffixedBases)
        }.isFailure)
        check(runCatching {
            AttachmentUpload.pending(rows, mapOf(base.node to card + ("readingPointsProtected" to true)), bases)
        }.isFailure)
        var offset = 0L
        val offsets = mutableListOf<Long>()
        fun send(interrupt: Boolean) = item.send({ file to "application/octet-stream" }) { body ->
            val chunk = body.optJSONObject("chunk")
            if (chunk != null) {
                val at = chunk.getLong("offset")
                if (interrupt && at > 0L) error("offline")
                check(at == offset)
                offsets.add(at)
                offset += java.util.Base64.getDecoder().decode(chunk.getString("data")).size
            }
            client?.uploadAttachment(body) ?: if (body.getString("step") == "commit") JSONObject().put("id","head")
                else JSONObject().put("done",offset == bytes.size.toLong()).put("nextOffset",offset)
        }
        check(runCatching { send(true) }.exceptionOrNull()?.message == "offline")
        val receipt = send(false)
        check(offsets == listOf(0L,262144L,524288L))
        if (client != null) {
            val pulled = client.pullContentVersions()
            val confirmed = ContentChecks.heads(pulled).single { it.node == base.node }
            check(confirmed.id == receipt && confirmed.value!!["content"] == text)
            check(AttachmentUpload.pending(pulled,local,bases).isEmpty())
            val all = rows.associate { it.node to checkNotNull(it.value) } + local
            check(ContentChecks.plan(pulled, all, rows.associate { it.node to it.id }, ensureAsset = { check(it == id) }).none { it.update })
        }
        println("PASS attachment upload, interrupted resume and duplicate reference")
    } finally {
        root.deleteRecursively()
    }
}
