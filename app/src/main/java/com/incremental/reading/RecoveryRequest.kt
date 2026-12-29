package com.incremental.reading

import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

internal fun JSONObject.peerAddressesForTarget(targetId: String?): List<String> {
    val groups = getJSONArray("peers")
    val tid = targetId?.trim()?.lowercase().orEmpty()
    val peer = if (tid.isNotEmpty()) {
        (0 until groups.length()).mapNotNull { groups.optJSONObject(it) }
            .firstOrNull { it.optString("deviceId", "").trim().lowercase() == tid }
    } else null
    val chosen = peer ?: run {
        check(groups.length() == 1) { "当前仅支持一个桌面设备。" }
        groups.getJSONObject(0)
    }
    val out = LinkedHashSet<String>()
    val last = chosen.optString("lastAddress", "").trim()
    if (last.isNotEmpty()) out.add(last)
    val addresses = chosen.optJSONArray("addresses")
    if (addresses != null) {
        for (i in 0 until addresses.length()) {
            val a = addresses.optString(i, "").trim()
            if (a.isNotEmpty()) out.add(a)
        }
    }
    val single = chosen.optString("address", "").trim()
    if (single.isNotEmpty()) out.add(single)
    check(out.isNotEmpty()) { "当前桌面设备缺少有效地址。" }
    return out.toList()
}

internal fun JSONObject.singleDesktopAddresses(): List<String> = peerAddressesForTarget(null)

internal fun JSONObject.singleDesktop(): String = singleDesktopAddresses().first()

/** 同一进程里，换库后旧 WebView 持有的快照不得再写回。 */
internal class LibraryPage : AutoCloseable {
    private val opened = generation
    @Volatile private var closed = false
    init { pages.incrementAndGet() }

    fun current() = !closed && opened === generation
    fun alone() = current() && pages.get() == 1

    fun <T> access(action: () -> T): T = synchronized(LibraryAccess) {
        check(current()) { "资料库已更换，请重新打开页面。" }
        action()
    }

    @Synchronized override fun close() {
        if (!closed) {
            closed = true
            pages.decrementAndGet()
        }
    }

    companion object {
        private val pages = AtomicInteger()
        @Volatile private var generation = Any()
        fun replaced() { generation = Any() }
    }
}

