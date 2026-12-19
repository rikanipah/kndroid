package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal class RestoreRequired(val address: String) : IllegalStateException(
    "对端资料库已回溯或恢复记录不一致，普通同步已暂停。尚未确认的待发记录已保留，请先核对整库恢复。"
)

/** 与桌面同步服务交换带版本和优先度声明的请求。 */
internal class SyncClient(internal val peer: String, passphrase: String, private val version: String,
                          private val deviceId: String, private val scale: String,
                          private val binding: JSONObject? = null, private val invites: ShareInvites? = null) {
    init {
        check(passphrase.isNotBlank() && version.isNotBlank() && deviceId.isNotBlank() &&
            scale == SyncProtocol.ASCENDING) { "缺少同步口令、设备标识、版本或优先度声明。" }
    }

    private val base: String = if (peer.startsWith("http")) peer.trimEnd('/') else "http://${peer.trimEnd('/')}"
    private val keyV2: ByteArray = MessageDigest.getInstance("SHA-256").digest("ir-sync-v2:$passphrase".toByteArray(Charsets.UTF_8))

    internal fun hmacV2(method: String, path: String, body: String, timestamp: String, nonce: String): String {
        val payload = listOf(method, path, body, timestamp, nonce)
            .joinToString(",", "[", "]", transform = ContentChecks::quote)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyV2, "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    // 回溯只走共享授权通道。版本与刻度在内层声明，整个信封参与请求签名。
    internal fun restorePost(route: JSONObject, data: JSONObject): JSONObject {
        check(route.get("deviceId") == deviceId)
        return post("/sync/restore/block", data, route)
    }

    // 桌面 verifyDevice 使用顶层 challenge 和 share。身份核对不代替后续逐请求共享授权。
    private val deviceKey = SecretKeySpec(passphrase.toByteArray(), "HmacSHA256")
    internal fun verifyDevice(route: JSONObject) {
        check(route.get("deviceId") == deviceId)
        verifyDesktop(route.get("targetId") as String, route)
    }

    internal fun verifyDesktop(target: String, route: JSONObject? = null) {
        check(target != deviceId && UUID.fromString(target).toString() == target)
        val challenge = UUID.randomUUID().toString()
        val reply = post("/sync/health", JSONObject().put("challenge", challenge), route)
        val expected = proof(challenge, target)
        val proof = reply.opt("proof")
        check(reply.opt("deviceId") == target && proof is String && proof.length == 64 &&
            MessageDigest.isEqual(expected.toByteArray(), proof.toByteArray())) {
            "共享设备身份核对失败，已停止传输。"
        }
    }

    internal fun proof(challenge: String, target: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(deviceKey)
        val message = listOf("kasaneri-device-v1", challenge, target)
            .joinToString(",", "[", "]", transform = ContentChecks::quote)
        return mac.doFinal(message.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    internal fun shareDecision(message: JSONObject): JSONObject {
        check(binding == null && message.get("deviceId") == deviceId)
        return post("/sync/share", message)
    }

    internal fun checkGrant() {
        if (binding != null) checkNotNull(invites).requireActive(binding.getJSONObject("route"), peer)
    }

    internal fun restoreKey(): ByteArray = blockKey.copyOf()
    private val blockKey by lazy {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(deviceKey)
        mac.doFinal("kasaneri-restore-block-v1".toByteArray())
    }

    private fun post(path: String, body: JSONObject, route: JSONObject? = null): JSONObject {
        checkGrant()
        if (path != "/sync/share") body.put("version", version).put("priorityScale", scale).put("deviceId", deviceId)
        val share = route ?: binding?.getJSONObject("route")
        if (route == null && binding != null) {
            check(binding.get("address") == peer && share?.get("deviceId") == deviceId)
            body.put("restoreGeneration", binding.get("generation"))
        }
        val text = when {
            path == "/sync/health" && route != null -> body.put("share", checkNotNull(route)).toString()
            share == null -> body.toString()
            else -> JSONObject().put("share", share).put("data", body).toString()
        }
        val timestamp = System.currentTimeMillis().toString()
        val nonce = UUID.randomUUID().toString()
        val connection = URL(base + path).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.connectTimeout = 4500
            connection.readTimeout = if (route == null) 15000 else 45000
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("x-sync-protocol", "2")
            connection.setRequestProperty("x-sync-time", timestamp)
            connection.setRequestProperty("x-sync-nonce", nonce)
            connection.setRequestProperty("x-sync-token", hmacV2("POST", path, text, timestamp, nonce))
            connection.doOutput = true
            connection.outputStream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code == 428) throw RestoreRequired(peer)
            check(code != 412) { "版本或资料库优先度刻度不一致，已暂停同步。手机版本 $version。" }
            check(code == 200) { "$path → HTTP $code" }
            check(connection.getHeaderField("x-sync-protocol") == "2") { "对端同步协议不兼容。" }
            val response = JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { input ->
                if (route == null && path !in setOf("/sync/share", "/sync/health")) input.readText() else buildString {
                    val buffer = CharArray(8192)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        check(length + n <= 1_110_000)
                        append(buffer, 0, n)
                    }
                }
            })
            check(!response.has("error") && (!response.has("ok") || response.get("ok") == true)) {
                "对端未完成同步请求，已保留本机记录。"
            }
            checkGrant()
            return response
        } finally {
            connection.disconnect()
        }
    }

    fun pullSettings(decks: Boolean): JSONArray {
        val body = JSONObject().put("snapshots", JSONArray())
        if (decks) body.put("deckSettings", 1)
        val reply = post("/sync/settings", body)
        val receipt = reply.getJSONObject("received")
        check(receipt.get("rejected") == 0 && receipt.get("skipped") == 0 &&
            receipt.getJSONArray("applied").length() == 0 && receipt.getJSONArray("conflicts").length() == 0)
        return reply.getJSONArray("snapshots")
    }

    fun uploadAttachment(data: JSONObject) = post("/sync/content/mobile-attachment", data)

    fun unusedCache(ids: List<String>): Set<String> {
        val challenge = UUID.randomUUID().toString()
        val path = "/sync/content/asset"
        val reply = post(path, JSONObject().put("ids", JSONArray(ids)).put("challenge", challenge))
        val array = reply.getJSONArray("unused")
        val unused = (0 until array.length()).map { array.get(it) as String }
        check(unused.size <= ids.size && ids.containsAll(unused))
        val proof = hmacV2("CACHE", path, ids.joinToString(","), unused.joinToString(","), challenge)
        check(MessageDigest.isEqual(proof.toByteArray(), (reply.get("proof") as String).toByteArray()))
        return unused.toSet()
    }

    fun readAssetChunk(id: String, offset: Long): JSONObject {
        require(Regex("[a-f0-9]{64}").matches(id) && offset >= 0)
        val request = JSONObject().put("id", id).put("offset", offset)
        return post("/sync/content/asset", request).getJSONObject("chunk")
    }

    fun assertClockAligned() {
        if (binding != null) {
            check(binding.get("address") == peer)
            verifyDevice(binding.getJSONObject("route"))
        }
        val reply = post("/sync/ping", JSONObject())
        val mismatch = if (binding == null) reply.has("restoreGeneration") else
            reply.opt("restoreGeneration") != binding.get("generation") ||
                reply.opt("deviceId") != binding.getJSONObject("route").get("targetId")
        if (mismatch) throw RestoreRequired(peer)
        SyncProtocol.checkPeer(reply, version, deviceId, scale, System.currentTimeMillis())
    }

    private fun activeIds(protected: Set<String>): Set<String> {
        val listing = post("/sync/ids", JSONObject().put("studyChanges", 1)
            .put("eventReceipts", 1).put("discardReceipts", 1))
        val saved = if (binding?.has("retiredMemory") == true) binding.getJSONArray("retiredMemory") else null
        return SyncProtocol.activeIds(listing, protected, saved)
    }

    // 先检查已有记录，重连时不重发已核实的事件。发出后再次核对完整索引和回读内容。
    fun exchange(
        ops: List<JSONObject>,
        known: Set<String>,
        snapshot: String? = null,
        plans: List<ContentChecks.Plan> = emptyList(),
        profiles: RestoredSettings? = null,
        checkLocal: (ReviewChanges.Batch) -> Unit = {}
    ): List<JSONObject> {
        val sent = ops.associateBy { it.get("id") as String }
        check(sent.size == ops.size && sent.keys.none { it.isBlank() })
        val protected = known + sent.keys
        val before = activeIds(protected)
        // 桌面可淘汰旧牌组事件。它们只用于去重，不参与待发记录的保护判断。
        val seen = binding?.optJSONArray("deckEvents")
        val imported = if (seen == null) emptySet() else (0 until seen.length()).mapTo(hashSetOf()) {
            (seen.get(it) as String).also { id -> check(id.startsWith("memory:")) }
        }
        val incoming = fetch((before - protected - imported).toList())
        if (binding != null) {
            // 先核对整批牌组的最终层级，再接收卡片归属。提交时在写事务内再核对一次。
            if (profiles != null || plans.any { it.update || it.insert } || incoming.any { it.opt("kind") == "memory" }) {
                val copy = JSONObject(checkNotNull(snapshot))
                val proof = JSONObject(binding.toString())
                NewCards.stage(copy, plans, proof)
                DeckTree.merge(incoming, copy, proof)
                if (profiles != null && profiles.merge(copy, proof)) {
                    check(sent.isEmpty()) { "桌面排程已变化且本机有待发评价，请先核对双方设置。" }
                }
                RelationSync.apply(incoming, copy, proof)
                RelationAnchor.validate(copy, proof, plans)
                PrerequisiteSync.apply(incoming, copy, proof)
                PrerequisiteAnchors.validate(copy, proof, plans)
            }
        }
        val targets = ReviewChanges.targets(incoming)
        check(before.containsAll(targets) && targets.none { it in sent }) {
            "撤销目标缺失或仍在待发队列，请核对两端记录。"
        }
        val received = incoming + fetch(targets.filter { it in known })
        // 体系事件已按整批父子关系核对，原始事件保留给写事务复核。
        val changes = ReviewChanges.prepare(if (binding == null) received else received.filterNot(SystemTree::handles))
        val existing = before.intersect(sent.keys)
        for (op in fetch(existing.toList())) SyncProtocol.checkEcho(sent.getValue(op.getString("id")), op)
        val missing = sent.filterKeys { it !in before }
        if (missing.isEmpty()) return received
        checkLocal(changes)
        for (batch in missing.values.chunked(500)) {
            val result = post("/sync/push", JSONObject().put("ops", JSONArray(batch)))
            SyncChecks.receipt(batch.size, result.opt("ok"), result.has("error"),
                result.opt("applied"), result.opt("skipped"), result.opt("deferred"),
                result.getJSONArray("conflicts").length())
        }
        check(activeIds(protected) == before + sent.keys) {
            "同步期间对端事件已变化，已保留待发记录，请重试。"
        }
        for (op in fetch(sent.keys.toList())) SyncProtocol.checkEcho(sent.getValue(op.getString("id")), op)
        return received
    }

    private fun fetch(ids: List<String>): List<JSONObject> = ids.chunked(500).flatMap { batch ->
        val array = post("/sync/fetch", JSONObject().put("ids", JSONArray(batch))).getJSONArray("ops")
        val ops = (0 until array.length()).map { array.getJSONObject(it) }
        check(ops.size == batch.size && ops.map { it.get("id") }.toSet() == batch.toSet()) {
            "对端返回的事件不完整，请重试。"
        }
        ops
    }

    internal fun pullContentVersions(): List<ContentChecks.Version> {
        val versions = mutableListOf<ContentChecks.Version>()
        var after: String? = null
        do {
            val page = post("/sync/content/ids", JSONObject().put("after", after ?: JSONObject.NULL))
            val array = page.getJSONArray("ids")
            val ids = (0 until array.length()).map { array.get(it) as String }
            val next = page.get("nextAfter")
            after = SyncChecks.page(after, ids, if (next === JSONObject.NULL) null else next as String)
            if (ids.isEmpty()) break
            val data = post("/sync/content/read", JSONObject().put("ids", JSONArray(ids))).getJSONArray("versions")
            check(data.length() == ids.size) { "对端返回的卡片版本不完整。" }
            for ((index, id) in ids.withIndex()) {
                val version = data.getJSONObject(index)
                check(version.get("id") == id) { "卡片版本与请求不匹配。" }
                versions.add(ContentChecks.decode(version.contentFields()))
            }
        } while (after != null)
        return versions
    }
}

internal fun JSONObject.contentFields(): Map<String, Any?> = contentFields("root")

private fun JSONObject.contentFields(level: String): Map<String, Any?> =
    keys().asSequence().map { it as String }.associateWith { key ->
        when (val field = get(key)) {
            JSONObject.NULL -> null
            is JSONObject -> when {
                level == "root" && key == "value" -> field.contentFields("value")
                level == "value" && key == "todoStart" -> field.contentFields("todoStart")
                level == "todoStart" && key == "origin" -> field.contentFields("origin")
                else -> field
            }
            is JSONArray -> if (key in listOf("parents", "tags", "readingPoints")) {
                List(field.length()) { field.get(it) }
            } else field
            else -> field
        }
    }

