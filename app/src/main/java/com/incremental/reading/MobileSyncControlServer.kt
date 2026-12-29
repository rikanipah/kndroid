package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 移动端常驻同步控制监听服务：
 * 旧库仅处理控制请求；挂载库可注入内容通道，必须先验证签名、共享关系及活动会话。
 * 全局暂停时不提供内容同步。
 */
internal class MobileSyncControlServer(
    internal val root: File,
    internal val version: String,
    private val configProvider: () -> JSONObject,
    internal val onComplete: (String, String, Long) -> Unit = { _, _, _ -> },
    internal val restoreGenProvider: () -> String? = { null },
    internal val onNotify: (String?, String, Long) -> Unit = { _, _, _ -> },
    internal val pendingSummaryProvider: () -> Pair<Int, Int>? = { null },
    internal val mountedContent: ((String) -> ((String, JSONObject) -> Any))? = null,
) : AutoCloseable {

    private val running = AtomicBoolean(false)
    internal val incoming = ConcurrentHashMap<String, Pair<String, Long>>()
    fun checkingPeer(sharedId: String): String? = incoming[sharedId]?.takeIf {
        System.nanoTime() - it.second < 10_000_000_000L
    }?.first
    private val poolLazy = lazy {
        Executors.newFixedThreadPool(6) { r ->
            Thread(r, "kasaneri-sync-ctrl").apply { isDaemon = true }
        }
    }
    private val pool get() = poolLazy.value
    @Volatile private var server: ServerSocket? = null
    @Volatile private var boundPort: Int = -1

    // 仅内存保留，重启应用自动清空（对齐桌面端规则）
    internal val pendingPairRequests = ConcurrentHashMap<String, JSONObject>()
    private val seen = ConcurrentHashMap<String, Long>()
    val outgoing = ConcurrentHashMap<String, JSONObject>()
    val notices = CopyOnWriteArrayList<JSONObject>()
    val discoveredPeers = ConcurrentHashMap<String, JSONObject>()
    @Volatile private var udp: DatagramSocket? = null
    @Volatile private var lanScheduler: ScheduledExecutorService? = null
    private val discoveryDirty = AtomicBoolean(false)
    private val discoveryCacheFile = File(root, "lan-discovery-cache.json")

    internal fun markDiscoveryDirty() {
        discoveryDirty.set(true)
    }

    internal fun recordDiscoveredIp(deviceId: String, name: String, remoteIp: String, port: Int) {
        val id = deviceId.trim().lowercase()
        if (id.isEmpty() || !LanSyncHelper.isLanIpv4(remoteIp)) return
        val p = port.coerceIn(1024, 65535)
        val addr = "$remoteIp:$p"
        val existing = discoveredPeers[id]
        val merged = LinkedHashSet<String>()
        merged.add(addr)
        val prevArr = existing?.optJSONArray("addresses")
        if (prevArr != null) {
            for (i in 0 until prevArr.length()) {
                val a = prevArr.optString(i, "").trim()
                if (a.isNotBlank() && LanSyncHelper.isLanIpv4(a.substringBefore(':'))) merged.add(a)
            }
        }
        discoveredPeers[id] = JSONObject()
            .put("deviceId", id)
            .put("name", name.trim().ifEmpty { existing?.optString("name", "")?.ifBlank { id.take(8) } ?: id.take(8) })
            .put("port", p)
            .put("addresses", JSONArray(merged.take(8)))
            .put("at", System.currentTimeMillis())
        discoveryDirty.set(true)
    }

    fun addressesFor(deviceId: String): List<String> {
        val id = deviceId.trim().lowercase()
        val item = discoveredPeers[id] ?: return emptyList()
        if (System.currentTimeMillis() - item.optLong("at", 0L) > LanSyncHelper.CACHE_RETENTION_MS) {
            discoveredPeers.remove(id, item)
            return emptyList()
        }
        val arr = item.optJSONArray("addresses") ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val a = arr.optString(i, "").trim()
            if (a.isNotEmpty()) out.add(a)
        }
        return out
    }

    fun lastSeenAt(deviceId: String): Long = discoveredPeers[deviceId.trim().lowercase()]?.optLong("at", 0L) ?: 0L

    private fun sendCurrentAnnounce(probe: Boolean) {
        val sock = udp ?: return
        if (sock.isClosed || !running.get()) return
        val cfg = runCatching { configProvider() }.getOrNull() ?: return
        if (!cfg.optBoolean("enabled", false)) return
        val id = runCatching { cfg.pairingId() }.getOrNull().orEmpty()
            .ifBlank { cfg.optString("deviceId", "") }.trim().lowercase()
        if (id.isEmpty()) return
        val name = cfg.optString("deviceName", "安卓设备")
        val port = cfg.optInt("port", SyncCategory.port).coerceIn(1024, 65535)
        LanSyncHelper.sendAnnounceOn(sock, id, name, port, probe, LanSyncHelper.extractUnicastLanIps(cfg))
    }

    internal fun serverDecision(id: String, sent: JSONObject, decision: String) {
        outgoing.replace(id, sent, JSONObject(sent.toString()).put("decision", decision))
    }

    fun recordNotice(deviceId: String, name: String, kind: String) {
        notices.add(
            0,
            JSONObject()
                .put("deviceId", deviceId)
                .put("name", name)
                .put("kind", kind)
                .put("at", System.currentTimeMillis()),
        )
        while (notices.size > 16) notices.removeAt(notices.size - 1)
    }

    fun listening() = server?.isClosed == false
    fun discovering() = udp?.isClosed == false

    fun sendDiscoveryProbe(deviceId: String, deviceName: String, port: Int, unicastTargets: Set<String> = emptySet()) {
        val sock = udp
        if (sock != null && !sock.isClosed) {
            LanSyncHelper.sendProbeOn(sock, deviceId, deviceName, port, unicastTargets)
        }
    }

    fun recentDiscovered(localId: String, ttlMs: Long = 90_000L): JSONArray {
        val now = System.currentTimeMillis()
        val out = JSONArray()
        val list = discoveredPeers.entries
            .filter { now - it.value.optLong("at", 0L) <= ttlMs && it.key != localId.lowercase() }
            .sortedByDescending { it.value.optLong("at", 0L) }
        for ((_, item) in list) {
            out.put(
                JSONObject()
                    .put("deviceId", item.optString("deviceId"))
                    .put("name", item.optString("name"))
                    .put("port", item.optInt("port", SyncCategory.port))
                    .put("addresses", item.optJSONArray("addresses") ?: JSONArray()),
            )
        }
        return out
    }

    @Synchronized fun start(port: Int, loopbackOnly: Boolean = false) {
        val targetPort = port.coerceIn(1024, 65535)
        if (running.get() && boundPort == targetPort && server?.isClosed == false) return
        stop()
        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(if (loopbackOnly) InetSocketAddress("127.0.0.1", targetPort) else InetSocketAddress(targetPort), 16)
            }
        } catch (e: Exception) {
            throw IllegalStateException("端口 $targetPort 已被占用或无法监听，请更换监听端口。", e)
        }
        server = socket
        boundPort = targetPort
        running.set(true)
        pool.execute { acceptLoop(socket) }
        if (loopbackOnly) return
        runCatching {
            LanSyncHelper.loadDiscoveryCache(discoveryCacheFile, discoveredPeers)
            val listener = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(SyncCategory.discoveryPort))
            }
            udp = listener
            pool.execute { LanSyncHelper.respond(listener, configProvider, discoveredPeers, ::markDiscoveryDirty) }
            val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "kasaneri-lan-announce").apply { isDaemon = true }
            }
            lanScheduler = scheduler
            scheduler.execute { sendCurrentAnnounce(probe = true) }
            scheduler.schedule({ sendCurrentAnnounce(probe = true) }, 1_200L, TimeUnit.MILLISECONDS)
            scheduler.scheduleWithFixedDelay({
                sendCurrentAnnounce(probe = false)
                if (discoveryDirty.compareAndSet(true, false)) {
                    LanSyncHelper.saveDiscoveryCache(discoveryCacheFile, discoveredPeers)
                }
            }, LanSyncHelper.ANNOUNCE_INTERVAL_MS, LanSyncHelper.ANNOUNCE_INTERVAL_MS, TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized fun stop() {
        incoming.clear()
        running.set(false)
        runCatching { lanScheduler?.shutdownNow() }
        lanScheduler = null
        if (discoveryDirty.getAndSet(false)) {
            LanSyncHelper.saveDiscoveryCache(discoveryCacheFile, discoveredPeers)
        }
        runCatching { udp?.close() }
        udp = null
        runCatching { server?.close() }
        server = null
        boundPort = -1
        pendingPairRequests.clear()
        outgoing.clear()
    }

    override fun close() {
        stop()
        if (poolLazy.isInitialized()) pool.shutdownNow()
    }

    fun listPairRequests(existingPeers: JSONArray): JSONArray {
        val existingIds = HashSet<String>()
        val existingAddrs = HashSet<String>()
        for (i in 0 until existingPeers.length()) {
            val p = existingPeers.optJSONObject(i) ?: continue
            val pid = p.optString("deviceId", "").trim().lowercase()
            if (pid.isNotEmpty()) existingIds.add(pid)
            val addr = p.optString("address", "").trim().lowercase()
            if (addr.isNotEmpty()) existingAddrs.add(addr)
            val arr = p.optJSONArray("addresses")
            if (arr != null) {
                for (j in 0 until arr.length()) {
                    val a = arr.optString(j, "").trim().lowercase()
                    if (a.isNotEmpty()) existingAddrs.add(a)
                }
            }
        }
        val out = JSONArray()
        val entries = pendingPairRequests.entries.sortedByDescending { it.value.optLong("receivedAt", 0L) }
        for ((id, req) in entries) {
            if (id in existingIds) {
                pendingPairRequests.remove(id)
                continue
            }
            val addrs = req.optJSONArray("addresses")
            var addrHit = false
            if (addrs != null) {
                for (j in 0 until addrs.length()) {
                    if (addrs.optString(j, "").trim().lowercase() in existingAddrs) {
                        addrHit = true
                        break
                    }
                }
            }
            if (addrHit) {
                pendingPairRequests.remove(id)
                continue
            }
            out.put(req)
        }
        return out
    }

    fun dismissPairRequest(deviceId: String) {
        val key = deviceId.trim().lowercase()
        if (key.isNotEmpty()) pendingPairRequests.remove(key)
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            val peer = try {
                ss.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                break
            }
            if ((pool as java.util.concurrent.ThreadPoolExecutor).queue.size >= 12) peer.close()
            else pool.execute { handleClient(peer) }
        }
        runCatching { ss.close() }
    }

    private fun handleClient(peer: Socket) {
        peer.use { sock ->
            sock.soTimeout = 5000
            val remoteIp = sock.inetAddress?.hostAddress?.removePrefix("::ffff:") ?: ""
            val (status, body) = try {
                handleRequest(sock.getInputStream(), remoteIp)
            } catch (e: HttpStatusError) {
                e.status to JSONObject().put("error", e.message ?: "error").toString()
            } catch (_: Exception) {
                "400 Bad Request" to "{}"
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            val headers = "HTTP/1.1 $status\r\n" + SyncCategory.responseHeader +
                "X-Sync-Protocol: 2\r\n" +
                "Content-Type: application/json\r\n" +
                "Connection: close\r\n" +
                "Content-Length: ${bytes.size}\r\n\r\n"
            runCatching {
                sock.getOutputStream().apply {
                    write(headers.toByteArray(Charsets.US_ASCII))
                    write(bytes)
                    flush()
                }
            }
        }
    }

    internal class HttpStatusError(val status: String, message: String) : Exception(message)

    internal fun isUuid(value: String): Boolean =
        Regex("^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$").matches(value)

    private fun handleRequest(raw: InputStream, remoteIp: String): Pair<String, String> {
        val input = raw.buffered()
        var quota = 16384
        fun readLine(): String {
            val sb = StringBuilder()
            while (true) {
                if (--quota < 0) throw HttpStatusError("400 Bad Request", "Header too large")
                val b = input.read()
                if (b < 0) throw HttpStatusError("400 Bad Request", "EOF")
                if (b == 13) {
                    if (input.read() != 10) throw HttpStatusError("400 Bad Request", "Bad CRLF")
                    return sb.toString()
                }
                sb.append(b.toChar())
            }
        }
        val reqLine = readLine()
        val parts = reqLine.split(' ')
        if (parts.size < 2) throw HttpStatusError("400 Bad Request", "Malformed request line")
        val method = parts[0]
        val path = parts[1].substringBefore('?')
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine()
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx <= 0) throw HttpStatusError("400 Bad Request", "Bad header")
            val key = line.substring(0, idx).trim().lowercase()
            if (key == SyncCategory.HEADER && key in headers) return "421 Misdirected Request" to ""
            headers[key] = line.substring(idx + 1).trim()
        }
        SyncCategory.earlyStatus(headers, method, path)?.let { return it to "" }
        val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
        val maxBody = if (path == "/sync/content/points/push") 1280 * 1024 + 32768 else 65536
        if (contentLen < 0 || contentLen > maxBody) throw HttpStatusError("413 Payload Too Large", "Body too large")
        val data = ByteArray(contentLen)
        var off = 0
        while (off < contentLen) {
            val n = input.read(data, off, contentLen - off)
            if (n <= 0) throw HttpStatusError("400 Bad Request", "Truncated body")
            off += n
        }
        val bodyText = data.toString(Charsets.UTF_8)

        val cfg = configProvider()
        if (!cfg.optBoolean("enabled")) throw HttpStatusError("403 Forbidden", "Disabled")
        val localId = runCatching { cfg.pairingId() }.getOrNull().orEmpty()
            .ifBlank { cfg.optString("deviceId", "") }.trim().lowercase()
        val passphrase = cfg.optString("passphrase", "")

        val contentPath = mountedContent != null && MountedContentRoutes.handles(path)
        if (method != "POST" || !contentPath && path !in setOf("/sync/health", "/sync/pair-request", "/sync/share", "/sync/ping", "/sync/notify", "/sync/ids", "/sync/complete", "/sync/restore/block")) {
            throw HttpStatusError("404 Not Found", "Unknown endpoint")
        }

        // 所有控制面请求必须通过 HMAC v2 签名校验（对齐桌面 server.ts，禁止未签名 GET/POST 探测）
        if (headers["x-sync-protocol"] != "2") throw HttpStatusError("403 Forbidden", "Protocol mismatch")
        val stamp = headers["x-sync-time"] ?: throw HttpStatusError("403 Forbidden", "Missing time")
        val nonce = headers["x-sync-nonce"] ?: throw HttpStatusError("403 Forbidden", "Missing nonce")
        val token = headers["x-sync-token"] ?: throw HttpStatusError("403 Forbidden", "Missing token")
        val now = System.currentTimeMillis()
        val stampMs = stamp.toLongOrNull() ?: throw HttpStatusError("403 Forbidden", "Bad time")
        if (stampMs !in (now - 120_000L)..(now + 120_000L)) throw HttpStatusError("403 Forbidden", "Stale time")

        val signer = SyncClient(
            peer = "127.0.0.1:${boundPort.coerceAtLeast(SyncCategory.port)}",
            passphrase = passphrase,
            version = version,
            deviceId = localId,
            scale = SyncProtocol.ASCENDING,
        )
        val expected = signer.hmacV2("POST", path, bodyText, stamp, nonce)
        if (!MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))) {
            throw HttpStatusError("401 Unauthorized", "Invalid sync token")
        }

        seen.entries.removeIf { it.value < now }
        if (nonce.isBlank() || seen.size >= 4096 || seen.putIfAbsent(nonce, stampMs + 120000L) != null) {
            throw HttpStatusError("403 Forbidden", "Invalid nonce")
        }
        val payload = if (bodyText.isBlank()) JSONObject() else JSONObject(bodyText)

        return when (path) {
            "/sync/health" -> handleHealth(cfg, localId, signer, payload)
            "/sync/pair-request" -> handlePairRequest(cfg, localId, passphrase, signer, payload, remoteIp, now)
            "/sync/notify" -> handleNotify(cfg, localId, payload, remoteIp, now)
            "/sync/ping", "/sync/ids", "/sync/complete" -> handleShareSyncRoute(path, cfg, localId, payload, contentLen, now)
            "/sync/restore/block" -> handleRestoreBlock(cfg, payload)
            "/sync/share" -> handleShareInvite(cfg, localId, payload, remoteIp)
            else -> if (contentPath) handleShareSyncRoute(path, cfg, localId, payload, contentLen, now)
                else throw HttpStatusError("404 Not Found", "Unknown endpoint")
        }
    }
}
