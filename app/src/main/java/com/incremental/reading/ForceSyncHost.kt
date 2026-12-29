package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 安卓端真实强制同步宿主（对齐 PC executeForceSync / restore-distribution.ts）：
 * 发起强制同步前先自动存档本机资料库，生成可独立恢复的 `.kn` 快照包，
 * 并通过与 PC 字节级兼容的 AES-256-GCM `/sync/restore/block` 通道提供给已授权 PC 拉取。
 */
internal object ForceSyncHost {
    private const val BLOCK_SIZE = 524288
    private val HEX64 = Regex("^[a-f0-9]{64}$")

    private fun offersDir(root: File): File = File(root, "force-offers").apply { mkdirs() }
    private fun metaFile(root: File, sharedId: String) = File(offersDir(root), "$sharedId.json")
    private fun zipFile(root: File, sharedId: String) = File(offersDir(root), "$sharedId.kn")
    private fun forkFile(root: File, sharedId: String) = File(offersDir(root), "$sharedId.fork.json")

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun sha256(text: String): String = hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))
    private fun formatMb(bytes: Long): String = String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
    private fun sha256File(file: File, onProgress: ((Long, Long) -> Unit)? = null): String {
        val md = MessageDigest.getInstance("SHA-256")
        val total = file.length()
        var done = 0L
        var lastEmit = 0L
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
                done += n
                val now = System.currentTimeMillis()
                if (onProgress != null && (now - lastEmit >= 80L || done >= total)) {
                    lastEmit = now
                    onProgress(done, total)
                }
            }
        }
        return hex(md.digest())
    }

    fun currentOffer(root: File, sharedId: String): JSONObject? {
        val f = metaFile(root, sharedId)
        val z = zipFile(root, sharedId)
        if (!f.isFile || !z.isFile) return null
        return runCatching {
            val obj = JSONObject(f.readText())
            if (obj.optString("sharedId") == sharedId && obj.optLong("size") == z.length()) obj else null
        }.getOrNull()
    }

    fun hasActiveMismatch(root: File, sharedId: String, remoteGen: String?): Boolean {
        val offer = currentOffer(root, sharedId) ?: return false
        return offer.optString("generation") != (remoteGen ?: "")
    }

    private fun findPeerAddresses(cfg: JSONObject, targetId: String): Pair<String, List<String>>? {
        val peers = cfg.optJSONArray("peers") ?: return null
        for (i in 0 until peers.length()) {
            val p = peers.optJSONObject(i) ?: continue
            if (!p.optString("deviceId").equals(targetId, ignoreCase = true) || p.optBoolean("paused")) continue
            val addrs = LinkedHashSet<String>()
            val last = p.optString("lastAddress", "").trim()
            if (last.isNotEmpty()) addrs.add(last)
            val arr = p.optJSONArray("addresses")
            if (arr != null) {
                for (j in 0 until arr.length()) {
                    val a = arr.optString(j, "").trim()
                    if (a.isNotEmpty()) addrs.add(a)
                }
            }
            val single = p.optString("address", "").trim()
            if (single.isNotEmpty()) addrs.add(single)
            return p.optString("name", targetId.take(8)) to addrs.toList()
        }
        return null
    }

    // 单一目标：直接复用活动共享记录四键与其登记地址，不沿用旧绑定的地址。
    private fun bindSingleTarget(binding: JSONObject, row: JSONObject, peerAddresses: List<String>) {
        val route = JSONObject()
        for (key in listOf("inviteId", "sharedId", "deviceId", "targetId"))
            route.put(key, row.optString(key, "").trim().also { if (it.isEmpty()) return })
        if (route.optString("deviceId") == route.optString("targetId")) return
        val address = row.optString("address", "").trim().ifEmpty { peerAddresses.firstOrNull { it.isNotBlank() }?.trim().orEmpty() }
        if (address.isEmpty()) return
        binding.put("route", route).put("address", address)
    }

    fun inspect(db: Db, cfg: JSONObject, root: File, version: String, sharedId: String): JSONObject {
        val local = cfg.pairingId().trim().lowercase()
        val shares = ShareInvites(root).activeForLibrary(local, sharedId)
        val targets = JSONArray()
        val peerMap = mutableListOf<Triple<JSONObject, String, List<String>>>()
        for (row in shares) {
            val tid = row.getString("targetId")
            val found = findPeerAddresses(cfg, tid) ?: continue
            targets.put(JSONObject().put("name", found.first).put("id", tid).put("grant", row.getString("inviteId")))
            peerMap.add(Triple(row, found.first, found.second))
        }
        val globalPaused = !cfg.optBoolean("enabled", false) || cfg.optBoolean("libraryPaused", false)
        val binding = db.getKv("desktop_restore")?.let(::JSONObject)
        val current = currentOffer(root, sharedId)
        val localGen = ForceLineage.generation(sharedId, binding, current)
        val lineage = ForceLineage.local(sharedId, binding, current)
        val conflicts = linkedMapOf<String, JSONObject>()
        // 老缓存的 at 是探测时间，不能当作发起时间；只有当前仍共享的提供者才可展示。
        val cached = runCatching { forkFile(root, sharedId).takeIf { it.isFile }?.let { JSONObject(it.readText()) } }.getOrNull()
        if (cached != null && HEX64.matches(cached.optString("generation")) && cached.optString("generation") != localGen) {
            val peer = cached.optString("peerDeviceId")
            if (peerMap.any { it.first.getString("targetId") == peer }) conflicts[peer] = cached.remove("at").let { cached.put("online", false) }
        }
        if (!globalPaused && peerMap.isNotEmpty()) {
            val passphrase = cfg.optString("passphrase", "")
            val localName = cfg.optString("deviceName", "安卓设备")
            for ((row, peerName, addresses) in peerMap) {
                val peerId = row.getString("targetId")
                val route = JSONObject().put("sharedId", sharedId).put("deviceId", local).put("targetId", peerId).put("inviteId", row.getString("inviteId"))
                for (addr in addresses) {
                    val remote = try {
                        inspectRemoteOffer(SyncClient(addr, passphrase, version, local, SyncProtocol.ASCENDING), route, localGen, localName)
                    } catch (e: java.io.IOException) {
                        continue
                    }
                    val offer = remote?.optJSONObject("offer")
                    val generation = offer?.optString("generation", "") ?: ""
                    if (remote != null && offer != null && offer.optBoolean("force") && HEX64.matches(generation) && generation != localGen) {
                        val next = JSONObject().put("generation", generation).put("peerName", offer.optString("initiatorName").ifBlank { peerName })
                            .put("peerDeviceId", peerId).put("deviceName", peerName).put("digest", offer.optString("digest", "")).put("online", true)
                        ForceLineage.attach(next, sharedId, lineage, offer)
                        val at = offer.optLong("createdAt", 0L)
                        if (offer.has("createdAt") && at > 0L) next.put("at", at)
                        conflicts[peerId] = next
                    }
                    break
                }
            }
        }
        val entries = JSONArray()
        for (entry in conflicts.values) {
            val item = JSONObject()
                .put("generation", entry.optString("generation", ""))
                .put("peerDeviceId", entry.optString("peerDeviceId", ""))
                .put("deviceName", entry.optString("deviceName", entry.optString("peerName", "")))
                .put("peerName", entry.optString("peerName", ""))
                .put("online", entry.optBoolean("online"))
            if (entry.optBoolean("online")) {
                item.put("localLineage", entry.optJSONObject("localLineage"))
                item.put("parents", entry.optJSONArray("parents"))
            }
            val digest = entry.optString("digest", "")
            if (HEX64.matches(digest)) item.put("digest", digest)
            if (entry.has("at")) item.put("at", entry.getLong("at"))
            entries.put(item)
        }
        val grouped = RustSyncHost.groupForceCandidates(entries)
        val list = grouped.optJSONArray("conflicts") ?: JSONArray()
        val conflict = grouped.optJSONObject("conflict")
        val history = inspectHistory(db, cfg, root, sharedId)
        return JSONObject().put("targets", targets).put("globalPaused", globalPaused).put("history", history).put("conflicts", list)
            .apply { if (conflict != null) put("conflict", conflict) }
    }

    /** 读取持久历史，并回显尚在本机的 offer（与已记录条目按时间+设备去重）。 */
    private fun inspectHistory(db: Db, cfg: JSONObject, root: File, sharedId: String): JSONArray {
        val out = JSONArray()
        val rows = mutableListOf<JSONObject>()
        val stored = ForceHistory.read(root, sharedId)
        for (i in 0 until stored.length()) {
            stored.optJSONObject(i)?.let { rows.add(it) }
        }
        val offer = currentOffer(root, sharedId)
        if (offer != null && offer.optBoolean("force")) {
            val at = offer.optLong("createdAt", 0L)
            if (at > 0L) {
                val device = offer.optString("initiatorName", "").trim()
                    .ifBlank { cfg.optString("deviceName", "安卓设备").trim().ifBlank { "安卓设备" } }
                val exists = rows.any {
                    it.optLong("at", 0L) == at && it.optString("device", "") == device
                }
                if (!exists) {
                    val entry = JSONObject()
                        .put("at", at)
                        .put("device", device)
                        .put("direction", "本机 → 各端")
                        .put("result", "已生成强制同步快照，等待对端拉取")
                    val binding = db.getKv("desktop_restore")?.let { runCatching { JSONObject(it) }.getOrNull() }
                    if (binding != null && binding.optString("generation", "") == offer.optString("generation", "")) {
                        val backup = binding.optString("backup", "").trim()
                        if (backup.isNotEmpty()) entry.put("backup", backup)
                    }
                    rows.add(entry)
                }
            }
        }
        rows.sortByDescending { it.optLong("at", 0L) }
        for (row in rows) out.put(row)
        return out
    }

    private fun inspectRemoteOffer(
        client: SyncClient,
        route: JSONObject,
        from: String?,
        localName: String,
    ): JSONObject? {
        val challenge = UUID.randomUUID().toString()
        val req = JSONObject()
            .put("challenge", challenge)
            .put("offset", 0)
            .put("inspect", true)
            .put("peerName", localName)
        if (from != null) req.put("restoreGeneration", from)
        val resp = client.restorePost(route, req)
        val iv = Base64.getDecoder().decode(resp.getString("iv"))
        val tag = Base64.getDecoder().decode(resp.getString("tag"))
        val body = Base64.getDecoder().decode(resp.getString("body"))
        val ids = listOf(
            route.getString("sharedId"),
            route.getString("deviceId"),
            route.getString("targetId"),
            route.getString("inviteId"),
            challenge,
        )
        val aad = (ids.map(ContentChecks::quote) + "0" + (from?.let(ContentChecks::quote) ?: "null"))
            .joinToString(",", "[", "]")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(client.restoreKey(), "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        val plain = cipher.doFinal(body + tag).decodeToString(throwOnInvalidSequence = true)
        return if (plain == "null") null else JSONObject(plain)
    }

    fun execute(
        db: Db,
        cfg: JSONObject,
        root: File,
        version: String,
        libraryName: String,
        sharedId: String,
        attachment: (String) -> File,
        overrideGenerations: List<String> = emptyList(),
        onProgress: (stage: String, detail: String, percent: Int) -> Unit = { _, _, _ -> },
    ): JSONObject = synchronized(LibraryAccess) {
        val local = cfg.pairingId().trim().lowercase()
        val shares = ShareInvites(root).activeForLibrary(local, sharedId)
        val targets = shares.mapNotNull { row ->
            val found = findPeerAddresses(cfg, row.getString("targetId")) ?: return@mapNotNull null
            Triple(row, found.first, found.second)
        }
        check(targets.isNotEmpty()) { "当前库没有已接受共享的设备。" }
        var generated = false
        val initiatorName = cfg.optString("deviceName", "安卓设备").take(80).ifBlank { "安卓设备" }
        val direction = "本机 → " + targets.joinToString("、") { it.second }
        try {

            // 1. 强制同步前先自动存档本机资料库（存档失败立刻中止）
            onProgress("操作前自动存档", "", 5)
            val backupDir = File(root, "recovery-backups").apply { mkdirs() }
            val backupName = "${System.currentTimeMillis()}-force.kn"
            val backupFile = File(backupDir, backupName)
            try {
                db.writePortableBackup(backupFile, libraryName, attachment) { done, total ->
                    val ratio = if (total > 0L) (done.toDouble() / total.toDouble()).coerceIn(0.0, 1.0) else 1.0
                    onProgress("操作前自动存档", "${formatMb(done)} / ${formatMb(total)}", (5 + ratio * 30).toInt())
                }
                check(backupFile.isFile && backupFile.length() > 0) { "强制同步前自动存档失败。" }
            } catch (e: Exception) {
                backupFile.delete()
                throw IllegalStateException("强制同步前自动存档失败，已中止操作：${e.message}", e)
            }

            // 2. 生成分发快照包并计算代次链
            val prior = currentOffer(root, sharedId)
            val previous = db.getKv("desktop_restore")?.let(::JSONObject)
            val priorGen = ForceLineage.generation(sharedId, previous, prior)
            check(previous == null || priorGen != null) { "无法确认当前库的恢复代次，请先核对。" }
            val source = prior?.optString("source")?.takeIf { HEX64.matches(it) }
                ?: sha256("$local:$sharedId:${UUID.randomUUID()}")
            val uses = (prior?.optLong("uses", 0L) ?: 0L) + 1L
            val generation = sha256("$source:$uses")

            val parents = LinkedHashSet<String?>()
            for (g in overrideGenerations) {
                if (HEX64.matches(g) && g != generation) parents.add(g)
            }
            if (priorGen != null && priorGen != generation) parents.add(priorGen)
            ForceLineage.local(sharedId, previous, prior)?.getJSONArray("parents")?.let { prevParents ->
                for (i in 0 until prevParents.length()) {
                    val v = prevParents.get(i)
                    if (v === JSONObject.NULL) parents.add(null)
                    else if (v is String && HEX64.matches(v) && v != generation) parents.add(v)
                }
            }
            if (parents.isEmpty()) parents.add(null)
            val parentArray = JSONArray()
            for (p in parents.take(256)) parentArray.put(p ?: JSONObject.NULL)

            val tmpZip = File(offersDir(root), "$sharedId.kn.tmp")
            val finalZip = zipFile(root, sharedId)
            try {
                onProgress("正在打包分发快照", "", 36)
                db.writePortableBackup(tmpZip, libraryName, attachment) { done, total ->
                    val ratio = if (total > 0L) (done.toDouble() / total.toDouble()).coerceIn(0.0, 1.0) else 1.0
                    onProgress("正在打包分发快照", "${formatMb(done)} / ${formatMb(total)}", (36 + ratio * 38).toInt())
                }
                onProgress("正在校验快照完整性", "", 75)
                val digest = sha256File(tmpZip) { done, total ->
                    val ratio = if (total > 0L) (done.toDouble() / total.toDouble()).coerceIn(0.0, 1.0) else 1.0
                    onProgress("正在校验快照完整性", "${formatMb(done)} / ${formatMb(total)}", (75 + ratio * 14).toInt())
                }
                val size = tmpZip.length()
                check(size > 0) { "强制同步快照为空。" }
                val now = System.currentTimeMillis()
                val offer = JSONObject()
                    .put("sharedId", sharedId)
                    .put("source", source)
                    .put("uses", uses)
                    .put("generation", generation)
                    .put("parents", parentArray)
                    .put("digest", digest)
                    .put("size", size)
                    .put("force", true)
                    .put("initiatorName", initiatorName)
                    .put("createdAt", now)
                if (finalZip.exists()) check(finalZip.delete())
                check(tmpZip.renameTo(finalZip))
                metaFile(root, sharedId).writeText(offer.toString())
                forkFile(root, sharedId).delete()

                // 更新本机回溯记录指针（保留覆盖前存档名称供本机回退）
                val binding = previous ?: JSONObject()
                // 旧库此前可能没有完整绑定；仅本库只有一个已接受共享目标时可按该目标授权补齐路由与地址，多端不改动绑定字段。
                if (shares.size == 1 && targets.size == 1) bindSingleTarget(binding, targets[0].first, targets[0].third)
                binding.put("generation", generation).put("backup", backupName)
                ForceLineage.record(binding, offer)
                db.setKv("desktop_restore", binding.toString())
                cfg.remove("restoreBlockedAddress")
                db.saveSyncConfig(cfg)

                generated = true
                // 记录发起结果（仅陈述已生成快照，不代表对端已完成；失败不影响主流程）
                ForceHistory.record(
                    root = root,
                    sharedId = sharedId,
                    at = now,
                    device = initiatorName,
                    direction = direction,
                    result = "已生成强制同步快照，等待对端拉取",
                    backup = backupName,
                    decisionId = generation,
                )

                // 3. 若当前未暂停同步，主动通知在线 PC 立即唤醒并拉取强制同步
                onProgress("正在通知在线设备", "0 / ${targets.size}", 90)
                var notified = 0
                if (cfg.optBoolean("enabled", false) && !cfg.optBoolean("libraryPaused", false)) {
                    val passphrase = cfg.optString("passphrase", "")
                    for ((idx, target) in targets.withIndex()) {
                        val addrs = target.third
                        for (addr in addrs) {
                            val ok = runCatching {
                                val client = SyncClient(addr, passphrase, version, local, SyncProtocol.ASCENDING)
                                client.notifyPeer(cfg.optString("deviceName", "安卓设备"), cfg.optInt("port", SyncCategory.port))
                            }.isSuccess
                            if (ok) {
                                notified++
                                break
                            }
                        }
                        onProgress("正在通知在线设备", "${idx + 1} / ${targets.size}", 90 + ((idx + 1) * 10 / targets.size))
                    }
                }
                onProgress("强制同步已就绪", "${notified} / ${targets.size}", 100)
                JSONObject()
                    .put("ok", true)
                    .put("generation", generation)
                    .put("backup", backupName)
                    .put("targets", targets.size)
                    .put("notified", notified)
            } finally {
                tmpZip.delete()
            }
        } catch (error: Exception) {
            if (!generated) ForceHistory.record(root, sharedId, System.currentTimeMillis(), initiatorName, direction, "发起强制同步失败")
            throw error
        }
    }

    /** 响应 PC 发来的 POST /sync/restore/block，返回 AES-256-GCM 加密块。 */
    fun serveBlock(
        root: File,
        cfg: JSONObject,
        version: String,
        route: JSONObject,
        data: JSONObject,
    ): JSONObject {
        ShareInvites(root).requireActiveInbound(route)
        val sharedId = route.getString("sharedId")
        val challenge = data.optString("challenge", "")
        require(runCatching { UUID.fromString(challenge).toString() == challenge }.getOrDefault(false)) { "Invalid challenge" }
        val offset = data.optLong("offset", -1L)
        require(offset >= 0L) { "Invalid offset" }
        val from = if (data.has("restoreGeneration") && !data.isNull("restoreGeneration")) {
            data.getString("restoreGeneration").also { require(HEX64.matches(it)) }
        } else null

        val offer = currentOffer(root, sharedId)
        val inspect = data.optBoolean("inspect", false)
        val adopt = data.optBoolean("adopt", false)

        val blockJson: String = if (offer == null) {
            "null"
        } else if (inspect && offset == 0L) {
            if (!offer.optBoolean("force") || from == offer.optString("generation")) "null"
            else JSONObject().put("offer", offer).put("bytes", "").toString()
        } else {
            val parents = offer.getJSONArray("parents")
            val parentMatch = (0 until parents.length()).any { idx ->
                val v = parents.get(idx)
                if (from == null) v === JSONObject.NULL else v == from
            }
            if (!parentMatch && !(adopt && offer.optBoolean("force"))) {
                if (offer.optBoolean("force") && from != null && from != offer.optString("generation") && offset == 0L) {
                    val forceParents = data.optJSONArray("forceParents")
                    if (forceParents != null) {
                        val remoteKnowsUs = (0 until forceParents.length()).any { forceParents.opt(it) == offer.optString("generation") }
                        if (!remoteKnowsUs) {
                            // 不写 at：本机探测时刻不是对端真实强制同步发起时间。
                            forkFile(root, sharedId).writeText(
                                JSONObject()
                                    .put("generation", from)
                                    .put("peerName", data.optString("peerName", route.getString("deviceId").take(8)))
                                    .put("peerDeviceId", route.getString("deviceId"))
                                    .toString(),
                            )
                        }
                    }
                    JSONObject().put("offer", offer).put("bytes", "").toString()
                } else {
                    "null"
                }
            } else {
                val size = offer.getLong("size")
                require(offset < size && offset % BLOCK_SIZE == 0L) { "Invalid block offset" }
                val len = minOf(BLOCK_SIZE.toLong(), size - offset).toInt()
                val buf = ByteArray(len)
                RandomAccessFile(zipFile(root, sharedId), "r").use { raf ->
                    raf.seek(offset)
                    raf.readFully(buf)
                }
                JSONObject()
                    .put("offer", offer)
                    .put("bytes", Base64.getEncoder().encodeToString(buf))
                    .toString()
            }
        }

        val localId = runCatching { cfg.pairingId() }.getOrNull().orEmpty().ifBlank { cfg.optString("deviceId") }
        val signer = SyncClient("127.0.0.1:${SyncCategory.port}", cfg.optString("passphrase", ""), version, localId, SyncProtocol.ASCENDING)
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val aad = (listOf(
            route.getString("sharedId"),
            route.getString("deviceId"),
            route.getString("targetId"),
            route.getString("inviteId"),
            challenge,
        ).map(ContentChecks::quote) + offset.toString() + (from?.let(ContentChecks::quote) ?: "null"))
            .joinToString(",", "[", "]")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(signer.restoreKey(), "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        val sealed = cipher.doFinal(blockJson.toByteArray(Charsets.UTF_8))
        val bodyBytes = sealed.copyOfRange(0, sealed.size - 16)
        val tagBytes = sealed.copyOfRange(sealed.size - 16, sealed.size)
        return JSONObject()
            .put("iv", Base64.getEncoder().encodeToString(iv))
            .put("tag", Base64.getEncoder().encodeToString(tagBytes))
            .put("body", Base64.getEncoder().encodeToString(bodyBytes))
    }
}
