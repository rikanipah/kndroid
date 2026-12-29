package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/** 移动端同步控制面各路由处理器：身份健康检查、配对回执、共享邀请与强制恢复块分发。 */

internal fun MobileSyncControlServer.handleHealth(
    cfg: JSONObject,
    localId: String,
    signer: SyncClient,
    payload: JSONObject,
): Pair<String, String> {
    val challenge = payload.optString("challenge", "")
    if (challenge.isNotEmpty() && runCatching { UUID.fromString(challenge).toString() == challenge }.getOrDefault(false)) {
        val reply = JSONObject()
            .put("deviceId", localId)
            .put("deviceName", cfg.optString("deviceName", "安卓设备"))
            .put("proof", signer.proof(challenge, localId))
        runCatching { pendingSummaryProvider() }.getOrNull()?.let { (send, apply) ->
            reply.put("pendingSend", send).put("pendingApply", apply)
        }
        return "200 OK" to reply.toString()
    }
    return "200 OK" to JSONObject()
        .put("ok", true)
        .put("deviceId", localId)
        .put("deviceName", cfg.optString("deviceName", "安卓设备"))
        .toString()
}

internal fun MobileSyncControlServer.handlePairRequest(
    cfg: JSONObject,
    localId: String,
    passphrase: String,
    signer: SyncClient,
    payload: JSONObject,
    remoteIp: String,
    now: Long,
): Pair<String, String> {
    val reqId = payload.optString("deviceId", "").trim().lowercase()
    if (!isUuid(reqId)) throw MobileSyncControlServer.HttpStatusError("400 Bad Request", "Invalid deviceId")
    if (reqId == localId) return "200 OK" to JSONObject().put("ok", true).toString()

    val decision = payload.optString("decision", "request").trim().lowercase()
    val requestId = payload.optString("requestId", "").trim().lowercase()
    val proof = payload.optString("proof", "").trim().lowercase()

    if (decision == "cancelled") {
        val existing = pendingPairRequests[reqId]
        if (existing != null) {
            val savedReqId = existing.optString("requestId", "")
            if (savedReqId.isEmpty() || requestId.isEmpty() || savedReqId == requestId) {
                pendingPairRequests.remove(reqId)
            }
        }
        return "200 OK" to JSONObject().put("ok", true).toString()
    }

    if (decision == "accepted" || decision == "rejected") {
        val sent = outgoing[reqId]
        val expectedReqId = sent?.optString("requestId", "").orEmpty()
        val proofValid = expectedReqId.isNotEmpty() &&
            requestId == expectedReqId &&
            proof.length == 64 &&
            MessageDigest.isEqual(
                signer.proof(expectedReqId, reqId).toByteArray(Charsets.UTF_8),
                proof.toByteArray(Charsets.UTF_8),
            )
        if (sent == null ||
            sent.optString("local") != localId ||
            sent.optString("passphrase") != passphrase ||
            sent.optLong("until") <= now ||
            !proofValid
        ) {
            throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Invalid pair receipt")
        }
        if (decision == "rejected") {
            outgoing.remove(reqId, sent)
            val peerName = sent.optJSONObject("peer")?.optString("name", reqId) ?: reqId
            recordNotice(reqId, peerName, "rejected")
            return "200 OK" to JSONObject().put("ok", true).toString()
        }
        val lastAddress = sent.optString("lastAddress", "")
        if (lastAddress.isBlank()) throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Missing peer address")
        try {
            SyncClient(lastAddress, passphrase, version, localId, SyncProtocol.ASCENDING).verifyDesktop(reqId)
        } catch (_: Exception) {
            throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Peer identity verification failed")
        }
        serverDecision(reqId, sent, "accepted")
        return "200 OK" to JSONObject()
            .put("ok", true)
            .put("accepted", true)
            .put("requestId", expectedReqId)
            .put("proof", signer.proof(expectedReqId, localId))
            .toString()
    }

    val peers = cfg.optJSONArray("peers") ?: JSONArray()
    for (i in 0 until peers.length()) {
        val p = peers.optJSONObject(i) ?: continue
        if (p.optString("deviceId", "").trim().lowercase() == reqId) {
            pendingPairRequests.remove(reqId)
            val reply = JSONObject().put("ok", true).put("accepted", true)
            if (isUuid(requestId)) {
                reply.put("requestId", requestId).put("proof", signer.proof(requestId, localId))
            }
            return "200 OK" to reply.toString()
        }
    }

    val sent = outgoing[reqId]
    if (sent != null && sent.optString("local") == localId &&
        sent.optString("passphrase") == passphrase && sent.optLong("until") > now
    ) {
        val lastAddress = sent.optString("lastAddress", "")
        if (lastAddress.isNotBlank()) {
            val ok = runCatching {
                SyncClient(lastAddress, passphrase, version, localId, SyncProtocol.ASCENDING).verifyDesktop(reqId)
            }.isSuccess
            if (ok) {
                serverDecision(reqId, sent, "accepted")
                val reply = JSONObject().put("ok", true).put("accepted", true)
                if (isUuid(requestId)) {
                    reply.put("requestId", requestId).put("proof", signer.proof(requestId, localId))
                }
                return "200 OK" to reply.toString()
            }
        }
    }

    val reqName = payload.optString("name", "").trim().ifEmpty { reqId.take(8) }.take(80)
    val reqPort = payload.optInt("port", SyncCategory.port).coerceIn(1, 65535)
    val merged = LinkedHashSet<String>()
    if (remoteIp.isNotBlank() && !remoteIp.startsWith("127.")) {
        merged.add("$remoteIp:$reqPort")
    }
    val rawAddrs = payload.optJSONArray("addresses")
    if (rawAddrs != null) {
        for (i in 0 until rawAddrs.length()) {
            val a = rawAddrs.optString(i, "").trim()
            if (a.isNotBlank() && !a.startsWith("127.")) {
                merged.add(if (a.contains(':')) a else "$a:$reqPort")
            }
        }
    }
    if (merged.isEmpty()) throw MobileSyncControlServer.HttpStatusError("400 Bad Request", "No address")
    if (pendingPairRequests.size >= 64) throw MobileSyncControlServer.HttpStatusError("429 Too Many Requests", "Busy")
    val entry = JSONObject()
        .put("deviceId", reqId)
        .put("name", reqName)
        .put("addresses", JSONArray(merged.take(8)))
        .put("receivedAt", now)
    if (isUuid(requestId)) entry.put("requestId", requestId)
    pendingPairRequests[reqId] = entry
    return "200 OK" to JSONObject().put("ok", true).toString()
}