/** 原生确认框绑定当时的库、连接、邀请和待发内容。网页不传路径、地址或口令。 */
internal class RecoveryRequest private constructor(
    private val db: Db, private val dir: File, private val page: LibraryPage,
    private val config: String, private val binding: String?, private val snapshotDigest: String,
    private val pending: Map<String, String>, private val grant: JSONObject,
    private val expectedGeneration: String?, private val expectedDigest: String?, private val expectedPeerDeviceId: String?
) {
    val name = grant.getString("name")
    val address = grant.getString("address")
    val count = pending.size

    fun install(
        version: String,
        ready: () -> Boolean,
        onProgress: RecoveryProgress = { _, _, _ -> },
        invalidatePage: Boolean = true,
    ): String = page.access {
        check(page.alone() && ready() && db.loadSyncConfig().toString() == config &&
            db.getKv("desktop_restore") == binding && snapshotHash(db) == snapshotDigest &&
            queue(db) == pending) { "资料库或编辑状态已变化，请重新确认。" }
        val cfg = JSONObject(config)
        val invites = ShareInvites(dir)
        val local = cfg.pairingId()
        val prior = binding?.let { JSONObject(it) }
        val client = SyncClient(address, cfg.optString("passphrase", ""), version, local, SyncProtocol.ASCENDING)
        val transfer = RestoreTransfer(client, grant.getString("sharedId"), local, grant.getString("targetId"),
            grant.getString("inviteId"), prior?.getString("generation"), {
            check(page.alone() && ready()) { "页面已变化，已停止回溯。" }
            invites.requireActive(grant, address)
        }, expectedGeneration, expectedDigest, expectedPeerDeviceId)
        checkNotNull(transfer.install(db, dir, { page.alone() && ready() }, onProgress, invalidatePage)) { "桌面没有可应用的回溯快照。" }
    }

    companion object {
        private fun queue(db: Db) = db.pendingOps().associate { it.first to it.second.toString() }

        internal fun snapshotHash(db: Db): String {
            val raw = checkNotNull(db.getKv("library_snapshot"))
            val md = MessageDigest.getInstance("SHA-256")
            val chunk = 65536
            var i = 0
            while (i < raw.length) {
                val end = minOf(i + chunk, raw.length)
                md.update(raw.substring(i, end).toByteArray(Charsets.UTF_8))
                i = end
            }
            return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }

        private val hash = Regex("[a-f0-9]{64}")
        private fun isUuid(value: String?) =
            value != null && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

        private data class Selection(val generation: String, val digest: String, val peer: String)

        private fun parseSelection(raw: String): Selection {
            val fields = Regex("\"([A-Za-z]+)\"\\s*:\\s*\"([^\"]+)\"").findAll(raw)
                .associate { it.groupValues[1] to it.groupValues[2] }
            val generation = fields["generation"]
            val digest = fields["digest"]
            val peer = fields["peerDeviceId"]
            check(!generation.isNullOrBlank() && !digest.isNullOrBlank() && !peer.isNullOrBlank()) {
                "所选对端基准信息不完整，请重新核对。"
            }
            return Selection(generation, digest, peer)
        }

        fun selectionSummary(raw: String?): Pair<String, String>? =
            raw?.let { parseSelection(it) }?.let { it.peer to it.generation }

        fun prepare(db: Db, dir: File, page: LibraryPage, selectionJson: String? = null): RecoveryRequest = page.access {
            val selection = selectionJson?.let { parseSelection(it) }
            check(page.alone() && db.getKv("local_recovery_hold") == null) { "请先核对其他页面和本机恢复记录。" }
            RecoveryStore(dir).checkDrafts()
            val cfg = db.loadSyncConfig()
            val config = cfg.toString()
            val prior = db.getKv("desktop_restore")
            val bound = prior?.let { JSONObject(it) }
            val pendingRoute = db.getKv("pending_share_route")?.let { runCatching { JSONObject(it) }.getOrNull() }
            val sharedIdentity = db.getKv("shared_identity")?.trim().orEmpty().ifBlank {
                bound?.optJSONObject("route")?.optString("sharedId").orEmpty().ifBlank { bound?.optString("forceSharedId").orEmpty() }
            }
            val invites = ShareInvites(dir)
            val localId = cfg.pairingId()
            val activeGrants = if (sharedIdentity.isNotBlank()) invites.activeForLibrary(localId, sharedIdentity) else emptyList()
            val expectedGeneration = selection?.generation
            val expectedDigest = selection?.digest
            val expectedPeer = selection?.peer
            if (selection != null) {
                check(expectedGeneration != null && hash.matches(expectedGeneration) &&
                    expectedDigest != null && hash.matches(expectedDigest) && isUuid(expectedPeer)) {
                    "确认的基准信息无效，请重新核对。"
                }
                val peers = cfg.optJSONArray("peers")
                check(peers != null && (0 until peers.length()).any {
                    val device = peers.optJSONObject(it)
                    device != null && !device.optBoolean("paused") &&
                        device.optString("deviceId").trim().equals(expectedPeer, ignoreCase = true)
                }) { "所选桌面设备未配对或已暂停，请重新核对。" }
            }
            val targetId = expectedPeer ?: bound?.optJSONObject("route")?.optString("targetId")?.ifBlank { null }
                ?: pendingRoute?.optString("targetId")?.ifBlank { null }
                ?: activeGrants.firstOrNull()?.optString("targetId")?.ifBlank { null }
            val allAddrs = cfg.peerAddressesForTarget(targetId)
            val blocked = cfg.optString("restoreBlockedAddress", "")
            val peer = if (blocked in allAddrs) blocked else allAddrs.first()
            check((selection != null || blocked in allAddrs || (prior == null && blocked.isEmpty())) &&
                cfg.get("enabled") == true) {
                "请先核对同步设置与桌面回溯状态。"
            }
            check(selection != null || bound == null || bound.optString("address") in allAddrs || bound.has("route"))
            val grant = if (expectedPeer != null) {
                activeGrants.singleOrNull { it.optString("targetId").equals(expectedPeer, ignoreCase = true) }
                    ?.let { JSONObject(it.toString()).put("address", peer) }
                    ?: throw IllegalStateException("所选设备缺少已确认的资料库共享授权，请重新核对。")
            } else {
                bound?.optJSONObject("route")?.let { invites.approved(localId, peer, it) }
                    ?: activeGrants.firstOrNull()?.let { JSONObject(it.toString()).put("address", peer) }
                    ?: invites.approved(localId, peer, null)
            }
            if (selection != null) ForceLineage.priorCounts(bound, grant, expectedPeer)
            RecoveryRequest(db, dir, page, config, prior, snapshotHash(db), queue(db), grant,
                expectedGeneration, expectedDigest, expectedPeer)
        }
    }
}
