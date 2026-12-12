package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 与桌面端 src/sync/request-auth.ts & server.ts 完全一致的 v2 签名同步客户端。
 * 支持局域网 + Tailscale 多地址，自动完成时钟校验、ops/memory_events 交换与内容版本拉取。
 */
class SyncClient(val peer: String, passphrase: String) {
    private val base: String = if (peer.startsWith("http")) peer.trimEnd('/') else "http://${peer.trimEnd('/')}"
    private val keyV2: ByteArray = MessageDigest.getInstance("SHA-256").digest("ir-sync-v2:$passphrase".toByteArray(Charsets.UTF_8))

    private fun hmacV2(method: String, path: String, body: String, timestamp: String, nonce: String): String {
        val payload = JSONArray().put(method).put(path).put(body).put(timestamp).put(nonce).toString()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyV2, "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun post(path: String, body: JSONObject): JSONObject {
        val text = body.toString()
        val timestamp = System.currentTimeMillis().toString()
        val nonce = UUID.randomUUID().toString()
        val connection = URL(base + path).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 4500
        connection.readTimeout = 15000
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("x-sync-protocol", "2")
        connection.setRequestProperty("x-sync-time", timestamp)
        connection.setRequestProperty("x-sync-nonce", nonce)
        connection.setRequestProperty("x-sync-token", hmacV2("POST", path, text, timestamp, nonce))
        connection.doOutput = true
        connection.outputStream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        val stream = if (code < 400) connection.inputStream else connection.errorStream
        val responseText = stream?.bufferedReader()?.readText() ?: ""
        connection.disconnect()
        if (code != 200) throw Exception("$path → HTTP $code")
        return if (responseText.isNotBlank()) JSONObject(responseText) else JSONObject()
    }

    fun ping(): JSONObject = post("/sync/ping", JSONObject())

    fun assertClockAligned(toleranceMs: Long = 120_000L) {
        val peerNow = ping().optLong("now", 0L)
        if (peerNow <= 0L) return
        val skew = peerNow - System.currentTimeMillis()
        if (kotlin.math.abs(skew) > toleranceMs) {
            throw IllegalStateException("时钟相差 ${skew / 1000} 秒，请先校准设备时间。")
        }
    }

    fun ids(): Set<String> {
        val array = post("/sync/ids", JSONObject()).optJSONArray("ids") ?: JSONArray()
        return (0 until array.length()).map { array.getString(it) }.toSet()
    }

    fun fetch(ids: List<String>): List<JSONObject> {
        if (ids.isEmpty()) return emptyList()
        val array = post("/sync/fetch", JSONObject().put("ids", JSONArray(ids))).optJSONArray("ops") ?: JSONArray()
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    fun push(ops: List<JSONObject>): JSONObject =
        post("/sync/push", JSONObject().put("ops", JSONArray(ops)))

    /** 分页拉取桌面端卡片内容版本（失败时按老对端兼容忽略） */
    fun pullContentVersions(): List<JSONObject> {
        val allIds = mutableListOf<String>()
        var after: Any = JSONObject.NULL
        for (page in 0 until 20) {
            val reply = runCatching {
                post("/sync/content/ids", JSONObject().put("after", after))
            }.getOrNull() ?: break
            val ids = reply.optJSONArray("ids") ?: break
            if (ids.length() == 0) break
            for (i in 0 until ids.length()) allIds.add(ids.getString(i))
            if (!reply.optBoolean("more", false)) break
            after = ids.getString(ids.length() - 1)
        }
        val versions = mutableListOf<JSONObject>()
        var idx = 0
        while (idx < allIds.size) {
            val batch = allIds.subList(idx, minOf(idx + 100, allIds.size))
            val reply = runCatching {
                post("/sync/content/read", JSONObject().put("ids", JSONArray(batch)))
            }.getOrNull() ?: break
            val arr = reply.optJSONArray("versions") ?: break
            for (i in 0 until arr.length()) versions.add(arr.getJSONObject(i))
            idx += 100
        }
        return versions
    }
}
