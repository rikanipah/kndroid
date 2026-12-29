package com.incremental.reading

import java.io.File
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.InetSocketAddress
import java.net.InetAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject

/** 仅在前台接收邀请期间提供身份核对和邀请回执。没有资料库读写接口。 */
internal class InvitationReceiver(
    private val root: File, private val client: SyncClient, private val local: String,
    port: Int, address: InetAddress? = null, private val current: () -> Boolean
) : AutoCloseable {
    private val server = ServerSocket().apply {
        soTimeout = 1000
        bind(InetSocketAddress(address, port), 4)
    }
    val localPort get() = server.localPort
    @Volatile private var socket: Socket? = null
    override fun close() {
        server.close()
        socket?.close()
    }

    fun await(): JSONObject? {
        val until = System.nanoTime() + 120_000_000_000L
        while (current() && !server.isClosed && System.nanoTime() < until) {
            val accepted = try { server.accept() } catch (_: java.net.SocketTimeoutException) { continue }
                catch (e: java.net.SocketException) { if (server.isClosed) return null else throw e }
            accepted.use { peer ->
                socket = peer
                if (!current() || server.isClosed) return null
                peer.soTimeout = 3000
                var earlyStatus: String? = null
                val result = try { handle(peer.getInputStream(), minOf(until, System.nanoTime() + 4_000_000_000L)) { earlyStatus = it } }
                    catch (_: Exception) { null }
                val body = if (earlyStatus != null) byteArrayOf() else (result?.first ?: "{}").toByteArray()
                val status = earlyStatus ?: if (result == null) "403 Forbidden" else "200 OK"
                val headers = "HTTP/1.1 $status\r\n${SyncCategory.responseHeader}X-Sync-Protocol: 2\r\nContent-Type: application/json\r\n" +
                    "Connection: close\r\nContent-Length: ${body.size}\r\n\r\n"
                runCatching { peer.getOutputStream().apply { write(headers.toByteArray()); write(body); flush() } }
                socket = null
                result?.second?.let { return it }
            }
        }
        return null
    }

    private fun handle(raw: InputStream, deadline: Long, respond: (String) -> Unit): Pair<String, JSONObject?>? {
        val input = raw.buffered()
        var quota = 8192
        fun line(): String {
            val s = StringBuilder()
            while (true) {
                check(--quota >= 0 && System.nanoTime() < deadline)
                val byte = input.read()
                if (byte == 13) {
                    check(input.read() == 10)
                    return s.toString()
                }
                check(byte in 32..126)
                s.append(byte.toChar())
            }
        }
        val path = when (line()) {
            "OPTIONS ${SyncCategory.PATH} HTTP/1.1" -> SyncCategory.PATH
            "POST /sync/health HTTP/1.1" -> "/sync/health"
            "POST /sync/share HTTP/1.1" -> "/sync/share"
            else -> error("未知请求")
        }
        val headers = mutableMapOf<String,String>()
        while (true) {
            val item = line()
            if (item.isEmpty()) break
            val key = item.substringBefore(':').lowercase()
            check(':' in item && key.matches(Regex("[a-z0-9-]+")) && headers.put(key, item.substringAfter(':').trim()) == null)
        }
        val method = if (path == SyncCategory.PATH) "OPTIONS" else "POST"
        SyncCategory.earlyStatus(headers, method, path)?.let { respond(it); return null }
        check("transfer-encoding" !in headers && "content-encoding" !in headers && headers["x-sync-protocol"] == "2")
        val length = headers.getValue("content-length").toInt()
        check(length in 1..4096)
        val data = ByteArray(length)
        var offset = 0
        while (offset < length) {
            check(System.nanoTime() < deadline)
            val n = input.read(data, offset, length-offset)
            check(n > 0)
            offset += n
        }
        val body = data.decodeToString(throwOnInvalidSequence = true)
        val stamp = headers.getValue("x-sync-time")
        val nonce = headers.getValue("x-sync-nonce")
        val now = System.currentTimeMillis()
        check(stamp.matches(Regex("[0-9]{1,16}")) && stamp.toLong() in (now-120000)..(now+120000))
        check(UUID.fromString(nonce).toString() == nonce)
        val expected = client.hmacV2("POST", path, body, stamp, nonce)
        check(MessageDigest.isEqual(expected.toByteArray(), headers.getValue("x-sync-token").toByteArray()))
        check(current() && !server.isClosed)
        remember(nonce, now)
        val message = JSONObject(body)
        if (path == "/sync/health") {
            val challenge = message.get("challenge") as String
            check(UUID.fromString(challenge).toString() == challenge)
            return JSONObject().put("deviceId", local).put("proof", client.proof(challenge, local)).toString() to null
        }
        check(message.length() == 6 && message.get("targetId") == local && message.get("status") in setOf("pending","revoked"))
        val desktop = message.get("deviceId") as String
        client.verifyDesktop(desktop)
        check(current() && !server.isClosed)
        val status = ShareInvites(root).receiveVerified(local, desktop, client.peer, message)
        val ack = JSONObject().put("inviteId", message.get("inviteId")).put("status", status)
        return ack.toString() to message
    }

    // 保留到签名有效期结束，跨进程重开也不重复接收同一请求。
    private fun remember(nonce: String, now: Long) {
        val dir = File(root, "share-nonces")
        check(!Files.isSymbolicLink(dir.toPath()) && (dir.isDirectory || dir.mkdir()))
        var active = 0
        for (file in checkNotNull(dir.listFiles())) {
            check(file.isFile && !Files.isSymbolicLink(file.toPath()) && file.name.matches(Regex("[0-9a-f-]{36}")))
            if (file.lastModified() < now - 240000L) check(file.delete()) else active++
        }
        val file = File(dir, nonce)
        check(active < 256 && file.createNewFile())
    }
}
