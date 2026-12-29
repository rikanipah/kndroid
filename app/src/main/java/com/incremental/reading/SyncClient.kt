package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
internal class RestoreRequired(val address: String) : IllegalStateException(
    "对端资料库已回溯或恢复记录不一致，普通同步已暂停。尚未确认的待发记录已保留，请先核对整库恢复。"
)
internal class DeviceMismatch(message: String) : IllegalStateException(message)
/** 与桌面同步服务交换带版本和优先度声明的请求。 */
internal class SyncClient(internal val peer: String, private val passphrase: String, private val version: String,
                          internal val deviceId: String, private val scale: String,
                          internal val binding: JSONObject? = null, private val invites: ShareInvites? = null,
                          private val connectTimeoutMs: Int = 4500, private val readTimeoutMs: Int? = null,
                          private val sharedRoute: JSONObject? = null,
                          internal val knownContentHeads: Set<String> = emptySet()) {
    init {
        check(version.isNotBlank() && deviceId.isNotBlank() &&
            scale == SyncProtocol.ASCENDING) { "缺少设备标识、版本或优先度声明。" }
    }
    private val base: String = if (peer.startsWith("http")) peer.trimEnd('/') else "http://${peer.trimEnd('/')}"
    private val categoryPeer = CategoryPeer(base, connectTimeoutMs)
    private val keyV2: ByteArray = MessageDigest.getInstance("SHA-256").digest("ir-sync-v2:$passphrase".toByteArray(Charsets.UTF_8))
    internal fun hmacV2(method: String, path: String, body: String, timestamp: String, nonce: String): String {
        RustSyncHost.tryRequestTokenV2(passphrase, method, path, body, timestamp, nonce)?.let { return it }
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
    // 空口令时用单字节 0 密钥：按 RFC 2104，HMAC-SHA256 将短于 64 字节的密钥右侧补零至 64 字节，
    // 与桌面 Node createHmac('sha256', '') 完全一致，同时避开 Java SecretKeySpec 拒绝空数组。
    private val deviceKey = SecretKeySpec(
        passphrase.toByteArray(Charsets.UTF_8).let { if (it.isEmpty()) ByteArray(1) else it },
        "HmacSHA256"
    )
    internal fun verifyDevice(route: JSONObject) {
        check(route.get("deviceId") == deviceId)
        verifyDesktop(route.get("targetId") as String, route)
    }
    internal fun requestPair(body: JSONObject) = post("/sync/pair-request", body)

    internal fun verifyDesktop(target: String, route: JSONObject? = null) {
        check(target != deviceId && UUID.fromString(target).toString() == target)
        val challenge = UUID.randomUUID().toString()
        val body = JSONObject().put("challenge", challenge).put("fromDeviceId", deviceId)
        val reply = post("/sync/health", body, route)
        val remoteId = reply.optString("deviceId", "")
        if (remoteId.isNotEmpty() && remoteId != target) {
            throw DeviceMismatch("设备标识与对端不匹配，已拒绝连接。")
        }
        val expected = proof(challenge, target)
        val proof = reply.opt("proof")
        if (remoteId != target || proof !is String || proof.length != 64 ||
            !MessageDigest.isEqual(expected.toByteArray(), proof.toByteArray())) {
            throw DeviceMismatch("对端无法完成身份核对，请检查版本和同步口令。")
        }
    }

    internal fun probeHealth(expectedDeviceId: String? = null): JSONObject {
        val challenge = UUID.randomUUID().toString()
        val body = JSONObject().put("challenge", challenge).put("fromDeviceId", deviceId)
        val reply = post("/sync/health", body, null)
        val remoteId = reply.optString("deviceId", "").trim().lowercase()
        val remoteProof = reply.optString("proof", "")
        val target = expectedDeviceId?.trim()?.lowercase().orEmpty()
        if (target.isNotEmpty()) {
            if (remoteId.isNotEmpty() && remoteId != target) {
                throw DeviceMismatch("设备标识与对端不匹配，已拒绝连接。")
            }
            val expected = proof(challenge, target)
            if (remoteId != target || remoteProof.length != 64 ||
                !MessageDigest.isEqual(expected.toByteArray(), remoteProof.toByteArray())) {
                throw DeviceMismatch("对端无法完成身份核对，请检查版本和同步口令。")
            }
        } else if (remoteId.isNotEmpty() && remoteProof.length == 64) {
            val expected = proof(challenge, remoteId)
            if (!MessageDigest.isEqual(expected.toByteArray(), remoteProof.toByteArray())) {
                throw DeviceMismatch("对端无法完成身份核对，请检查版本和同步口令。")
            }
        }
        return reply
    }

    internal fun proof(challenge: String, target: String): String {
        RustSyncHost.tryDeviceProof(passphrase, challenge, target)?.let { return it }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(deviceKey)
        val message = listOf("kasaneri-device-v1", challenge, target)
            .joinToString(",", "[", "]", transform = ContentChecks::quote)
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    internal fun shareDecision(message: JSONObject): JSONObject {
        check(binding == null && message.get("deviceId") == deviceId)
        return post("/sync/share", message)
    }

    internal fun notifyPeer(name: String, port: Int): JSONObject {
        return post("/sync/notify", JSONObject().put("name", name).put("port", port))
    }

    internal fun checkGrant() {
        val grant = binding?.getJSONObject("route") ?: sharedRoute ?: return
        checkNotNull(invites).requireActive(grant, peer)
    }

    internal fun restoreKey(): ByteArray = blockKey.copyOf()
    private val blockKey by lazy {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(deviceKey)
        mac.doFinal("kasaneri-restore-block-v1".toByteArray(Charsets.UTF_8))
    }

    var onTransfer: (Boolean) -> Unit = {}

    internal fun post(path: String, body: JSONObject, route: JSONObject? = null): JSONObject {
        checkGrant()
        if (path != "/sync/share") body.put("version", version).put("priorityScale", scale).put("deviceId", deviceId)
        val share = route ?: binding?.getJSONObject("route") ?: sharedRoute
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
        val connection = categoryPeer.post(path)
        try {
            connection.readTimeout = readTimeoutMs ?: if (route == null) 15000 else 45000
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept-Encoding", "gzip")
            connection.setRequestProperty("x-sync-protocol", "2")
            connection.setRequestProperty("x-sync-time", timestamp)
            connection.setRequestProperty("x-sync-nonce", nonce)
            connection.setRequestProperty("x-sync-token", hmacV2("POST", path, text, timestamp, nonce))
            val transferring = path in setOf("/sync/fetch", "/sync/push", "/sync/content/asset", "/sync/content/mobile-attachment")
            if (transferring) onTransfer(true)
            connection.doOutput = true
            connection.outputStream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            val code = SyncCategory.checkReply(connection)
            if (code == 428) throw RestoreRequired(peer)
            check(code != 412) { "版本或资料库优先度刻度不一致，已暂停同步。手机版本 $version。" }
            check(code == 200) { "$path → HTTP $code" }
            check(connection.getHeaderField("x-sync-protocol") == "2") { "对端同步协议不兼容。" }
            val rawStream = if ("gzip".equals(connection.contentEncoding, ignoreCase = true)) {
                java.util.zip.GZIPInputStream(connection.inputStream)
            } else {
                connection.inputStream
            }
            val response = JSONObject(rawStream.bufferedReader(Charsets.UTF_8).use { input ->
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
            if (path !in setOf("/sync/health", "/sync/share", "/sync/pair-request"))
                SyncTraffic.record(connection.contentLength, text.toByteArray().size)
            return response
        } finally {
            if (path in setOf("/sync/fetch", "/sync/push", "/sync/content/asset", "/sync/content/mobile-attachment")) onTransfer(false)
            connection.disconnect()
        }
    }

    fun sendProfiles(decks: Boolean, changes: List<JSONObject>) {
        val pages = mutableListOf<JSONArray>()
        var bytes = 0
        for (row in changes) {
            val size = row.toString().toByteArray().size + 1
            check(size <= 24576) { "设置项过大，已保留待发记录。" }
            if (pages.isEmpty() || bytes + size > 24576 || pages.last().length() >= 256) {
                pages.add(JSONArray())
                bytes = 0
            }
            pages.last().put(row)
            bytes += size
        }
        for (page in pages) {
            val body = JSONObject().put("snapshots", page)
            if (decks) body.put("deckSettings",1).put("pushOnly",true)
            val receipt = post("/sync/settings", body).getJSONObject("received")
            check(receipt.get("rejected") == 0 && receipt.getJSONArray("conflicts").length() == 0 &&
                receipt.getInt("skipped") + receipt.getJSONArray("applied").length() == page.length()) {
                "对端未确认全部设置，已保留待发记录。"
            }
        }
        val received = pullSettings(decks)
        val byKey = (0 until received.length()).map { received.getJSONObject(it) }.associateBy { it.getString("key") }
        check(byKey.size == received.length())
        for (expected in changes) {
            val key = expected.getString("key")
            val saved = byKey[key] ?: error("对端缺少设置回执。")
            fun proof(row: JSONObject) = if (decks) DeckProfiles.head(key.removePrefix("deckOverrides:"),row)
                else StudyProfiles.proof(row)
            check(proof(saved).contentFields() == proof(expected).contentFields() &&
                saved.getJSONArray("ancestors").toString() == expected.getJSONArray("ancestors").toString()) {
                "设置版本回读不一致，已保留本机记录。"
            }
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

    internal fun restoreBranch(data: JSONObject) = post("/sync/content/restore-branch", data)

    internal fun deleteBranch(data: JSONObject): JSONObject {
        check(binding != null)
        return post("/sync/content/delete-branch", data)
    }

    internal fun deleteCard(data: JSONObject): JSONObject {
        check(data.get("restore") == false && binding != null)
        return post("/sync/content/delete", data)
    }

    internal fun restoreDeletedCard(data: JSONObject): JSONObject {
        check(data.get("restore") == true)
        return post("/sync/content/delete", data)
    }

    fun uploadAttachment(data: JSONObject) = post("/sync/content/mobile-attachment", data)
    fun uploadTextEdit(data: JSONObject) = post("/sync/content/mobile-text", data)

    internal fun fetchCardHistory(nodeId: String, category: String, offset: Long): JSONObject {
        require(MountedConflictPeerHistory.validRequest(nodeId, category, offset)) { "无效请求。" }
        check(peerSupportsCardHistory) { "对端版本不支持按需获取当前学习历史。" }
        return MountedConflictPeerHistory.page(post("/sync/content/card-history", JSONObject().put("id", nodeId).put("category", category).put("offset", offset)))
    }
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

    internal var peerDeviceId: String = ""
        private set
    internal var peerSupportsNudge: Boolean = false
        private set
    internal var peerSupportsContentSeq: Boolean = false
        private set
    internal var peerSupportsContentAck: Boolean = false
        private set
    internal var peerSupportsOpStream: Boolean = false
        private set
    internal var peerOpIndex: String = ""
        private set
    internal var peerOpSeq: Long = 0L
        private set
    internal var peerSupportsReadingPoints: Boolean = false
        private set
    internal var peerSupportsClearHistory: Boolean = false
        private set
    internal var peerSupportsMobileText: Boolean = false
        private set
    internal var peerSupportsCardHistory: Boolean = false
        private set
    internal var pendingForceProof: JSONObject? = null
    internal var pendingOpCursor: Pair<String, Long>? = null

    fun assertClockAligned(requireDeletion: Boolean = false) {
        if (binding != null) {
            check(binding.get("address") == peer) { "当前地址与整库恢复设备不一致。" }
            verifyDevice(binding.getJSONObject("route"))
        } else if (sharedRoute != null) verifyDevice(sharedRoute)
        val reply = post("/sync/ping", JSONObject())
        val mismatch = if (binding == null) reply.has("restoreGeneration") ||
            (sharedRoute != null && reply.opt("deviceId") != sharedRoute.get("targetId")) else
            reply.opt("restoreGeneration") != binding.get("generation") ||
                reply.opt("deviceId") != binding.getJSONObject("route").get("targetId")
        if (mismatch) throw RestoreRequired(peer)
        SyncProtocol.checkPeer(reply, version, deviceId, scale, System.currentTimeMillis())
        peerDeviceId = reply.optString("deviceId", "").trim().lowercase()
        peerSupportsNudge = reply.optInt("nudge", 0) == 1
        peerSupportsContentSeq = reply.optInt("contentSeq", 0) == 1
        peerSupportsContentAck = reply.optInt("contentAck", 0) == 1
        peerSupportsOpStream = reply.optInt("opStream", 0) == 1
        peerOpIndex = reply.optString("opIndex", "").trim()
        peerOpSeq = reply.optLong("opSeq", 0L)
        peerSupportsReadingPoints = reply.optInt("readingPoints", 0) == 1
        peerSupportsClearHistory = reply.optInt("clearHistory", 0) == 1
        peerSupportsMobileText = reply.optInt("mobileText", 0) == 1
        peerSupportsCardHistory = reply.optInt("cardHistory", 0) == 1
        if (requireDeletion) check(reply.opt("contentDelete") == 1 && reply.opt("contentDeleteHistory") == 1) {
            "桌面未提供带学习记录核对的删除功能，请更新桌面端。"
        }
    }

    private fun activeIds(protected: Set<String>, db: Db? = null): Set<String> {
        val saved = if (binding?.has("retiredMemory") == true) binding.getJSONArray("retiredMemory") else null
        return activeIdsWithCache(db, protected, saved)
    }

    // 先检查已有记录，重连时不重发已核实的事件。发出后再次核对完整索引和回读内容。
    fun exchange(
        ops: List<JSONObject>,
        known: Set<String>,
        snapshot: String? = null,
        plans: List<ContentChecks.Plan> = emptyList(),
        profiles: RestoredSettings? = null,
        importedMemoryIds: Set<String> = emptySet(),
        db: Db? = null,
        preparedRoot: JSONObject? = null,
        checkLocal: (ReviewChanges.Batch) -> Unit = {}
    ): List<JSONObject> {
        pendingOpCursor = null
        pendingForceProof = null
        val sent = ops.associateBy { it.get("id") as String }
        check(sent.size == ops.size && sent.keys.none { it.isBlank() })
        val protected = known + sent.keys
        val seen = binding?.optJSONArray("deckEvents")
        val imported = hashSetOf<String>().apply {
            addAll(importedMemoryIds)
            if (seen != null) {
                for (i in 0 until seen.length()) {
                    val id = (seen.get(i) as String).also { check(it.startsWith("memory:")) }
                    add(id)
                }
            }
        }
        // O(delta) 游标流快路径：无待推本机事件且对端 opIndex 匹配时跳过全量 /sync/ids。
        if (db != null && sent.isEmpty() && profiles?.writing != true && !needsForceProof(binding)) {
            tryExchangeStreamFastPath(db, known, protected, imported, snapshot, plans, profiles, ::fetch)
                ?.let { return it }
        }
        val before = activeIds(protected, db)
        val incoming = verifyForceBaseline(preparedRoot, plans, fetch((before - protected - imported).toList()))
        validateBoundChanges(snapshot, plans, incoming, profiles, hasLocalPending = sent.isNotEmpty())
        val targets = ReviewChanges.targets(incoming)
        check(before.containsAll(targets) && targets.none { it in sent }) {
            "撤销目标缺失或仍在待发队列，请核对两端记录。"
        }
        val fetched = incoming + fetch(targets.filter { it in known })
        val received = if (binding == null) DeckTree.verifiedContainers(fetched, snapshot) else fetched
        // 体系事件已按整批父子关系核对，原始事件保留给写事务复核。
        val changes = ReviewChanges.prepare(if (binding == null) received else received.filterNot(SystemTree::handles))
        val existing = before.intersect(sent.keys)
        for (op in fetch(existing.toList())) SyncProtocol.checkEcho(sent.getValue(op.getString("id")), op)
        val missing = sent.filterKeys { it !in before }
        if (missing.isEmpty() && profiles?.writing != true) {
            if (peerSupportsOpStream && peerOpIndex.isNotBlank()) pendingOpCursor = peerOpIndex to peerOpSeq
            return received
        }
        checkLocal(changes)
        profiles?.flush(this)
        if (missing.isEmpty()) {
            if (peerSupportsOpStream && peerOpIndex.isNotBlank()) pendingOpCursor = peerOpIndex to peerOpSeq
            return received
        }
        for (batch in missing.values.chunked(500)) {
            val result = post("/sync/push", JSONObject().put("ops", JSONArray(batch)))
            SyncChecks.receipt(batch.size, result.opt("ok"), result.has("error"),
                result.opt("applied"), result.opt("skipped"), result.opt("deferred"),
                result.getJSONArray("conflicts").length())
        }
        check(activeIds(protected, null) == before + sent.keys) {
            "同步期间对端事件已变化，已保留待发记录，请重试。"
        }
        if (db != null && peerDeviceId.isNotBlank()) SyncCursorStore.clearCursor(db, peerDeviceId, "ids_digest")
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

    internal fun pullContentVersions(
        onGapEvidence: ((LegacyContentGapEvidence) -> Unit)? = null,
        onDeletion: ((String, Long) -> Unit)? = null,
    ): List<ContentChecks.Version> {
        val versions = mutableListOf<ContentChecks.Version>()
        val peerIds = LinkedHashSet<String>()
        val receivedIds = ArrayList<String>()
        var after: String? = null
        do {
            val page = post("/sync/content/ids", JSONObject().put("after", after ?: JSONObject.NULL))
            val array = page.getJSONArray("ids")
            val ids = (0 until array.length()).map { array.get(it) as String }
            val next = page.get("nextAfter")
            after = SyncChecks.page(after, ids, if (next === JSONObject.NULL) null else next as String)
            if (ids.isEmpty()) break
            peerIds.addAll(ids)
            val missing = ids.filter { SyncCursorStore.getCachedVersion(it) == null }
            if (missing.isNotEmpty()) {
                val data = post("/sync/content/read", JSONObject().put("ids", JSONArray(missing)).put("includeOrigin", true)).getJSONArray("versions")
                check(data.length() == missing.size) { "对端返回的卡片版本不完整。" }
                for ((index, id) in missing.withIndex()) {
                    val version = data.getJSONObject(index)
                    check(version.get("id") == id) { "卡片版本与请求不匹配。" }
                    val decoded = ContentChecks.decode(version.contentFields())
                    val deletedAt = if (decoded.value == null && version.has("createdAt")) version.getLong("createdAt") else null
                    SyncCursorStore.putCachedVersion(id, decoded, deletedAt)
                    receivedIds.add(id)
                }
            }
            for (id in ids) {
                val (decoded, deletedAt) = checkNotNull(SyncCursorStore.getCachedVersion(id))
                versions.add(decoded)
                if (deletedAt != null) onDeletion?.invoke(id, deletedAt)
            }
        } while (after != null)
        // 列表和版本读取属于检查；只有确实出现本机尚未确认的当前版本时，后续归并才进入同步中。
        if (ContentChecks.heads(versions).any { it.id !in knownContentHeads }) onTransfer(true)
        onGapEvidence?.invoke(LegacyContentGapEvidence(null, peerIds.toList(), receivedIds, emptyList()))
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

/** 只统计最近五秒已完成的同步请求，长度未知的方向不报零。 */
internal object SyncTraffic {
    private data class Sample(val tick: Long, var down: Long = 0, var up: Long = 0)
    private val samples = Array(21) { Sample(-1) }
    private fun tick() = System.nanoTime() / 250_000_000L

    @Synchronized fun record(down: Int, up: Int) {
        val now = tick()
        val index = Math.floorMod(now, 21L).toInt()
        val slot = samples[index].takeIf { it.tick == now } ?: Sample(now).also { samples[index] = it }
        slot.down = if (down < 0 || slot.down < 0) -1 else slot.down + down
        slot.up = if (up < 0 || slot.up < 0) -1 else slot.up + up
    }

    @Synchronized fun read(): JSONObject {
        val now = tick()
        val recent = samples.filter { now - it.tick in 1L..20L }
        fun rate(value: (Sample) -> Long): Any =
            if (recent.any { value(it) < 0 }) JSONObject.NULL else recent.sumOf(value) / 5.0
        return JSONObject().put("down", rate { it.down }).put("up", rate { it.up })
    }
}
