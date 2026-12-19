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
    private val from: String?, private val checkGrant: () -> Unit
) {
    private val route = JSONObject().put("sharedId", sharedId).put("deviceId", deviceId)
        .put("targetId", targetId).put("inviteId", inviteId)
    private val hash = Regex("[a-f0-9]{64}")
    private val ids = listOf(sharedId, deviceId, targetId, inviteId)
    private val key = SecretKeySpec(client.restoreKey(), "AES")
    init {
        check(deviceId != targetId && ids.all { UUID.fromString(it).toString() == it })
        check(from == null || hash.matches(from))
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
    fun install(db: Db, dir: File, ready: () -> Boolean): String? = synchronized(LibraryAccess) {
        val grants = ShareInvites(dir)
        grants.requireActive(route, client.peer)
        val prior = db.getKv("desktop_restore")
        val binding = prior?.let { JSONObject(it) }
        check(binding?.get("generation") == from && db.getKv("local_recovery_hold") == null)
        if (binding != null) check(binding.getJSONObject("route").get("targetId") == ids[2] &&
            binding.getJSONObject("route").get("deviceId") == ids[1])
        val counts = binding?.getJSONObject("counts") ?: JSONObject()
        if (binding != null) check(ids.first() == binding.getJSONObject("route").get("sharedId"))
        val config = db.getKv("sync_config")
        val cfg = JSONObject(checkNotNull(config))
        check(cfg.pairingId() == ids[1] && cfg.optString("restoreBlockedAddress", client.peer) == client.peer)
        val groups = cfg.getJSONArray("peers")
        check(groups.length() == 1 && groups.getJSONObject(0).getJSONArray("addresses").let {
            it.length() == 1 && it.get(0) == client.peer
        })
        val old = checkNotNull(db.getKv("library_snapshot"))
        fun queue() = db.pendingOps().associate { it.first to it.second.toString() }
        val pending = queue()
        fun unchanged() {
            grants.requireActive(route, client.peer)
            check(db.pendingOps().all { (id, op) -> id == op.get("id") } && queue() == pending)
            check(ready() && db.getKv("sync_config") == config && db.getKv("desktop_restore") == prior &&
                db.getKv("library_snapshot") == old && db.getKv("local_recovery_hold") == null)
        }
        unchanged()
        var backup: String? = null
        RestoreStaging.use(dir) { staging ->
            transfer(staging, { if (counts.has(it)) counts.getLong(it) else 0L }, {
                checkGrant()
                grants.requireActive(route, client.peer)
            }) { file, offer, confirm ->
                checkRestoreArchive(file, offer) { main, logs, zip ->
                    val plan = DesktopImport(main, logs)
                    for (key in counts.keys()) {
                        val source = key as String
                        plan.counts.put(source, maxOf(counts.getLong(source), plan.counts.optLong(source)))
                    }
                    val next = JSONObject().put("route", route).put("address", client.peer)
                        .put("generation", offer.get("generation")).put("counts", plan.counts)
                    backup = MobileRecovery(db, dir).replace(plan, zip, next, { unchanged(); confirm() }) {
                        checkGrant()
                        grants.requireActive(route, client.peer)
                        ready()
                    }
                }
            }
        }
        backup
    }

    private fun transfer(privateDir: File, previousUses: (String) -> Long, guard: () -> Unit,
        inspect: (File, JSONObject, () -> Unit) -> Unit): Boolean {
        guard()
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
        check(from in ancestors && generation !in ancestors)
        check(privateDir.isDirectory && size <= privateDir.usableSpace)
        val file = File.createTempFile("restore-", ".part", privateDir)
        try {
            FileOutputStream(file).use { output ->
                var at = 0L
                while (at < size) {
                    val block = if (at == 0L) first else checkNotNull(read(at, guard))
                    check(block.getJSONObject("offer").toString() == description)
                    val bytes = decode(block.get("bytes"), 699052)
                    check(bytes.size.toLong() == minOf(524288L, size - at))
                    sha.update(bytes)
                    output.write(bytes)
                    at += bytes.size
                }
                output.fd.sync()
            }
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
