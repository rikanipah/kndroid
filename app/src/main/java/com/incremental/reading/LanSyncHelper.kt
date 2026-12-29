package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** 对齐桌面端 LAN_DISCOVERY_PORT 的局域网设备发现、定时播报、持久化缓存与并发探测。 */
internal object LanSyncHelper {
    private val DISCOVERY_PORT = SyncCategory.discoveryPort
    private const val APP_TAG = "kasaneri"
    const val ANNOUNCE_INTERVAL_MS = 10_000L
    const val ANNOUNCE_TTL_MS = 90_000L
    const val CACHE_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L
    @Volatile private var cachedLocalPort: Int = -1
    @Volatile private var cachedLocalAt: Long = 0L
    @Volatile private var cachedLocalJson: String = "[]"

    fun invalidateLocalAddresses() {
        cachedLocalAt = 0L
    }

    private fun isIgnoredInterface(name: String): Boolean {
        val low = name.lowercase()
        return low.startsWith("dummy") || low.startsWith("rmnet") || low.startsWith("v4-rmnet") ||
            low.startsWith("ccmni") || low.contains("clash") || low.contains("mihomo") || low.startsWith("veth")
    }
    private fun isVpnInterface(name: String): Boolean {
        val low = name.lowercase()
        return low.startsWith("tun") || low.startsWith("utun") || low.startsWith("wg") || low.contains("vpn")
    }
    internal fun isLanIpv4(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4 || p.any { it !in 0..255 }) return false
        val a = p[0]; val b = p[1]
        if (a == 127 || a == 0 || (a == 169 && b == 254) || (a == 198 && (b == 18 || b == 19)) || (a == 100 && b in 64..127)) return false
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }
    private fun isVpnIpv4(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        return p.size == 4 && p.all { it in 0..255 } && ((p[0] == 100 && p[1] in 64..127) || isLanIpv4(ip))
    }

    fun localAddresses(port: Int, forceRefresh: Boolean = false): JSONArray {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedLocalPort == port && now - cachedLocalAt < 5_000L) {
            return JSONArray(cachedLocalJson)
        }
        val out = JSONArray()
        val seen = LinkedHashSet<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name ?: ""
                if (isIgnoredInterface(name)) continue
                val low = name.lowercase()
                val vpn = isVpnInterface(name)
                val label = when {
                    vpn -> "VPN"
                    low.startsWith("rndis") || low.startsWith("usb") -> "USB 共享网络"
                    low.startsWith("wlan") || low.startsWith("wifi") || low.startsWith("swlan") -> "WLAN"
                    low.startsWith("eth") -> "以太网"
                    else -> "局域网"
                }
                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address as? Inet4Address ?: continue
                    val ip = addr.hostAddress ?: continue
                    if (addr.isLoopbackAddress) continue
                    if (if (vpn) !isVpnIpv4(ip) else !isLanIpv4(ip)) continue
                    val key = "$ip:$port"
                    if (!seen.add(key)) continue
                    out.put(JSONObject().put("label", label).put("address", key))
                }
            }
        }
        cachedLocalPort = port
        cachedLocalJson = out.toString()
        cachedLocalAt = now
        return out
    }

    fun localLanIps(): JSONArray {
        val out = JSONArray()
        val seen = LinkedHashSet<String>()
        val list = localAddresses(SyncCategory.port)
        for (i in 0 until list.length()) {
            val ip = list.getJSONObject(i).optString("address").substringBefore(':')
            if (ip.isNotBlank() && isLanIpv4(ip) && seen.add(ip)) out.put(ip)
        }
        return out
    }

    private fun broadcastTargets(): Set<String> {
        val targets = LinkedHashSet<String>()
        targets.add("255.255.255.255")
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val ifName = nif.name ?: ""
                if (isIgnoredInterface(ifName) || isVpnInterface(ifName)) continue
                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address as? Inet4Address ?: continue
                    val localIp = addr.hostAddress ?: continue
                    if (!isLanIpv4(localIp)) continue
                    val b = ia.broadcast as? Inet4Address ?: continue
                    val ip = b.hostAddress ?: continue
                    if (ip.isNotBlank() && !ip.startsWith("127.")) targets.add(ip)
                }
            }
        }
        return targets
    }

    fun extractUnicastLanIps(cfg: JSONObject): Set<String> {
        val out = LinkedHashSet<String>()
        val peers = cfg.optJSONArray("peers") ?: return out
        fun addAddr(raw: String) {
            val ip = raw.trim().removePrefix("http://").removePrefix("https://").substringBefore(':').trim()
            if (ip.isNotEmpty() && isLanIpv4(ip)) out.add(ip)
        }
        for (i in 0 until peers.length()) {
            val p = peers.optJSONObject(i) ?: continue
            addAddr(p.optString("address", ""))
            addAddr(p.optString("lastAddress", ""))
            val arr = p.optJSONArray("addresses")
            if (arr != null) for (j in 0 until arr.length()) addAddr(arr.optString(j, ""))
        }
        return out
    }

    fun sendAnnounceOn(
        socket: DatagramSocket,
        deviceId: String,
        deviceName: String,
        port: Int,
        probe: Boolean = false,
        unicastTargets: Set<String> = emptySet(),
    ) {
        if (deviceId.isBlank()) return
        val payload = JSONObject().apply {
            put("app", APP_TAG).put("appCategory", SyncCategory.name)
            put("v", 1)
            put("deviceId", deviceId)
            put("name", deviceName)
            put("port", port)
            put("addresses", localLanIps())
            if (probe) put("probe", true)
        }.toString().toByteArray(Charsets.UTF_8)
        val targets = LinkedHashSet<String>(broadcastTargets())
        for (ip in unicastTargets) if (isLanIpv4(ip)) targets.add(ip)
        for (ip in targets) {
            runCatching {
                socket.send(DatagramPacket(payload, payload.size, InetAddress.getByName(ip), DISCOVERY_PORT))
            }
        }
    }

    fun sendProbeOn(
        socket: DatagramSocket,
        deviceId: String,
        deviceName: String,
        port: Int,
        unicastTargets: Set<String> = emptySet(),
    ) = sendAnnounceOn(socket, deviceId, deviceName, port, probe = true, unicastTargets = unicastTargets)

    fun loadDiscoveryCache(file: File, store: ConcurrentHashMap<String, JSONObject>, now: Long = System.currentTimeMillis()) {
        if (!file.isFile) return
        runCatching {
            val parsed = JSONObject(file.readText(Charsets.UTF_8))
            for (rawId in parsed.keys()) {
                val id = (rawId as String).trim().lowercase()
                val item = parsed.optJSONObject(rawId) ?: continue
                if (item.optString("appCategory") != SyncCategory.name) continue
                val at = item.optLong("at", 0L)
                if (id.isEmpty() || at <= 0L || now - at > CACHE_RETENTION_MS) continue
                val port = item.optInt("port", SyncCategory.port).coerceIn(1, 65535)
                val rawAddrs = item.optJSONArray("addresses") ?: continue
                val valid = JSONArray()
                for (i in 0 until rawAddrs.length()) {
                    val a = rawAddrs.optString(i, "").trim()
                    val ip = a.substringBefore(':')
                    if (a.isNotBlank() && isLanIpv4(ip)) valid.put(if (a.contains(':')) a else "$a:$port")
                }
                if (valid.length() == 0) continue
                store[id] = JSONObject()
                    .put("deviceId", id)
                    .put("name", item.optString("name", "").trim().ifEmpty { id.take(8) })
                    .put("port", port)
                    .put("addresses", valid)
                    .put("at", at)
            }
        }
    }

    fun saveDiscoveryCache(file: File, store: ConcurrentHashMap<String, JSONObject>, now: Long = System.currentTimeMillis()) {
        runCatching {
            val out = JSONObject()
            for ((id, item) in store.entries) {
                val at = item.optLong("at", 0L)
                if (now - at > CACHE_RETENTION_MS) {
                    store.remove(id, item)
                    continue
                }
                out.put(
                    id,
                    JSONObject()
                        .put("appCategory", SyncCategory.name)
                        .put("name", item.optString("name", ""))
                        .put("port", item.optInt("port", SyncCategory.port))
                        .put("addresses", item.optJSONArray("addresses") ?: JSONArray())
                        .put("at", at),
                )
            }
            val parent = file.parentFile ?: return@runCatching
            val tmp = File.createTempFile("lan-cache-", ".tmp", parent)
            try {
                FileOutputStream(tmp).use { it.write(out.toString().toByteArray(Charsets.UTF_8)) }
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
        }
    }

    private fun recordPacket(
        obj: JSONObject,
        remoteIp: String,
        localId: String,
        store: MutableMap<String, JSONObject>,
    ) {
        val peerId = obj.optString("deviceId", "").trim().lowercase()
        if (peerId.isEmpty() || peerId == localId.lowercase()) return
        val peerPort = obj.optInt("port", SyncCategory.port).coerceIn(1024, 65535)
        val peerName = obj.optString("name", "").trim().ifEmpty { peerId.take(8) }
        val addrs = LinkedHashSet<String>()
        if (remoteIp.isNotBlank() && isLanIpv4(remoteIp)) addrs.add("$remoteIp:$peerPort")
        val arr = obj.optJSONArray("addresses")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val raw = arr.optString(i, "").trim()
                val ipPart = raw.substringBefore(':')
                if (raw.isNotBlank() && isLanIpv4(ipPart)) {
                    addrs.add(if (raw.contains(':')) raw else "$raw:$peerPort")
                }
            }
        }
        if (addrs.isEmpty()) return
        store[peerId] = JSONObject().apply {
            put("deviceId", peerId)
            put("name", peerName)
            put("port", peerPort)
            put("addresses", JSONArray(addrs.toList()))
            put("at", System.currentTimeMillis())
        }
    }

    fun respond(
        socket: DatagramSocket,
        config: () -> JSONObject,
        discovered: ConcurrentHashMap<String, JSONObject>? = null,
        onPeerSeen: (() -> Unit)? = null,
    ) {
        val buffer = ByteArray(4096)
        var last = 0L
        while (!socket.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
                val request = JSONObject(String(buffer, 0, packet.length, Charsets.UTF_8))
                if (request.optString("appCategory") != SyncCategory.name || request.optString("app") != APP_TAG || request.optInt("v") != 1) continue
                val remoteIp = packet.address?.hostAddress?.removePrefix("::ffff:") ?: ""
                if (!isLanIpv4(remoteIp)) continue
                val cfg = config()
                if (!cfg.optBoolean("enabled")) continue
                val localId = runCatching { cfg.pairingId() }.getOrNull().orEmpty()
                    .ifBlank { cfg.optString("deviceId", "") }.trim().lowercase()
                if (request.optString("deviceId", "").trim().lowercase() == localId) continue
                if (discovered != null) {
                    recordPacket(request, remoteIp, localId, discovered)
                    onPeerSeen?.invoke()
                }
                if (!request.optBoolean("probe")) continue
                val now = System.currentTimeMillis()
                if (now - last < 200) continue
                last = now
                val bytes = JSONObject()
                    .put("app", APP_TAG).put("appCategory", SyncCategory.name)
                    .put("v", 1)
                    .put("deviceId", localId)
                    .put("name", cfg.optString("deviceName", "安卓设备"))
                    .put("port", cfg.optInt("port", SyncCategory.port))
                    .put("addresses", localLanIps())
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                runCatching { socket.send(DatagramPacket(bytes, bytes.size, packet.address, DISCOVERY_PORT)) }
                if (packet.port != DISCOVERY_PORT && packet.port in 1..65535) {
                    runCatching { socket.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port)) }
                }
            } catch (_: Exception) {
                if (socket.isClosed) break
            }
        }
    }

    fun discoverLan(deviceId: String, deviceName: String, port: Int, timeoutMs: Int = 2200): JSONArray {
        val found = LinkedHashMap<String, JSONObject>()
        var socket: DatagramSocket? = null
        try {
            socket = runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
            }.getOrElse {
                DatagramSocket().apply { broadcast = true }
            }
            socket.soTimeout = 350
            sendProbeOn(socket, deviceId, deviceName, port)

            val deadline = System.currentTimeMillis() + timeoutMs
            var secondProbeSent = false
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < deadline) {
                if (!secondProbeSent && deadline - System.currentTimeMillis() < timeoutMs / 2) {
                    secondProbeSent = true
                    sendProbeOn(socket, deviceId, deviceName, port)
                }
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    socket.receive(pkt)
                    val text = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    val obj = runCatching { JSONObject(text) }.getOrNull() ?: continue
                    if (obj.optString("appCategory") != SyncCategory.name || obj.optString("app") != APP_TAG || obj.optInt("v", 0) != 1) continue
                    val remoteIp = pkt.address?.hostAddress?.removePrefix("::ffff:") ?: ""
                    recordPacket(obj, remoteIp, deviceId, found)
                } catch (_: SocketTimeoutException) {
                    // continue until deadline
                } catch (_: Exception) {
                    break
                }
            }
        } catch (_: Exception) {
            // 局域网受限时返回已收集到的结果
        } finally {
            runCatching { socket?.close() }
        }
        return JSONArray().apply { found.values.forEach { put(it) } }
    }

    fun probePeers(cfg: JSONObject, version: String): JSONArray {
        val peers = cfg.optJSONArray("peers") ?: JSONArray()
        val passphrase = cfg.optString("passphrase", "")
        val localId = runCatching { cfg.pairingId() }.getOrNull().orEmpty()
            .ifBlank { cfg.optString("deviceId", "") }.trim().lowercase()
        val enabled = cfg.optBoolean("enabled", false)
        val count = peers.length()
        if (count == 0) return JSONArray()

        // 并行探测各对端及其候选地址，避免离线/旧 IP 串行阻塞 4.5s * N
        val pool = Executors.newFixedThreadPool(minOf(8, maxOf(2, count * 2))) { r ->
            Thread(r, "kasaneri-peer-probe").apply { isDaemon = true }
        }
        try {
            val tasks = ArrayList<Future<JSONObject>>(count)
            for (i in 0 until count) {
                val peer = peers.optJSONObject(i) ?: continue
                tasks.add(pool.submit<JSONObject> {
                    val name = peer.optString("name", "")
                    val paused = peer.optBoolean("paused", false)
                    val expectedId = peer.optString("deviceId", "").trim().lowercase().ifBlank { null }
                    val addrs = LinkedHashSet<String>()
                    val single = peer.optString("address", "").trim()
                    if (single.isNotEmpty()) addrs.add(single)
                    val arr = peer.optJSONArray("addresses")
                    if (arr != null) {
                        for (j in 0 until arr.length()) {
                            val a = arr.optString(j, "").trim()
                            if (a.isNotEmpty()) addrs.add(a)
                        }
                    }
                    val item = JSONObject().apply {
                        put("index", i)
                        put("name", name)
                        put("paused", paused)
                        put("online", false)
                    }
                    if (paused || !enabled || addrs.isEmpty()) return@submit item

                    data class ProbeOutcome(
                        val addr: String,
                        val ok: Boolean,
                        val latencyMs: Long = 0L,
                        val remoteDeviceId: String = "",
                        val remoteName: String = "",
                        val pendingSend: Int? = null,
                        val pendingApply: Int? = null,
                        val mismatch: String? = null,
                        val error: String = "",
                    )

                    fun probeOne(rawAddr: String): ProbeOutcome {
                        val t0 = System.currentTimeMillis()
                        return try {
                            val client = SyncClient(rawAddr, passphrase, version, localId, SyncProtocol.ASCENDING, connectTimeoutMs = 2000, readTimeoutMs = 3500)
                            val info = client.probeHealth(expectedId)
                            val pSend = if (info.has("pendingSend") && !info.isNull("pendingSend")) info.optInt("pendingSend", -1).takeIf { it >= 0 } else null
                            val pApply = if (info.has("pendingApply") && !info.isNull("pendingApply")) info.optInt("pendingApply", -1).takeIf { it >= 0 } else null
                            ProbeOutcome(
                                addr = rawAddr,
                                ok = true,
                                latencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1),
                                remoteDeviceId = info.optString("deviceId", ""),
                                remoteName = info.optString("deviceName", ""),
                                pendingSend = pSend,
                                pendingApply = pApply,
                            )
                        } catch (mismatch: DeviceMismatch) {
                            ProbeOutcome(addr = rawAddr, ok = false, mismatch = mismatch.message ?: "设备标识不匹配")
                        } catch (e: Exception) {
                            val msg = e.message ?: "无法连接"
                            ProbeOutcome(addr = rawAddr, ok = false, error = if (msg.contains("HTTP 401")) "口令不一致（401）" else msg)
                        }
                    }

                    val addrList = addrs.toList()
                    val outcomes = if (addrList.size == 1) {
                        listOf(probeOne(addrList[0]))
                    } else {
                        val addrFutures = addrList.map { rawAddr -> pool.submit<ProbeOutcome> { probeOne(rawAddr) } }
                        addrFutures.map { f ->
                            runCatching { f.get() }.getOrElse { ProbeOutcome("", false, error = it.message ?: "无法连接") }
                        }
                    }

                    val probeArr = JSONArray()
                    for (o in outcomes) {
                        probeArr.put(
                            JSONObject().apply {
                                put("address", o.addr)
                                put("ok", o.ok)
                                if (o.ok) {
                                    put("latencyMs", o.latencyMs)
                                    put("message", "连接正常 · ${o.latencyMs} ms")
                                } else {
                                    put("message", o.mismatch ?: o.error.ifBlank { "未连接" })
                                }
                            },
                        )
                    }
                    item.put("probes", probeArr)
                    val mismatch = outcomes.firstOrNull { it.mismatch != null }
                    val winner = if (mismatch == null) outcomes.filter { it.ok }.minByOrNull { it.latencyMs } else null
                    if (winner != null) {
                        item.put("online", true)
                        item.put("latencyMs", winner.latencyMs)
                        item.put("activeAddress", winner.addr)
                        if (winner.remoteDeviceId.isNotBlank()) item.put("remoteDeviceId", winner.remoteDeviceId)
                        if (winner.remoteName.isNotBlank()) item.put("remoteName", winner.remoteName)
                        if (winner.pendingSend != null && winner.pendingApply != null) {
                            item.put("pendingSend", winner.pendingSend)
                            item.put("pendingApply", winner.pendingApply)
                        }
                    } else {
                        val err = mismatch?.mismatch ?: outcomes.firstOrNull { it.error.isNotBlank() }?.error ?: ""
                        if (err.isNotBlank()) item.put("error", err)
                    }
                    item
                })
            }
            val results = JSONArray()
            for (task in tasks) {
                runCatching { results.put(task.get()) }
            }
            return results
        } finally {
            pool.shutdownNow()
        }
    }
}
