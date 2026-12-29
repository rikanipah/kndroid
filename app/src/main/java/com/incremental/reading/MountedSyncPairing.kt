package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * 挂载库宿主配对与局域网发现：设备级身份与已配对表由 GlobalSyncIdentity 统一维护，
 * 控制面复用 [MobileSyncControlServer] 处理健康核对、配对回执与唤醒，不读写旧库。
 */
internal class MountedSyncPairing(
    private val root: File,
    private val version: String,
    private val configProvider: () -> JSONObject,
    private val saveGlobal: (JSONObject) -> Unit,
    private val uniqueName: (String, List<String>) -> String,
    private val onNotify: (String?, String, Long) -> Unit = { _, _, _ -> },
    private val content: ((String) -> ((String, JSONObject) -> Any))? = null,
) : AutoCloseable {
    private val serverLazy = lazy {
        MobileSyncControlServer(root, version, configProvider, { _, _, _ -> }, { null }, onNotify, { null }, content)
    }
    private val server get() = serverLazy.value

    fun configure(cfg: JSONObject) {
        if (cfg.optBoolean("enabled", false)) server.start(cfg.optInt("port", SyncCategory.port))
        else if (serverLazy.isInitialized()) server.stop()
    }

    fun checkingPeer(sharedId: String): String? =
        if (serverLazy.isInitialized()) server.checkingPeer(sharedId) else null

    fun discoveredAddresses(deviceId: String): List<String> =
        if (serverLazy.isInitialized()) server.addressesFor(deviceId) else emptyList()

    fun discoveredLastSeenAt(deviceId: String): Long =
        if (serverLazy.isInitialized()) server.lastSeenAt(deviceId) else 0L

    fun listening(): Boolean = serverLazy.isInitialized() && server.listening()

    fun discovering(): Boolean = serverLazy.isInitialized() && server.discovering()

    private fun localId(cfg: JSONObject): String =
        cfg.optString("pairingId", "").trim().ifBlank { cfg.optString("deviceId", "") }.trim().lowercase()

    fun discover(cfg: JSONObject): JSONArray {
        val id = localId(cfg)
        val name = cfg.optString("deviceName", "安卓设备")
        val port = cfg.optInt("port", SyncCategory.port)
        val unicast = LanSyncHelper.extractUnicastLanIps(cfg)
        return if (serverLazy.isInitialized() && server.discovering()) {
            server.sendDiscoveryProbe(id, name, port, unicast)
            Thread.sleep(900)
            server.sendDiscoveryProbe(id, name, port, unicast)
            Thread.sleep(900)
            server.recentDiscovered(id)
        } else {
            LanSyncHelper.discoverLan(id, name, port)
        }
    }

    private fun address(text: String): String {
        val value = text.trim().lowercase().removePrefix("http://").removePrefix("https://").trimEnd('/')
        require(Regex("[a-z0-9][a-z0-9.-]*(:[0-9]{1,5})?").matches(value)) { "请输入主机名或 IP 地址和可选端口。" }
        val port = value.substringAfter(':', SyncCategory.port.toString()).toInt()
        require(port in 1..65535) { "请输入 1 至 65535 的端口。" }
        return value.substringBefore(':') + ":" + port
    }

    private fun peerAddresses(peer: JSONObject): List<String> {
        val out = LinkedHashSet<String>()
        val single = peer.optString("address", "").trim()
        if (single.isNotEmpty()) runCatching { out.add(address(single)) }
        val arr = peer.optJSONArray("addresses")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val raw = arr.optString(i, "").trim()
                if (raw.isNotEmpty()) runCatching { out.add(address(raw)) }
            }
        }
        return out.toList()
    }

    private fun localAddressStrings(port: Int): JSONArray {
        val arr = JSONArray()
        val list = LanSyncHelper.localAddresses(port)
        for (i in 0 until list.length()) {
            val addr = list.getJSONObject(i).optString("address", "").trim()
            if (addr.isNotEmpty()) arr.put(addr)
        }
        return arr
    }

    private fun storePeer(peers: JSONArray, peer: JSONObject, index: Int = -1) {
        val desired = peer.getString("name")
        var entry = peer
        if (index < 0 || peers.getJSONObject(index).optString("name") != desired) {
            val existing = ArrayList<String>()
            for (i in 0 until peers.length()) {
                if (i != index) existing.add(peers.optJSONObject(i)?.optString("name").orEmpty())
            }
            val name = uniqueName(desired, existing)
            if (name != desired) entry = JSONObject(peer.toString()).put("name", name)
        }
        if (index < 0) peers.put(entry) else peers.put(index, entry)
    }

    fun status(cfg: JSONObject, view: JSONObject) {
        val peers = cfg.optJSONArray("peers") ?: JSONArray().also { cfg.put("peers", it) }
        val waiting = JSONArray()
        val now = System.currentTimeMillis()
        var mutated = false
        for ((id, item) in server.outgoing.entries.toList()) {
            val decision = item.optString("decision", "")
            val peerObj = item.optJSONObject("peer")
            if (decision == "rejected") {
                server.outgoing.remove(id, item)
                continue
            }
            if (item.optLong("until") <= now) {
                if (server.outgoing.remove(id, item)) {
                    server.recordNotice(id, peerObj?.optString("name", id) ?: id, "expired")
                }
                continue
            }
            if (decision == "accepted" && peerObj != null) {
                val candidateAddrs = peerAddresses(peerObj).toSet()
                val collides = (0 until peers.length()).any { idx ->
                    val existing = peers.optJSONObject(idx) ?: return@any false
                    existing.optString("deviceId", "").trim().lowercase() == id ||
                        peerAddresses(existing).any { it in candidateAddrs }
                }
                if (!collides) {
                    storePeer(peers, peerObj)
                    mutated = true
                }
                server.outgoing.remove(id, item)
                server.dismissPairRequest(id)
            } else if (peerObj != null) {
                waiting.put(
                    JSONObject(peerObj.toString())
                        .put("sentAt", item.optLong("sentAt", 0L))
                        .put("expiresAt", item.optLong("until", 0L)),
                )
            }
        }
        if (mutated) saveGlobal(cfg)
        val notices = JSONArray()
        for (notice in server.notices) notices.put(notice)
        view.put("requests", server.listPairRequests(peers))
            .put("outgoing", waiting)
            .put("notices", notices)
            .put("listening", server.listening())
            .put("discovering", server.discovering())
    }

    fun command(cfg: JSONObject, body: JSONObject) {
        val action = body.getString("action").trim().lowercase()
        val local = localId(cfg)
        val passphrase = cfg.optString("passphrase", "")
        val port = cfg.optInt("port", SyncCategory.port)
        val peers = cfg.optJSONArray("peers") ?: JSONArray().also { cfg.put("peers", it) }
        val now = System.currentTimeMillis()
        val id = body.optString("deviceId", "").trim().lowercase()
        val isUuid = { value: String -> runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false) }

        if (action == "remove") {
            require(isUuid(id)) { "请输入有效的对端设备标识。" }
            val next = JSONArray()
            for (i in 0 until peers.length()) {
                val item = peers.optJSONObject(i) ?: continue
                if (!item.optString("deviceId", "").trim().lowercase().equals(id, ignoreCase = true)) next.put(item)
            }
            cfg.put("peers", next)
            server.outgoing.remove(id)
            server.dismissPairRequest(id)
            runCatching { ShareInvites(root).removeDevice(local, id) }
            return
        }

        check(cfg.optBoolean("enabled", false)) { "请先启用同步。" }

        for ((oid, item) in server.outgoing.entries.toList()) {
            if (item.optLong("until") <= now) {
                if (server.outgoing.remove(oid, item)) {
                    server.recordNotice(oid, item.optJSONObject("peer")?.optString("name", oid) ?: oid, "expired")
                }
            }
        }

        val legacyIndex = if (action == "edit" && body.has("index") && !body.isNull("index")) body.optInt("index", -1) else -1
        require(isUuid(id) && id != local) { "请输入有效的对端设备标识，不能使用本机标识。" }

        if (action == "cancel") {
            val sent = server.outgoing.remove(id)
            if (sent != null) {
                val targetAddr = sent.optString("lastAddress", "")
                val reqId = sent.optString("requestId", "")
                if (targetAddr.isNotBlank() && reqId.isNotBlank()) {
                    runCatching {
                        val client = SyncClient(targetAddr, passphrase, version, local, SyncProtocol.ASCENDING)
                        client.requestPair(
                            JSONObject()
                                .put("name", cfg.optString("deviceName", "安卓设备"))
                                .put("port", port)
                                .put("addresses", JSONArray())
                                .put("requestId", reqId)
                                .put("decision", "cancelled"),
                        )
                    }
                }
            }
            return
        }

        val reqList = server.listPairRequests(peers)
        val incomingReq = (0 until reqList.length()).map { reqList.getJSONObject(it) }
            .firstOrNull { it.optString("deviceId", "").trim().lowercase() == id }

        if (action == "reject") {
            server.dismissPairRequest(id)
            if (incomingReq != null) {
                val reqId = incomingReq.optString("requestId", "")
                for (addr in peerAddresses(incomingReq)) {
                    val sent = runCatching {
                        val client = SyncClient(addr, passphrase, version, local, SyncProtocol.ASCENDING)
                        val msg = JSONObject()
                            .put("name", cfg.optString("deviceName", "安卓设备"))
                            .put("port", port)
                            .put("addresses", JSONArray())
                            .put("decision", "rejected")
                        if (reqId.isNotEmpty()) msg.put("requestId", reqId).put("proof", client.proof(reqId, local))
                        client.requestPair(msg)
                    }.isSuccess
                    if (sent) break
                }
            }
            return
        }

        val source = when (action) {
            "add", "edit" -> body
            "accept" -> incomingReq ?: error("设备请求已失效或已处理。")
            else -> error("无效的配对操作。")
        }

        val raw = source.optJSONArray("addresses") ?: JSONArray()
        val addresses = (0 until raw.length()).map { address(raw.getString(it)) }.distinct()
        require(addresses.size in 1..8) { "请输入 1 至 8 个有效设备地址。" }
        val name = source.optString("name", "").trim()
        require(name.length in 1..80) { "设备名长度应为 1 至 80 个字符。" }

        val peer = JSONObject()
            .put("deviceId", id)
            .put("name", name)
            .put("addresses", JSONArray(addresses))
            .put("paused", false)
            .put("shared", source.optBoolean("shared", false))

        var index = -1
        for (i in 0 until peers.length()) {
            val old = peers.optJSONObject(i) ?: continue
            val oldId = old.optString("deviceId", "").trim().lowercase()
            if (action == "edit" && (oldId == id || (oldId.isEmpty() && i == legacyIndex))) {
                index = i
                peer.put("paused", old.optBoolean("paused", false))
                continue
            }
            val oldAddrs = peerAddresses(old)
            require(oldId != id && oldAddrs.none { it in addresses }) { "该设备或地址已登记。" }
        }
        if (action == "edit") require(index >= 0) { "设备状态已经改变，请刷新。" }
        if (action == "add") {
            require(!server.outgoing.containsKey(id)) { "已向该设备发送配对请求，请等待对端同意或先取消。" }
            for ((_, pendingItem) in server.outgoing) {
                val pObj = pendingItem.optJSONObject("peer") ?: continue
                require(peerAddresses(pObj).none { it in addresses }) { "该地址已有待处理的配对请求。" }
            }
        }

        if (action == "edit") {
            val old = peers.getJSONObject(index)
            if (old.optString("deviceId").isNotBlank()) {
                if (peerAddresses(old) == addresses) {
                    for (key in listOf("verifiedAt", "lastAddress")) if (old.has(key)) peer.put(key, old.get(key))
                }
                storePeer(peers, peer, index)
                return
            }
        }

        var verifiedAddress: String? = null
        var failure = "连接失败，请检查对端地址和网络。"
        var saw401 = false
        for (addr in addresses) {
            val client = SyncClient(addr, passphrase, version, local, SyncProtocol.ASCENDING)
            try {
                client.verifyDesktop(id)
                if (verifiedAddress == null) verifiedAddress = addr
            } catch (mismatch: DeviceMismatch) {
                throw mismatch
            } catch (e: Exception) {
                val msg = e.message ?: failure
                if (msg.contains("HTTP 401")) saw401 = true
                failure = msg
            }
        }
        val primaryAddr = verifiedAddress ?: error(if (saw401) "口令不一致（401）。" else failure)
        peer.put("verifiedAt", System.currentTimeMillis()).put("lastAddress", primaryAddr)

        if (action == "edit") {
            storePeer(peers, peer, index)
            return
        }

        val client = SyncClient(primaryAddr, passphrase, version, local, SyncProtocol.ASCENDING)
        val localAddrs = localAddressStrings(port)

        if (action == "accept" || (action == "add" && incomingReq != null)) {
            val reqId = incomingReq?.optString("requestId", "").orEmpty()
            val msg = JSONObject()
                .put("name", cfg.optString("deviceName", "安卓设备"))
                .put("port", port)
                .put("addresses", localAddrs)
                .put("decision", "accepted")
            if (reqId.isNotEmpty()) msg.put("requestId", reqId).put("proof", client.proof(reqId, local))
            client.requestPair(msg)
            storePeer(peers, peer)
            server.outgoing.remove(id)
            server.dismissPairRequest(id)
            return
        }

        val requestId = UUID.randomUUID().toString()
        val sentAt = System.currentTimeMillis()
        val pending = JSONObject()
            .put("peer", peer)
            .put("local", local)
            .put("passphrase", passphrase)
            .put("requestId", requestId)
            .put("lastAddress", primaryAddr)
            .put("sentAt", sentAt)
            .put("until", sentAt + 120_000L)
        server.outgoing[id] = pending
        val reply = try {
            client.requestPair(
                JSONObject()
                    .put("name", cfg.optString("deviceName", "安卓设备"))
                    .put("port", port)
                    .put("addresses", localAddrs)
                    .put("requestId", requestId)
                    .put("decision", "request"),
            )
        } catch (e: Exception) {
            server.outgoing.remove(id, pending)
            val msg = e.message ?: "连接失败，请检查对端地址和网络。"
            error(if (msg.contains("HTTP 401")) "口令不一致（401）。" else msg)
        }
        val replyProof = reply.optString("proof", "")
        val proofOk = reply.optBoolean("accepted", false) &&
            reply.optString("requestId", "") == requestId &&
            replyProof.length == 64 &&
            MessageDigest.isEqual(client.proof(requestId, id).toByteArray(Charsets.UTF_8), replyProof.toByteArray(Charsets.UTF_8))
        if (proofOk) {
            storePeer(peers, peer)
            server.outgoing.remove(id, pending)
            server.dismissPairRequest(id)
        }
    }

    override fun close() {
        if (serverLazy.isInitialized()) server.close()
    }
}
