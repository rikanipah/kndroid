package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * 挂载库共享动作薄适配：仅复用 [NativeSyncOps] 的本地设备/配置视图与 [ShareInvites] 的共享记录，
 * 不新造共享业务逻辑。投递沿用 [SyncClient.shareDecision]，失败保留 `queued=true` 等待重试。
 */
internal object MountedShareActions {

    private fun peerAddressList(peer: JSONObject): List<String> {
        val out = LinkedHashSet<String>()
        val last = peer.optString("lastAddress", "").trim()
        if (last.isNotEmpty()) out.add(last)
        val arr = peer.optJSONArray("addresses")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val a = arr.optString(i, "").trim()
                if (a.isNotEmpty()) out.add(a)
            }
        }
        val single = peer.optString("address", "").trim()
        if (single.isNotEmpty()) out.add(single)
        return out.toList()
    }

    private fun localId(cfg: JSONObject): String =
        runCatching { cfg.pairingId() }.getOrNull().orEmpty().trim().lowercase().ifEmpty {
            cfg.optString("pairingId", cfg.optString("deviceId")).trim().lowercase()
        }

    private fun activePeer(cfg: JSONObject, deviceId: String): JSONObject {
        val peers = cfg.optJSONArray("peers") ?: JSONArray()
        val target = deviceId.trim().lowercase()
        return (0 until peers.length()).mapNotNull { peers.optJSONObject(it) }
            .firstOrNull { it.optString("deviceId").equals(target, ignoreCase = true) && !it.optBoolean("paused") }
            ?: error("目标设备未配对或已暂停。")
    }

    private fun checkReady(cfg: JSONObject, current: () -> Boolean) {
        check(current()) { "资料库已切换。" }
        check(cfg.optBoolean("enabled", false)) { "请先点击「恢复同步」。" }
        check(!cfg.optBoolean("libraryPaused", false)) { "资料库同步已暂停。" }
        check(cfg.optBoolean("librarySyncEnabled", true)) { "当前资料库已移出同步。" }
    }

    private fun deliverBestEffort(root: File, version: String, cfg: JSONObject, row: JSONObject, current: () -> Boolean) {
        val peer = runCatching { activePeer(cfg, row.getString("targetId")) }.getOrNull() ?: return
        for (addr in peerAddressList(peer)) {
            if (!current()) return
            val client = SyncClient(addr, cfg.optString("passphrase"), version, localId(cfg), SyncProtocol.ASCENDING)
            if (runCatching { ShareInvites(root).deliver(client, row, current) }.isSuccess) return
        }
    }

    /**
     * 执行挂载库的共享邀请发起、撤销、待投递重试，以及接收邀请的接受或拒绝。
     * 失败一律抛出，投递失败保留 `queued=true` 等待重试，不能误报为已接受。
     */
    internal fun mountedShareAction(
        root: File,
        version: String,
        cfg: JSONObject,
        sharedId: String,
        request: JSONObject,
        createSharedLibrary: ((String, String) -> String)? = null,
        current: () -> Boolean,
        activeLibraryId: String = sharedId,
    ) {
        check(current()) { "资料库已切换。" }
        check(sharedId.isNotBlank()) { "当前资料库缺少共享标识。" }
        val local = localId(cfg)
        check(local.isNotEmpty()) { "本机设备标识无效。" }
        val invites = ShareInvites(root)
        when (request.optString("action", "").trim().lowercase()) {
            "invite" -> {
                checkReady(cfg, current)
                // 本次会话仅核验了当前库的开关和身份。
                val targetSharedId = request.optString("sharedId", "").trim().ifBlank { sharedId }
                check(targetSharedId == sharedId) { "请切换到目标资料库后再共享。" }
                val targetId = request.optString("deviceId", "").trim().lowercase()
                check(targetId.isNotEmpty() && targetId != local) { "目标设备无效。" }
                val peer = activePeer(cfg, targetId)
                val addr = peerAddressList(peer).firstOrNull() ?: error("目标设备缺少有效地址。")
                val name = request.optString("name", "").trim().ifBlank { "共享资料库" }
                check(current()) { "资料库已切换。" }
                val row = invites.invite(local, targetId, addr, targetSharedId, name)
                deliverBestEffort(root, version, cfg, row, current)
            }
            "revoke" -> {
                val inviteId = request.optString("inviteId", "").trim()
                val validId = runCatching { UUID.fromString(inviteId).toString() == inviteId }.getOrDefault(false)
                check(validId) { "共享邀请标识无效。" }
                val row = invites.find(inviteId) ?: error("共享记录不存在。")
                check(row.getString("deviceId") == local && row.getString("sharedId") == sharedId) {
                    "只能撤销当前资料库的共享授权。"
                }
                // 对齐 NativeSyncOps：优先当前可用地址，缺失才回退记录旧地址，绝不写空地址。
                val addr = runCatching { activePeer(cfg, row.getString("targetId")) }
                    .getOrNull()?.let { peerAddressList(it).firstOrNull() }
                    ?: row.optString("address", "").trim()
                check(addr.isNotEmpty()) { "无法撤销：缺少可用投递地址。" }
                check(current()) { "资料库已切换。" }
                invites.decide(row, addr, "revoked")
                // 暂停不阻止撤销本机权限，但不允许联网投递。
                if (!cfg.optBoolean("enabled") || cfg.optBoolean("libraryPaused") || !cfg.optBoolean("librarySyncEnabled", true)) return
                deliverBestEffort(root, version, cfg, invites.find(inviteId) ?: row, current)
            }
            "retry" -> {
                checkReady(cfg, current)
                val all = invites.list(local)
                for (i in 0 until all.length()) {
                    if (!current()) return
                    val row = all.getJSONObject(i)
                    // 对齐 NativeSyncOps 与界面：重试发送设备全部待投递共享记录。
                    if (row.optBoolean("queued")) deliverBestEffort(root, version, cfg, row, current)
                }
            }
            "accept" -> {
                check(cfg.optBoolean("enabled", false)) { "请先点击「恢复同步」。" }
                val inviteId = request.optString("inviteId", "").trim()
                val validId = runCatching { UUID.fromString(inviteId).toString() == inviteId }.getOrDefault(false)
                check(validId) { "共享邀请标识无效。" }
                val row = invites.find(inviteId) ?: error("共享邀请已失效或已处理。")
                check(row.getString("deviceId") == local && row.optString("direction") == "in" &&
                    row.optString("status") == "pending") { "共享邀请已失效或已处理。" }
                val targetSharedId = row.getString("sharedId")
                val existingId = request.optString("existingId", "").trim()
                val linkedCurrent = existingId.isNotEmpty() && existingId == activeLibraryId && sharedId == targetSharedId
                if (existingId.isNotEmpty()) {
                    check((existingId == targetSharedId || linkedCurrent) && sharedId == targetSharedId) { "只能接受并关联标识一致的现有资料库。" }
                }
                if (!linkedCurrent) {
                    val create = checkNotNull(createSharedLibrary) { "当前环境不支持新建共享资料库。" }
                    val name = request.optString("name", row.optString("name", "共享资料库")).trim().ifBlank { "共享资料库" }
                    check(create(targetSharedId, name) == targetSharedId) { "共享资料库登记无效。" }
                }
                check(current()) { "资料库已切换。" }
                invites.decide(row, row.getString("address"), "accepted")
                deliverBestEffort(root, version, cfg, invites.find(inviteId) ?: row, current)
            }
            "reject" -> {
                val inviteId = request.optString("inviteId", "").trim()
                val validId = runCatching { UUID.fromString(inviteId).toString() == inviteId }.getOrDefault(false)
                check(validId) { "共享邀请标识无效。" }
                val row = invites.find(inviteId) ?: error("共享邀请已失效或已处理。")
                check(row.getString("deviceId") == local && row.optString("direction") == "in" &&
                    row.optString("status") == "pending") { "共享邀请已失效或已处理。" }
                invites.decide(row, row.getString("address"), "rejected")
                if (cfg.optBoolean("enabled", false)) deliverBestEffort(root, version, cfg, invites.find(inviteId) ?: row, current)
            }
            else -> error("无效的共享操作。")
        }
    }
}
