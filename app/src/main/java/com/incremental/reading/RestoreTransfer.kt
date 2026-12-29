package com.incremental.reading

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 接收桌面已确认的回溯包。receive 只预检，install 须另经授权和事务保护。 */
internal class RestoreTransfer(
    private val client: SyncClient, sharedId: String, deviceId: String, targetId: String, inviteId: String,
    private val from: String?, private val checkGrant: () -> Unit,
    private val expectedGeneration: String? = null, private val expectedDigest: String? = null,
    private val expectedPeerDeviceId: String? = null
) {
    private val route = JSONObject().put("sharedId", sharedId).put("deviceId", deviceId)
        .put("targetId", targetId).put("inviteId", inviteId)
    private val hash = Regex("[a-f0-9]{64}")
    private val ids = listOf(sharedId, deviceId, targetId, inviteId)
    private val key = SecretKeySpec(client.restoreKey(), "AES")
    init {
        check(deviceId != targetId && ids.all { UUID.fromString(it).toString() == it })
        check(from == null || hash.matches(from))
        val eg = expectedGeneration
        val ed = expectedDigest
        val ep = expectedPeerDeviceId
        val none = eg == null && ed == null && ep == null
        val bound = eg != null && ed != null && ep != null && hash.matches(eg) && hash.matches(ed) &&
            runCatching { UUID.fromString(ep).toString() == ep }.getOrDefault(false)
        check(none || bound)
    }

    private fun decode(value: Any, limit: Int): ByteArray {
        check(value is String && value.length <= limit)
        return Base64.getDecoder().decode(value).also { check(Base64.getEncoder().encodeToString(it) == value) }
    }

    private fun read(offset: Long, guard: () -> Unit): JSONObject? {
        guard()
        val challenge = UUID.randomUUID().toString()
        val request = JSONObject().put("challenge", challenge).put("offset", offset)
        if (from != null) request.put("restoreGeneration", from)
        if (expectedGeneration != null) request.put("adopt", true)
        val response = client.restorePost(route, request)
        guard()
        val iv = decode(response.get("iv"), 16)
        val tag = decode(response.get("tag"), 24)
        check(iv.size == 12 && tag.size == 16)
        val aad = ((ids + challenge).map(ContentChecks::quote) + offset.toString() +
            (from?.let(ContentChecks::quote) ?: "null")).joinToString(",", "[", "]")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad.toByteArray())
        val plain = cipher.doFinal(decode(response.get("body"), 1_100_000) + tag).decodeToString(throwOnInvalidSequence = true)
        return if (plain == "null") null else JSONObject(plain)
    }

    private fun number(value: Any): Long {
        check(value is Int || value is Long)
        return (value as Number).toLong().also { check(it in 1L..9007199254740991L) }
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    fun receive(privateDir: File, previousUses: (String) -> Long, inspect: (File, JSONObject) -> Unit): Boolean =
        transfer(privateDir, previousUses, checkGrant) { file, offer, confirm ->
            checkRestoreArchive(file, offer)
            confirm()
            inspect(file, offer)
        }

    /** 只供原生宿主在确认共享、当前库与编辑状态后调用。 */
    fun install(
        db: Db,
        dir: File,
        ready: () -> Boolean,
        onProgress: RecoveryProgress = { _, _, _ -> },
        invalidatePage: Boolean = true,
    ): String? = synchronized(LibraryAccess) {
        val grants = ShareInvites(dir)
        grants.requireActive(route, client.peer)
        val prior = db.getKv("desktop_restore")
        val binding = prior?.let { JSONObject(it) }
        check(binding?.get("generation") == from && db.getKv("local_recovery_hold") == null)
        val counts = ForceLineage.priorCounts(binding, route, expectedPeerDeviceId)
        val cfg = db.loadSyncConfig()
        val config = cfg.toString()
        check(cfg.pairingId() == ids[1] &&
            (expectedPeerDeviceId != null || cfg.optString("restoreBlockedAddress", client.peer) == client.peer))
        val groups = cfg.getJSONArray("peers")
        val peerMatched = (0 until groups.length()).any { idx ->
            val p = groups.optJSONObject(idx) ?: return@any false
            val pid = p.optString("deviceId", "").trim().lowercase()
            val idOk = !p.optBoolean("paused") && ((expectedPeerDeviceId == null && pid.isEmpty()) || pid == ids[2].lowercase())
            val addrs = p.optJSONArray("addresses")
            val addrHit = p.optString("address") == client.peer || p.optString("lastAddress") == client.peer ||
                (addrs != null && (0 until addrs.length()).any { addrs.optString(it) == client.peer })
            idOk && addrHit
        }
        check(peerMatched)
        val oldDigest = RecoveryRequest.snapshotHash(db)
        fun queue() = db.pendingOps().associate { it.first to it.second.toString() }
        val pending = queue()
        fun unchanged() {
            grants.requireActive(route, client.peer)
            check(db.pendingOps().all { (id, op) -> id == op.get("id") } && queue() == pending)
            check(ready() && db.loadSyncConfig().toString() == config && db.getKv("desktop_restore") == prior &&
                RecoveryRequest.snapshotHash(db) == oldDigest && db.getKv("local_recovery_hold") == null)
        }
        unchanged()
        var backup: String? = null
        var receivedOffer: JSONObject? = null
        RestoreStaging.use(dir) { staging ->
            transfer(staging, { if (counts.has(it)) counts.getLong(it) else 0L }, {
                checkGrant()
                grants.requireActive(route, client.peer)
            }, onProgress) { file, offer, confirm ->
                receivedOffer = offer
                checkRestoreArchive(file, offer, onProgress) { main, logs, zip ->
                    onProgress("解析桌面资料库", 0L, 0L)
                    val plan = runCatching { DesktopImport(main, logs) }.getOrNull()
                    if (plan != null) {
                        for (key in counts.keys()) {
                            val source = key as String
                            plan.counts.put(source, maxOf(counts.getLong(source), plan.counts.optLong(source)))
                        }
                        val next = JSONObject().put("route", route).put("address", client.peer)
                            .put("generation", offer.get("generation")).put("counts", plan.counts)
                        ForceLineage.record(next, offer)
                        backup = MobileRecovery(db, dir).replace(plan, zip, next, { unchanged(); confirm() }, {
                            checkGrant()
                            grants.requireActive(route, client.peer)
                            ready()
                        }, onProgress, invalidatePage)
                    } else {
                        backup = ScaleDesktopImport.installVerifiedRestore(
                            db = db,
                            noBackupDir = dir,
                            mainSql = main,
                            zip = zip,
                            mainFile = File(main.path),
                            histFile = File(logs.path),
                            route = route,
                            peer = client.peer,
                            offer = offer,
                            priorCounts = counts,
                            confirm = { unchanged(); confirm() },
                            ready = {
                                checkGrant()
                                grants.requireActive(route, client.peer)
                                ready()
                            },
                            onProgress = onProgress,
                            invalidatePage = invalidatePage,
                        )
                    }
                }
            }
        }
        val offer = receivedOffer
        if (offer != null && offer.optBoolean("force") && !backup.isNullOrBlank()) {
            // at 为本机接收完成时间；设备来自对端 offer 的真实发起设备名，方向、结果与备份均为已发生事实。
            val initiator = offer.optString("initiatorName", "").trim().take(80)
                .ifBlank { cfg.optJSONArray("peers")?.let { peers ->
                    (0 until peers.length()).mapNotNull { peers.optJSONObject(it) }
                        .firstOrNull { it.optString("deviceId", "").trim().lowercase() == ids[2].lowercase() }
                        ?.optString("name", "")
                }.orEmpty().trim().ifBlank { "对端设备" } }
            ForceHistory.record(
                root = dir,
                sharedId = ids.first(),
                at = System.currentTimeMillis(),
                device = initiator,
                direction = "$initiator → 本机",
                result = "已接收强制同步快照，覆盖本机资料库完成",
                backup = backup,
                decisionId = offer.optString("generation", ""),
            )
        }
        backup
    }

    private fun transfer(privateDir: File, previousUses: (String) -> Long, guard: () -> Unit,
        onProgress: RecoveryProgress = { _, _, _ -> },
        inspect: (File, JSONObject, () -> Unit) -> Unit): Boolean {
        guard()
        onProgress("核对桌面设备身份", 0L, 0L)
        client.verifyDevice(route)
        val first = read(0, guard) ?: return false
        val offer = first.getJSONObject("offer")
        val description = offer.toString()
        val size = number(offer.get("size"))
        val source = offer.get("source") as String
        val generation = offer.get("generation") as String
        val digest = offer.get("digest") as String
        val uses = number(offer.get("uses"))
        check(offer.get("sharedId") == ids.first() && hash.matches(source) && hash.matches(digest))
        val sha = MessageDigest.getInstance("SHA-256")
        check(hex(sha.digest("$source:$uses".toByteArray())) == generation && previousUses(source) in 0 until uses)
        val parents = offer.getJSONArray("parents")
        check(parents.length() in 1..256)
        val ancestors = (0 until parents.length()).map {
            val id = parents.get(it)
            if (id === JSONObject.NULL) null else (id as String).also { value -> check(hash.matches(value)) }
        }
        if (expectedGeneration != null) {
            check(offer.optBoolean("force") && generation == expectedGeneration &&
                digest == expectedDigest && ids[2] == expectedPeerDeviceId) { "确认的基准已变化，请重新核对。" }
            check(generation !in ancestors)
        } else {
            check(from in ancestors && generation !in ancestors)
        }
        check(privateDir.isDirectory && size <= privateDir.usableSpace)
        val file = File.createTempFile("restore-", ".part", privateDir)
        try {
            FileOutputStream(file).use { output ->
                var at = 0L
                onProgress("下载桌面快照", 0L, size)
                while (at < size) {
                    val block = if (at == 0L) first else checkNotNull(read(at, guard))
                    check(block.getJSONObject("offer").toString() == description)
                    val bytes = decode(block.get("bytes"), 699052)
                    check(bytes.size.toLong() == minOf(524288L, size - at))
                    sha.update(bytes)
                    output.write(bytes)
                    at += bytes.size
                    onProgress("下载桌面快照", at, size)
                }
                output.fd.sync()
            }
            onProgress("校验快照摘要", 0L, 0L)
            check(hex(sha.digest()) == digest)
            inspect(file, offer) {
                check(read(0, guard)?.getJSONObject("offer")?.toString() == description)
                check(previousUses(source) in 0 until uses)
                guard()
            }
            return true
        } finally {
            check(file.delete() || !file.exists())
        }
    }
}
