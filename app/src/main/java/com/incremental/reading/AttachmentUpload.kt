package com.incremental.reading

import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64

/** 仅对有共同版本的卡片上传新增引用，原件来自已保存目录，草稿不参与。 */
internal data class AttachmentUpload(val node: String, val parent: String, val content: String,
                                     val answer: String, val ids: Set<String>) {
    companion object {
        private val marker = Regex("""!\[\[asset:([a-f0-9]{64})(?:\|[^\]\r\n]*)?\]\]""")
        private fun tokens(text: String): List<MatchResult> {
            check(!marker.replace(text, "").contains("asset:")) { "附件引用不完整，请核对正文和答案。" }
            return marker.findAll(text).toList()
        }

        fun pending(versions: List<ContentChecks.Version>, local: Map<String, Map<*, *>>,
                    bases: Map<*, *>): List<AttachmentUpload> = ContentChecks.heads(versions).mapNotNull { head ->
            val card = local[head.node] ?: return@mapNotNull null
            val before = head.value ?: return@mapNotNull null
            if (bases[head.node] != head.id || card["kind"] == "folder" || card["title"] != before["title"])
                return@mapNotNull null
            val ids = linkedSetOf<String>()
            for (key in listOf("content", "answer")) {
                val text = card[key] as? String ?: return@mapNotNull null
                if (text == before[key]) continue
                val prior = tokens(before[key] as String)
                var index = 0
                for (token in tokens(text)) {
                    // 只比较附件标识：旧库可能带 |ir-mask=null 等后缀，桌面同一附件版本不带；同标识同顺序视为未删改。
                    if (prior.getOrNull(index)?.groupValues?.get(1) == token.groupValues[1]) index++
                    else ids.add(token.groupValues[1])
                }
                check(index == prior.size) { "原附件已删除、移动或替换，请在桌面核对。" }
            }
            if (ids.isEmpty()) return@mapNotNull null
            check(ids.size <= 128 && card["readingPointsProtected"] != true &&
                (card["readingPoints"] == null || card["readingPoints"] == emptyList<Any>()) &&
                (card["tags"] as? List<*>)?.contains("hold") != true) { "附件变更需在桌面核对。" }
            AttachmentUpload(head.node, head.id, card["content"] as String, card["answer"] as String, ids)
        }
    }

    fun send(source: (String) -> Pair<File, String>, post: (JSONObject) -> JSONObject): String {
        fun request(step: String) = JSONObject().put("node", node).put("parent", parent).put("step", step)
        for (id in ids) {
            val (file, mime) = source(id)
            val size = file.length()
            check(file.isFile && size in 0L..200L * 1024 * 1024) { "附件原件缺失或过大。" }
            val probe = post(request("probe").put("id", id))
            var offset = probe.getLong("nextOffset")
            if (probe.getBoolean("done")) {
                check(offset == size)
                continue
            }
            check(offset in 0L..size && offset % 262144L == 0L)
            val ext = when (mime) {
                "audio/mpeg" -> "mp3"
                "audio/mp4" -> "m4a"
                "video/quicktime" -> "mov"
                "video/x-matroska" -> "mkv"
                else -> mime.substringAfter('/').takeIf {
                    it in setOf("png", "jpeg", "webp", "gif", "mp4", "mpeg", "ogg", "wav", "webm", "flac", "aac")
                } ?: "bin"
            }
            RandomAccessFile(file, "r").use { input ->
                input.seek(offset)
                do {
                    val bytes = ByteArray(minOf(262144L, size - offset).toInt())
                    input.readFully(bytes)
                    val chunk = JSONObject().put("filename", "$id.$ext").put("mime", mime)
                        .put("size", size).put("offset", offset).put("data", Base64.getEncoder().encodeToString(bytes))
                    val reply = post(request("write").put("id", id).put("chunk", chunk))
                    offset += bytes.size
                    check(reply.getLong("nextOffset") == offset && reply.getBoolean("done") == (offset == size)) {
                        "附件分片回执不符，请重试。"
                    }
                } while (offset < size)
            }
        }
        return post(request("commit").put("content", content).put("answer", answer)).getString("id")
    }
}