internal fun MobileSyncControlServer.handleShareSyncRoute(
    path: String,
    cfg: JSONObject,
    localId: String,
    payload: JSONObject,
    contentLen: Int,
    now: Long,
): Pair<String, String> {
    val route = payload.optJSONObject("share") ?: throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Missing share route")
    val sender = route.optString("deviceId")
    val peers = cfg.optJSONArray("peers") ?: JSONArray()
    if (route.optString("targetId") != localId || cfg.optBoolean("libraryPaused") ||
        !cfg.optBoolean("librarySyncEnabled", true) || (0 until peers.length()).none {
            val peer = peers.getJSONObject(it)
            peer.optString("deviceId") == sender && !peer.optBoolean("paused")
        }) throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Inactive peer")

    val inner = payload.optJSONObject("data") ?: JSONObject()
    runCatching { ShareInvites(root).requireActiveInbound(route) }
        .getOrElse { throw MobileSyncControlServer.HttpStatusError("403 Forbidden", it.message ?: "Share not active") }
    val sharedId = route.getString("sharedId")
    val remoteGen = inner.opt("restoreGeneration")?.takeUnless { it === JSONObject.NULL }
    val localGen = if (mountedContent != null) cfg.opt("restoreGeneration") as? String
        else restoreGenProvider()?.takeIf { it.isNotBlank() }
            ?: ForceSyncHost.currentOffer(root, sharedId)?.optString("generation")?.takeIf { it.isNotBlank() }
    if (cfg.optBoolean("invalidGeneration") || localGen != remoteGen) {
        throw MobileSyncControlServer.HttpStatusError("428 Precondition Required", "Restore required")
    }

    val contentPath = MountedContentRoutes.handles(path)
    val provider = mountedContent
    if (contentPath && provider == null) throw MobileSyncControlServer.HttpStatusError("404 Not Found", "Unknown endpoint")
    if (provider != null && (contentPath || path == "/sync/ping")) {
        if (inner.opt("version") != version || inner.opt("priorityScale") != SyncProtocol.ASCENDING) {
            throw MobileSyncControlServer.HttpStatusError("400 Bad Request", "Incompatible peer")
        }
        val storage = provider(sharedId)
        if (contentPath) {
            val result = MountedContentRoutes.respond(path, inner, sender, storage).toString()
            SyncTraffic.record(contentLen, result.toByteArray().size)
            return "200 OK" to result
        }
    }
    if (path == "/sync/ping") {
        val reply = JSONObject()
            .put("app", "leafloop")
            .put("completionReceipt", 1)
            .put("nudge", 1)
            .put("ok", true)
            .put("deviceId", localId)
            .put("version", version)
            .put("priorityScale", SyncProtocol.ASCENDING)
            .put("now", now)
        if (provider != null) {
            reply.put("contentVersions", 1).put("contentAnchorRanges", 1).put("contentAssets", 1)
                .put("contentSeq", 1).put("contentAck", 1)
                .put("contentDelete", 1).put("contentDeleteHistory", 1)
                .put("readingPoints", 1).put("readingPointsPush", 1).put("cardHistory", 1)
        }
        if (!localGen.isNullOrBlank()) reply.put("restoreGeneration", localGen)
        val response = reply.toString()
        SyncTraffic.record(contentLen, response.toByteArray().size)
        return "200 OK" to response
    }

    if (path == "/sync/complete") {
        if (inner.optString("version") != version ||
            inner.optString("deviceId") != route.getString("deviceId"))
            throw MobileSyncControlServer.HttpStatusError("412 Precondition Failed", "Session changed")
        incoming.remove(sharedId)
        onComplete(sharedId, route.getString("deviceId"), now)
        SyncTraffic.record(contentLen, 11)
        return "200 OK" to JSONObject().put("ok", true).toString()
    }

    if (inner.optString("version") == version) incoming[sharedId] = route.getString("deviceId") to System.nanoTime()
    val response = JSONObject()
        .put("unchanged", true)
        .put("digest", inner.optString("knownDigest", ""))
        .toString()
    SyncTraffic.record(contentLen, response.toByteArray().size)
    return "200 OK" to response
}

