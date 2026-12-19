package com.incremental.reading

import org.json.JSONObject
import java.io.File

/** 先逐台探测，再开始交换。回溯中断整轮，不能当作普通断线改走备用地址。 */
internal fun Db.runMobileSync(
    cfg: JSONObject, installedVersion: String, full: Boolean, assets: PrivateAssets,
    savedOriginal: ((String) -> Pair<File, String>)?, indexDownloaded: (String) -> Unit
): String? = synchronized(LibraryAccess) {
    if (getKv("local_recovery_hold") != null) {
        cfg.put("enabled", false).put("connected", false)
        saveSyncConfig(cfg)
        return "本机资料库已回退，须先核对整库恢复记录。旧待发记录未发送。"
    }
    val binding = getKv("desktop_restore")?.let { JSONObject(it) }
    val db = this
    val peers = cfg.getJSONArray("peers")
    check(peers.length() > 0 && cfg.getBoolean("enabled"))
    val passphrase = cfg.optString("passphrase", "")
    val confirmed = mutableListOf<SyncClient>()
    var pulled = 0
    var lastError = "对端地址不可用。"
    fun failed() { cfg.put("failures", cfg.optInt("failures", 0) + 1) }
    fun connect(address: String): SyncClient {
        if (binding == null) assets.invites.requireUnmanaged(address)
        val id = if (binding == null) cfg.getString("deviceId") else cfg.pairingId()
        val client = SyncClient(address, passphrase, installedVersion, id, syncPriorityScale(), binding, assets.invites)
        client.assertClockAligned()
        return client
    }
    cfg.put("connected", false)
    try {
        val groups = (0 until peers.length()).map { i ->
            val addresses = peers.getJSONObject(i).optJSONArray("addresses")
            if (addresses == null) return@map emptyList<String>()
            (0 until addresses.length()).map { addresses.optString(it, "").trim() }
                .filter { it.isNotEmpty() }.distinct()
        }
        // 发生过代次冲突时，离线、删除配置、普通/全量切换都不是恢复成功的凭据。
        val blocked = cfg.optString("restoreBlockedAddress", "")
        if (blocked.isNotEmpty()) {
            if (groups.none { blocked in it }) throw RestoreRequired(blocked)
            try { connect(blocked) } catch (_: Exception) { throw RestoreRequired(blocked) }
            cfg.remove("restoreBlockedAddress")
        }
        val ready = groups.map { addresses ->
            var first: Pair<SyncClient, List<String>>? = null
            for ((index, address) in addresses.withIndex()) {
                try {
                    first = connect(address) to addresses.drop(index + 1)
                    break
                } catch (restore: RestoreRequired) {
                    throw restore
                } catch (err: Exception) {
                    lastError = err.message ?: err.javaClass.simpleName
                }
            }
            first
        }
        val pending = pendingOps()
        fun exchange(client: SyncClient, last: Boolean): Int {
            // 先检查完整版本图和本地内容，避免已知冲突时推送评分。
            fun prepare(uploads: Boolean) = db.prepareContent(client.pullContentVersions(), uploads) { id ->
                assets.receive(id, client::readAssetChunk)
                indexDownloaded(id)
            }
            val initial = prepare(savedOriginal != null)
            val profiles = if (binding?.has("deckProfiles") == true) {
                RestoredSettings.pull(client, JSONObject(initial.snapshot), binding)
            } else null
            if (binding != null) {
                val snapshot = JSONObject(initial.snapshot)
                SystemTree.checkLocal(snapshot, binding)
                RelationAnchor.validate(snapshot, binding)
                PrerequisiteAnchors.validate(snapshot, binding)
            }
            val prepared = if (initial.uploads.isEmpty()) initial else {
                val originals = checkNotNull(savedOriginal)
                val receipts = initial.uploads.associate { item ->
                    check(db.loadSnapshot() == initial.snapshot) { "上传期间卡片已变化，请重试。" }
                    item.node to item.send(originals, client::uploadAttachment)
                }
                val confirmed = prepare(false)
                check(confirmed.snapshot == initial.snapshot && receipts.all { (node, id) ->
                    confirmed.plans.any { it.head.node == node && it.head.id == id && !it.update }
                }) { "附件正文未完成核对，请重试。" }
                confirmed
            }
            if (binding != null && binding.has("deckTitles")) {
                DeckRename.checkLocal(JSONObject(prepared.snapshot), binding)
            }
            val fetchedOps = client.exchange(pending.map { it.second }, db.knownOpIds(), prepared.snapshot, prepared.plans, profiles) { batch ->
                db.checkBeforePush(prepared, batch)
            }

            // 所有对端都确认后才清待发。地址仅为同一对端的备用连接。
            client.checkGrant()
            db.commitSync(pending, prepared, fetchedOps, last, profiles)

            return fetchedOps.size
        }
        for (group in ready) {
            if (group == null) {
                failed()
                continue
            }
            val (primary, fallback) = group
            var success = false
            for (index in -1 until fallback.size) {
                try {
                    val client = if (index < 0) primary else connect(fallback[index])
                    pulled += exchange(client, confirmed.size + 1 == groups.size)
                    confirmed.add(client)
                    success = true
                    break
                } catch (restore: RestoreRequired) {
                    throw restore
                } catch (err: Exception) {
                    lastError = err.message ?: err.javaClass.simpleName
                }
            }
            if (!success) failed()
        }
        if (confirmed.size == groups.size) {
            if (full) cleanDownloadedAssets(assets, confirmed.map { it::unusedCache })
            cfg.put("connected", true)
            cfg.put("lastOk", System.currentTimeMillis())
            cfg.put("pulled", cfg.optInt("pulled", 0) + pulled)
            cfg.put("pushed", cfg.optInt("pushed", 0) + pending.size * confirmed.size)
        }
    } catch (restore: RestoreRequired) {
        cfg.put("restoreBlockedAddress", restore.address)
        failed()
        saveSyncConfig(cfg)
        return restore.message
    }
    saveSyncConfig(cfg)
    return if (cfg.getBoolean("connected")) null else "同步未完成（${confirmed.size}/${peers.length()}）：$lastError"
}
