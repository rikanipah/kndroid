package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 挂载库单对端同步回合：按桌面 `runSyncWithPeer` 顺序完成
 * 配对/健康预检 → 本机事件索引 → `/sync/ping` → 事件流拉取/应用/游标 → 导出/推送 → 设置交换。
 * 网络、游标与回执安全由 [SyncClient] / [MountedSyncTransport] 负责；本类只做地址回退与身份选择。
 */
internal class MountedSyncRunner(
    private val version: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val storage: (op: String, args: JSONObject, session: String) -> Any,
    private val discovered: (String) -> Pair<List<String>, Long>,
    private val session: () -> String,
    private val invites: ShareInvites? = null,
    private val sharedId: String? = null,
    private val gapSink: ((String, MountedContentExchange.ContentGapFields) -> Unit)? = null,
) {
    fun syncPeer(
        cfg: JSONObject,
        peer: JSONObject,
        localId: String,
        sessionId: String,
        progress: (Int) -> Unit = {},
    ): MountedSyncTransport.Outcome {
        val pid = peer.optString("deviceId", "").trim().lowercase()
        val route = invites?.let { book ->
            val grant = book.isLibrarySharedWith(localId, checkNotNull(sharedId), pid)
                ?: error("没有已授权共享且未暂停的设备。")
            JSONObject().apply {
                for (key in listOf("inviteId", "sharedId", "deviceId", "targetId")) put(key, grant.getString(key))
            }.also { book.requireActive(it) }
        }
        check(!cfg.optBoolean("invalidGeneration")) { "本机恢复代次无效，已停止同步。" }
        val generation = cfg.opt("restoreGeneration") as? String
        val candidates = candidates(peer, pid)
        check(candidates.isNotEmpty()) { "对端设备缺少有效地址。" }
        val passphrase = cfg.optString("passphrase", "")
        val deviceName = cfg.optString("deviceName", "安卓手机")
        var lastError: Exception? = null
        for (address in candidates) {
            try {
                check(session() == sessionId) { "资料库已切换，请重新打开页面。" }
                val client = SyncClient(
                    address, passphrase, version, localId, SyncProtocol.ASCENDING,
                    connectTimeoutMs = 4500, invites = invites, sharedRoute = route,
                )
                val transport = MountedSyncTransport(
                    post = { path, body ->
                        check(session() == sessionId) { "资料库已切换，请重新打开页面。" }
                        client.post(path, body)
                    },
                    storage = { op, args ->
                        check(session() == sessionId) { "资料库已切换，请重新打开页面。" }
                        storage(op, JSONObject(args.toString()).put("storageSession", sessionId), sessionId)
                    },
                    identity = MountedSyncTransport.Identity(
                        deviceId = localId,
                        version = version,
                        scale = SyncProtocol.ASCENDING,
                        peer = address,
                        deviceName = deviceName,
                        expectedPeerId = pid.ifBlank { null },
                        restoreGeneration = generation,
                    ),
                    verifyPeer = {
                        check(session() == sessionId) { "资料库已切换，请重新打开页面。" }
                        if (route != null) client.verifyDevice(route) else verifyPeer(client, pid)
                    },
                    clock = clock,
                    gapSink = gapSink?.let { sink -> { fields -> sink(pid, fields) } },
                )
                progress(1)
                val outcome = transport.round()
                check(session() == sessionId) { "资料库已切换，请重新打开页面。" }
                peer.put("lastAddress", address)
                // 同步成功后尽力通知对端反拉；会话已切换则跳过，通知失败不影响本轮成功结果。
                runCatching {
                    if (session() == sessionId) client.notifyPeer(deviceName, cfg.optInt("port", SyncCategory.port))
                }
                progress(3)
                return outcome
            } catch (restore: RestoreRequired) {
                throw restore
            } catch (mismatch: DeviceMismatch) {
                throw mismatch
            } catch (err: Exception) {
                lastError = err
                if (err is IllegalStateException) break
            }
        }
        throw lastError ?: IllegalStateException("对端地址不可用。")
    }

    private fun verifyPeer(client: SyncClient, pid: String) {
        if (pid.isEmpty()) {
            client.probeHealth()
            return
        }
        val uuid = runCatching { UUID.fromString(pid).toString() == pid }.getOrDefault(false)
        if (uuid) client.verifyDesktop(pid) else client.probeHealth(pid)
    }

    private fun candidates(peer: JSONObject, pid: String): List<String> {
        val configured = LinkedHashSet<String>()
        val last = peer.optString("lastAddress", "").trim()
        if (last.isNotEmpty()) configured.add(last)
        val arr = peer.optJSONArray("addresses")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val value = arr.optString(i, "").trim()
                if (value.isNotEmpty()) configured.add(value)
            }
        }
        val single = peer.optString("address", "").trim()
        if (single.isNotEmpty()) configured.add(single)
        val base = configured.toList()
        if (pid.isEmpty()) return base
        val (found, seenAt) = discovered(pid)
        if (found.isEmpty()) return base
        val extra = found.filter { it.isNotBlank() && it !in configured }
        if (extra.isEmpty()) return base
        val fresh = clock() - seenAt <= LanSyncHelper.ANNOUNCE_TTL_MS
        return if (fresh) extra + base else base + extra
    }
}