internal fun MobileSyncControlServer.handleNotify(
    cfg: JSONObject,
    localId: String,
    payload: JSONObject,
    remoteIp: String,
    now: Long,
): Pair<String, String> {
    if (cfg.optBoolean("libraryPaused") || !cfg.optBoolean("librarySyncEnabled", true)) {
        throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Library sync paused")
    }
    val peers = cfg.optJSONArray("peers") ?: JSONArray()
    val route = payload.optJSONObject("share")
    val inner = if (route != null) payload.optJSONObject("data") ?: JSONObject() else payload
    val senderId = (route?.optString("deviceId")?.takeIf { it.isNotBlank() } ?: inner.optString("deviceId", ""))
        .trim().lowercase()
    var sharedId: String? = null
    if (route != null) {
        if (route.optString("targetId").trim().lowercase() != localId) {
            throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Invalid notify target")
        }
        val activePeer = (0 until peers.length()).any { i ->
            val p = peers.optJSONObject(i) ?: return@any false
            p.optString("deviceId", "").trim().lowercase() == senderId && !p.optBoolean("paused")
        }
        if (!activePeer) throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Inactive peer")
        runCatching { ShareInvites(root).requireActiveInbound(route) }
            .getOrElse { throw MobileSyncControlServer.HttpStatusError("403 Forbidden", it.message ?: "Share not active") }
        sharedId = route.optString("sharedId", "").ifBlank { null }
    } else if (senderId.isNotEmpty()) {
        val paused = (0 until peers.length()).any { i ->
            val p = peers.optJSONObject(i) ?: return@any false
            p.optString("deviceId", "").trim().lowercase() == senderId && p.optBoolean("paused")
        }
        if (paused) throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Paused peer")
    }
    val senderPort = inner.optInt("port", SyncCategory.port).coerceIn(1024, 65535)
    val senderName = inner.optString("name", "").trim()
    if (senderId.isNotEmpty() && remoteIp.isNotBlank()) {
        recordDiscoveredIp(senderId, senderName, remoteIp, senderPort)
    }
    onNotify(sharedId, senderId, now)
    return "200 OK" to JSONObject().put("ok", true).toString()
}

internal fun MobileSyncControlServer.handleRestoreBlock(
    cfg: JSONObject,
    payload: JSONObject,
): Pair<String, String> {
    val route = payload.optJSONObject("share") ?: throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Missing share route")
    val inner = payload.optJSONObject("data") ?: throw MobileSyncControlServer.HttpStatusError("400 Bad Request", "Missing data")
    val block = try {
        ForceSyncHost.serveBlock(root, cfg, version, route, inner)
    } catch (e: IllegalStateException) {
        throw MobileSyncControlServer.HttpStatusError("403 Forbidden", e.message ?: "Restore denied")
    } catch (e: IllegalArgumentException) {
        throw MobileSyncControlServer.HttpStatusError("400 Bad Request", e.message ?: "Bad restore request")
    }
    return "200 OK" to block.toString()
}

internal fun MobileSyncControlServer.handleShareInvite(
    cfg: JSONObject,
    localId: String,
    payload: JSONObject,
    remoteIp: String,
): Pair<String, String> {
    val desktopId = payload.optString("deviceId", "").trim().lowercase()
    val targetId = payload.optString("targetId", "").trim().lowercase()
    if (targetId != localId || desktopId.isBlank()) throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Invalid share target")
    val peers = cfg.optJSONArray("peers") ?: JSONArray()
    val peer = (0 until peers.length()).mapNotNull { peers.optJSONObject(it) }
        .firstOrNull { it.optString("deviceId", "").trim().lowercase() == desktopId && !it.optBoolean("paused") }
        ?: throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Unknown device")
    val peerAddresses = mutableListOf<String>()
    val singleAddr = peer.optString("address", "").trim()
    if (singleAddr.isNotEmpty()) peerAddresses.add(singleAddr)
    val arr = peer.optJSONArray("addresses")
    if (arr != null) {
        for (i in 0 until arr.length()) {
            val a = arr.optString(i, "").trim()
            if (a.isNotEmpty()) peerAddresses.add(a)
        }
    }
    val peerAddr = peerAddresses.firstOrNull {
        it.removePrefix("http://").removePrefix("https://").substringBefore(':') == remoteIp
    } ?: peer.optString("lastAddress", "").ifBlank { peerAddresses.firstOrNull().orEmpty() }
        .ifBlank { throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Unknown address") }
    val status = ShareInvites(root).receiveVerified(localId, desktopId, peerAddr, payload)
    return "200 OK" to JSONObject()
        .put("inviteId", payload.optString("inviteId", ""))
        .put("status", status)
        .toString()
}
