package com.incremental.reading

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
/** 同步配置、对端探测、增量/强同步执行、共享邀请与冲突裁决业务处理器。 */
internal class NativeSyncOps(
    private val page: LibraryPage,
    private val currentDb: () -> Db,
    private val reopenDb: () -> Unit,
    private val libraries: LibraryRegistry,
    private val installedVersion: String,
    private val assets: PrivateAssets,
    private val images: CardImages?,
    private val pairs: PairControl,
    private val noBackupDir: File,
    private val pickerProvider: () -> FolderPicker?,
    private val syncReceipts: SharedPreferences,
    private val notifyProgress: (Int) -> Unit,
    private val publish: () -> Unit,
    private val scheduler: SyncScheduler? = null,
    private val notifyForceProgress: (String, String, Int) -> Unit = { _, _, _ -> },
) {
    private val db: Db get() = currentDb()
    private val multiLib = MultiLibrarySync(
        libraries, currentDb, installedVersion, assets, images, pairs, noBackupDir, syncReceipts,
        notifyProgress, publish, { full -> executeSyncRound(full).let { it.error to it.reloaded } }, ::fastAssetCount,
    )
    private val startedAtMs: Long = System.currentTimeMillis()
    private val gapStore = GapSummaryStore(
        noBackupDir,
        gapCall = { op, args -> RustSyncHost.call(op, args.toString()).let(::JSONObject) },
    )
    @Volatile private var cachedAssetCountAt = 0L; @Volatile private var cachedAssetCount = 0L
    @Volatile private var cachedSnapKey = ""
    @Volatile private var cachedSnapCards = 0L
    // 启动先缓存同步视图：后台自动同步持锁做网络交换时，同步页仍能立即渲染而不是卡在加载中。
    @Volatile private var cachedStatus: String? = runCatching { JSONObject().put("sync", publicSyncView(db.loadSyncConfig())).toString() }.getOrNull()
    fun syncStatus(): String = cachedStatus ?: page.access { JSONObject().put("sync", publicSyncView(db.loadSyncConfig())).toString() }
    fun syncSaveConfig(json: String): String = page.access {
        val body = JSONObject(json)
        val cfg = db.loadSyncConfig()
        if (body.has("enabled")) {
            val en = body.optBoolean("enabled", false)
            cfg.put("enabled", en)
            if (!en) cfg.put("connected", false)
        }
        if (body.has("port")) cfg.put("port", body.optInt("port", SyncCategory.port).coerceIn(1024, 65535))
        if (body.has("deviceName")) {
            val name = body.optString("deviceName", "").trim()
            cfg.put("deviceName", if (name.isEmpty()) "安卓手机" else name)
        }
        if (body.has("passphrase")) cfg.put("passphrase", body.optString("passphrase", ""))
        if (body.has("peers") && !body.isNull("peers")) cfg.put("peers", body.getJSONArray("peers"))
        if (body.has("libraryGroup")) cfg.put("libraryGroup", body.optString("libraryGroup", "").trim())
        if (body.has("libraryPath")) {
            val raw = body.optString("libraryPath", "").trim()
            if (raw.isNotEmpty()) {
                val active = libraries.activeEntry()
                check(body.optString("libraryId") == active.id && db.databaseName == active.dbName) {
                    "资料库已切换，请重新打开设置。"
                }
                db.close()
                try {
                    libraries.manage("move", active.id, raw, true)
                } catch (e: Exception) {
                    db.close()
                    reopenDb()
                    return@access JSONObject().put("error", e.message ?: "移动资料库失败。").toString()
                }
                reopenDb()
            }
            cfg.remove("libraryPath")
        }
        if (body.has("libraryPaused")) cfg.put("libraryPaused", body.optBoolean("libraryPaused", false))
        if (body.has("librarySyncEnabled")) cfg.put("librarySyncEnabled", body.optBoolean("librarySyncEnabled", true))
        if (body.optBoolean("dismissRestore", false)) {
            cfg.remove("restoreBlockedAddress")
            cfg.put("connected", false)
        }
        val snapshotBefore = db.loadSyncConfig()
        try {
            if (body.has("pair")) {
                pairs.configure(cfg)
                pairs.command(cfg, body.getJSONObject("pair"))
                db.saveSyncConfig(cfg)
            } else {
                db.saveSyncConfig(cfg)
                pairs.configure(cfg)
            }
        } catch (e: Exception) {
            db.saveSyncConfig(snapshotBefore)
            runCatching { pairs.configure(snapshotBefore) }
            return@access JSONObject().put("error", e.message ?: "连接失败").toString()
        }
        val activeAuto = cfg.optBoolean("enabled", false) && !cfg.optBoolean("libraryPaused", false) &&
            cfg.optBoolean("librarySyncEnabled", true)
        scheduler?.configure(activeAuto)
        JSONObject().put("sync", publicSyncView(cfg)).toString()
    }
    fun syncDiscoverLan(): String = page.access {
        val cfg = db.loadSyncConfig()
        JSONObject().put("peers", pairs.discover(cfg)).toString()
    }
    fun syncProbePeers(): String = page.access {
        val cfg = db.loadSyncConfig()
        JSONObject().put("results", LanSyncHelper.probePeers(cfg, installedVersion)).toString()
    }
    fun canAutoSync(): Boolean = runCatching {
        page.access {
            val cfg = db.loadSyncConfig()
            if (!cfg.optBoolean("enabled", false)) return@access false
            if (cfg.optBoolean("libraryPaused", false) || !cfg.optBoolean("librarySyncEnabled", true)) return@access false
            if (cfg.optString("restoreBlockedAddress").isNotBlank()) return@access false
            val peers = cfg.optJSONArray("peers") ?: return@access false
            (0 until peers.length()).any { !(peers.optJSONObject(it)?.optBoolean("paused") ?: true) }
        }
    }.getOrDefault(false)
    fun runAutoSync(): SyncScheduler.AutoSyncOutcome = page.access {
        val outcome = executeSyncRound(full = false)
        val offline = outcome.error != null && (outcome.error.contains("failed to connect") ||
            outcome.error.contains("timed out") || outcome.error.contains("不可用") || outcome.error.contains("EHOSTUNREACH"))
        SyncScheduler.AutoSyncOutcome(outcome.error == null, outcome.changed, outcome.reloaded, offline, outcome.error)
    }
    private data class RoundResult(val error: String?, val changed: Boolean, val reloaded: Boolean)
    private fun executeSyncRound(full: Boolean): RoundResult {
        val cfg = db.loadSyncConfig()
        if (!cfg.optBoolean("enabled", false)) return RoundResult("请先开启「启用同步」。", false, false)
        val peersArr = cfg.optJSONArray("peers") ?: JSONArray()
        if (peersArr.length() == 0) return RoundResult("请先至少添加一个对端设备。", false, false)
        val activeId = libraries.activeEntry().id
        val sharedId = runCatching { libraries.manage("identity", activeId, "").getString("id") }.getOrNull()
        val beforePull = cfg.optInt("pulled")
        val beforePush = cfg.optInt("pushed")
        val startedAt = System.currentTimeMillis()
        val wasPureEmpty = runCatching {
            ScaleStore.info(db).optLong("cardCount", 0L) == 0L &&
                fastSnapshotCardCount() == 0L &&
                db.pendingOps().isEmpty() &&
                db.getKv("desktop_restore") == null
        }.getOrDefault(false)
        // 关系型模式：同步前用关系表最新数据对账整库快照，让手机端新复习/新建卡/关系/历史进入同步范围
        var snapBefore = db.loadSnapshot()
        runCatching {
            val exported = ScaleStore.exportDb(db)
            if (!exported.isNullOrBlank() && exported != snapBefore) {
                images?.preserveReferences(exported)
                db.saveSnapshot(exported)
                snapBefore = exported
            }
        }
        val snapBeforeSig = snapBefore.length to snapBefore.hashCode()
        var changed = false
        var autoRestored = false
        val localId = runCatching { cfg.pairingId() }.getOrNull().orEmpty().ifBlank { cfg.optString("deviceId") }
        var error = try {
            db.runMobileSync(
                cfg, installedVersion, full, assets,
                images?.let { it::savedOriginal }, { id -> images?.indexDownloaded(id) }, null, sharedId,
                lanDiscovery = { pid -> pairs.discoveredAddresses(pid) to pairs.discoveredLastSeenAt(pid) },
                onContentGapEvidence = if (sharedId.isNullOrBlank() || localId.isBlank()) null else { peerId, evidence ->
                    runCatching {
                        gapStore.recordContentGap(
                            sharedId, localId, peerId,
                            MountedContentExchange.ContentGapFields(
                                evidence.peerIndexId, evidence.peerIds,
                                evidence.receivedIds, evidence.appliedIds,
                            ),
                        )
                    }
                },
                progress = { step -> notifyProgress(step) },
            )
        } catch (e: Exception) {
            e.message ?: "同步未完成"
        }
        if (error != null && wasPureEmpty && ("回溯" in error || "恢复记录" in error || "缺少共同" in error)) {
            val pulled = runCatching {
                RecoveryRequest.prepare(db, noBackupDir, page).install(installedVersion, { page.alone() }, invalidatePage = false)
            }
            if (pulled.isSuccess) {
                error = null
                changed = true
                autoRestored = true
            }
        }
        val elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
        val down = cfg.optInt("pulled") - beforePull
        val up = cfg.optInt("pushed") - beforePush
        val snapAfter = if (error == null) db.loadSnapshot() else snapBefore
        val snapChanged = autoRestored ||
            (snapAfter.length to snapAfter.hashCode()) != snapBeforeSig ||
            snapAfter != snapBefore
        changed = changed || snapChanged || down > 0 || up > 0
        if (error == null && snapChanged) runCatching { ScaleStore.rebuildFromSnapshot(db) }
        val peer = if (error == null) cfg.optString("lastOkPeer") else
            if (peersArr.length() == 1) peersArr.getJSONObject(0).optString("name") else "本次扫描"
        val message = error ?: when {
            autoRestored -> "纯空库首次同步已自动拉取完整基线"
            down > 0 || up > 0 -> "拉取 $down 条 / 推送 $up 条"
            changed -> "已同步变更"
            else -> "检查完成，无需同步"
        }
        if (sharedId != null) syncReceipts.logEvent(
            sharedId, peer, System.currentTimeMillis(), error, changed && error == null, message, down, up, elapsedMs
        )
        publish()
        return RoundResult(error, changed, autoRestored)
    }
    fun syncRun(full: Boolean): String = page.access {
        scheduler?.enterManualRun()
        val res = executeSyncRound(full)
        val offline = res.error != null && (res.error.contains("failed to connect") || res.error.contains("timed out"))
        scheduler?.exitManualRun(res.error, offline)
        if (res.error != null) return@access JSONObject().put("error", res.error).toString()
        JSONObject().put("sync", publicSyncView(db.loadSyncConfig())).put("reloaded", res.reloaded).toString()
    }

    fun syncManageLibrary(json: String): String = page.access {
        try {
            val res = multiLib.manage(JSONObject(json))
            if (!res.has("error") && !res.has("content")) {
                res.put("sync", publicSyncView(db.loadSyncConfig()))
            }
            res.toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "资料库操作失败").toString()
        }
    }

    fun syncConflictsList(): String = page.access { SyncConflicts.list(db).toString() }

    fun syncConflictPeerHistory(json: String): String = page.access { MountedConflictPeerHistory.handle(json, installedVersion, { db.loadSyncConfig() }, { db.getKv("desktop_restore")?.let(::JSONObject) }, { libraries.manage("identity", libraries.activeEntry().id, "").getString("id") }, assets.invites) }

    fun syncResolveConflict(json: String): String = page.access {
        val (cfg, store) = SyncConflicts.resolve(db, JSONObject(json))
        publish()
        scheduler?.notifyLocalChange()
        JSONObject().put("ok", true).put("sync", publicSyncView(cfg)).put("conflicts", store).toString()
    }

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

    private fun deliverShareBestEffort(cfg: JSONObject, row: JSONObject) {
        if (!cfg.optBoolean("enabled", false)) return
        val local = runCatching { cfg.pairingId() }.getOrNull().orEmpty().trim().lowercase()
        if (local.isEmpty()) return
        val passphrase = cfg.optString("passphrase", "")
        val targetId = row.getString("targetId")
        val peers = cfg.optJSONArray("peers") ?: JSONArray()
        val peer = (0 until peers.length()).mapNotNull { peers.optJSONObject(it) }
            .firstOrNull { it.optString("deviceId").equals(targetId, ignoreCase = true) && !it.optBoolean("paused") }
            ?: return
        for (addr in peerAddressList(peer)) {
            val ok = runCatching {
                val client = SyncClient(addr, passphrase, installedVersion, local, SyncProtocol.ASCENDING)
                assets.invites.deliver(client, row)
            }.isSuccess
            if (ok) return
        }
    }

    fun syncShares(json: String): String = page.access {
        try {
            val cmd = JSONObject(json)
            val action = cmd.optString("action", "list").trim().lowercase()
            val cfg = db.loadSyncConfig()
            val local = runCatching { cfg.pairingId() }.getOrNull().orEmpty().trim().lowercase()
            check(local.isNotEmpty()) { "本机设备标识无效。" }
            when (action) {
                "list" -> {}
                "invite" -> {
                    check(cfg.optBoolean("enabled", false)) { "请先点击「恢复同步」。" }
                    val targetId = cmd.getString("deviceId").trim().lowercase()
                    val active = libraries.activeEntry()
                    val sharedId = cmd.optString("sharedId").trim().ifBlank {
                        libraries.manage("identity", active.id, "").getString("id")
                    }
                    val libName = cmd.optString("name").trim().ifBlank { active.name }
                    val peers = cfg.optJSONArray("peers") ?: JSONArray()
                    val peer = (0 until peers.length()).mapNotNull { peers.optJSONObject(it) }
                        .firstOrNull { it.optString("deviceId").equals(targetId, ignoreCase = true) && !it.optBoolean("paused") }
                        ?: error("目标设备未配对或已暂停。")
                    val addr = peerAddressList(peer).firstOrNull() ?: error("目标设备缺少有效地址。")
                    val row = assets.invites.invite(local, targetId, addr, sharedId, libName)
                    deliverShareBestEffort(cfg, row)
                }
                "accept" -> {
                    check(cfg.optBoolean("enabled", false)) { "请先点击「恢复同步」。" }
                    val inviteId = cmd.getString("inviteId")
                    val row = assets.invites.find(inviteId) ?: error("共享邀请已失效或已处理。")
                    val ticket = cmd.optString("ticket", "").trim()
                    val existingId = cmd.optString("existingId", "").trim()
                    val baseName = cmd.optString("name", row.optString("name", "共享资料库")).trim().ifBlank { "共享资料库" }
                    val targetSharedId = row.getString("sharedId")
                    if (existingId.isEmpty()) {
                        val existingNames = libraries.listJson().optJSONArray("libraries")?.let { arr ->
                            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name") }.toSet()
                        } ?: emptySet()
                        var finalName = baseName
                        var suffix = 1
                        while (finalName in existingNames) finalName = "$baseName (${suffix++})"
                        val initShared: (Db) -> Unit = { newDb ->
                            val newCfg = newDb.loadSyncConfig()
                            newCfg.put("passphrase", cfg.optString("passphrase", ""))
                                .put("port", cfg.optInt("port", SyncCategory.port))
                                .put("deviceName", cfg.optString("deviceName", "安卓设备"))
                                .put("peers", JSONArray(cfg.optJSONArray("peers")?.toString() ?: "[]"))
                                .put("enabled", false)
                            newDb.saveSyncConfig(newCfg)
                            val routeObj = JSONObject()
                                .put("sharedId", targetSharedId)
                                .put("deviceId", local)
                                .put("targetId", row.getString("targetId"))
                                .put("inviteId", inviteId)
                            newDb.setKv("shared_identity", targetSharedId)
                            newDb.setKv("pending_share_route", routeObj.toString())
                        }
                        if (ticket.isNotEmpty()) {
                            val fp = checkNotNull(pickerProvider()) { "目录选择器不可用。" }
                            libraries.createInFolder(fp.take(ticket), finalName, initShared)
                        } else {
                            libraries.create(finalName, activate = false, initialize = initShared)
                        }
                    }
                    assets.invites.decide(row, row.getString("address"), "accepted")
                    deliverShareBestEffort(cfg, assets.invites.find(inviteId) ?: row)
                }
                "reject" -> {
                    val inviteId = cmd.getString("inviteId")
                    val row = assets.invites.find(inviteId) ?: error("共享邀请已失效或已处理。")
                    assets.invites.decide(row, row.getString("address"), "rejected")
                    deliverShareBestEffort(cfg, assets.invites.find(inviteId) ?: row)
                }
                "revoke" -> {
                    val inviteId = cmd.getString("inviteId")
                    val row = assets.invites.find(inviteId) ?: error("共享记录不存在。")
                    assets.invites.decide(row, row.getString("address"), "revoked")
                    deliverShareBestEffort(cfg, assets.invites.find(inviteId) ?: row)
                }
                "retry" -> {
                    check(cfg.optBoolean("enabled", false)) { "请先点击「恢复同步」。" }
                    val all = assets.invites.list(local)
                    for (i in 0 until all.length()) {
                        val row = all.getJSONObject(i)
                        if (row.optBoolean("queued")) deliverShareBestEffort(cfg, row)
                    }
                }
                else -> error("无效的共享操作。")
            }
            JSONObject().put("sync", publicSyncView(cfg)).toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "共享操作失败").toString()
        }
    }

    fun syncInspectForce(): String = page.access {
        try {
            val cfg = db.loadSyncConfig()
            val sharedId = libraries.manage("identity", libraries.activeEntry().id, "").getString("id")
            ForceSyncHost.inspect(db, cfg, noBackupDir, installedVersion, sharedId).toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "无法检查强制同步状态").toString()
        }
    }

    private fun forceSyncOverrides(json: String): List<String> {
        if (json.isBlank()) return emptyList()
        val arr = JSONArray(json)
        return (0 until arr.length()).mapNotNull { arr.optString(it, "").trim().takeIf(String::isNotEmpty) }
    }

    fun syncExecuteForce(overrideJson: String): String = page.access {
        try {
            val cfg = db.loadSyncConfig()
            val active = libraries.activeEntry()
            val sharedId = libraries.manage("identity", active.id, "").getString("id")
            val overrides = forceSyncOverrides(overrideJson)
            val result = ForceSyncHost.execute(
                db, cfg, noBackupDir, installedVersion, active.name, sharedId,
                { id -> AssetPaths.findExisting(File(noBackupDir, "originals"), id)
                    ?: AssetPaths.findExisting(File(noBackupDir, "attachments"), id)
                    ?: File(noBackupDir, "attachments/$id") },
                overrides, notifyForceProgress,
            )
            result.put("sync", publicSyncView(cfg)).toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "强制同步失败").toString()
        }
    }

    private fun fastAssetCount(): Long {
        val now = System.currentTimeMillis()
        if (now - cachedAssetCountAt < 5_000L) return cachedAssetCount
        val metaCount = AssetMetaDb.forRoot(noBackupDir).count()
        val count = if (metaCount > 0L) {
            metaCount
        } else {
            val seen = HashSet<String>()
            for (sub in arrayOf("attachments", "originals")) {
                seen.addAll(AssetPaths.listAssetIds(File(noBackupDir, sub)))
            }
            seen.size.toLong()
        }
        cachedAssetCount = count
        cachedAssetCountAt = now
        return count
    }

    private fun fastSnapshotCardCount(): Long {
        val raw = db.loadSnapshot()
        val key = "${db.databaseName}:${raw.length}:${raw.hashCode()}"
        if (key == cachedSnapKey) return cachedSnapCards
        val n = JSONObject(raw).optJSONArray("cards")?.length()?.toLong() ?: 0L
        cachedSnapKey = key
        cachedSnapCards = n
        return n
    }

    fun publicSyncView(cfg: JSONObject): JSONObject {
        val active = libraries.activeEntry()
        val sharedId = runCatching { libraries.manage("identity", active.id, "").getString("id") }.getOrElse { active.id }
        val localId = runCatching { cfg.pairingId() }.getOrNull().orEmpty().ifBlank { cfg.optString("deviceId") }
        val shares = runCatching { assets.invites.list(localId) }.getOrElse { JSONArray() }
        val inventory = runCatching {
            val info = ScaleStore.info(db)
            val scaleCards = info.optLong("cardCount", 0L)
            val cards = if (scaleCards > 0L) scaleCards else fastSnapshotCardCount()
            JSONObject().put("cards", cards).put("assets", fastAssetCount())
        }.getOrNull()
        val view = JSONObject().apply {
            put("deviceId", cfg.optString("deviceId"))
            runCatching { cfg.pairingId() }.getOrNull()?.let { put("pairingId", it) }
            put("sharedId", sharedId)
            put("version", installedVersion)
            put("deviceName", cfg.optString("deviceName", "安卓手机"))
            put("independent", db.getKv("desktop_restore") == null && db.getKv("content_heads") == null &&
                !cfg.optBoolean("enabled", false))
            put("sharedRestore", db.getKv("desktop_restore") == null && db.getKv("local_recovery_hold") == null &&
                runCatching { assets.invites.approved(cfg.pairingId(), cfg.singleDesktop(), null) }.isSuccess)
            put("restoreBlocked", cfg.optString("restoreBlockedAddress").isNotBlank())
            runCatching { db.getKv("desktop_restore")?.let { JSONObject(it).optString("generation", "") } }
                .getOrNull()?.takeIf { it.isNotBlank() }?.let { put("restoreGeneration", it) }
            put("uptime", ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L))
            put("enabled", cfg.optBoolean("enabled", false))
            put("port", cfg.optInt("port", SyncCategory.port)).put("defaultPort", SyncCategory.port)
            put("hasPassphrase", cfg.optString("passphrase", "").isNotEmpty())
            put("passphrase", cfg.optString("passphrase", ""))
            put("libraryGroup", cfg.optString("libraryGroup", ""))
            val libNames = runCatching { multiLib.sharedIdMap(active, sharedId) }.getOrElse { mapOf(sharedId to active.name) }
            put("logs", syncReceipts.allEvents(libNames))
            put("libraries", runCatching {
                multiLib.listAllViews(db, cfg, sharedId, shares, inventory?.optLong("cards", 0L) ?: 0L)
            }.getOrElse { JSONArray() })
            put("libraryPaused", cfg.optBoolean("libraryPaused", false))
            put("librarySyncEnabled", cfg.optBoolean("librarySyncEnabled", true))
            put("localAddresses", LanSyncHelper.localAddresses(cfg.optInt("port", SyncCategory.port)))
            pairs.status(cfg, this)
            put("checkingPeer", pairs.checkingPeer(sharedId))
            put("traffic", SyncTraffic.read())
            put("shares", shares)
            db.readableDatabase.rawQuery("SELECT count(*), coalesce(sum(length(cast(op AS blob))),0) FROM sync_pending", null).use {
                if (it.moveToFirst()) put("pendingCount", it.getLong(0)).put("pendingBytes", it.getLong(1))
            }
            if (inventory != null) put("inventory", inventory)
            put("peers", cfg.optJSONArray("peers") ?: JSONArray())
            val receipt = syncReceipts.getString(sharedId, null)?.let { JSONObject(it) }
            val remoteAt = receipt?.optLong("at") ?: 0L
            val localAt = cfg.optLong("lastOk", 0L)
            val peer = if (remoteAt > localAt) receipt?.optString("peer") else cfg.optString("lastOkPeer")
            put("lastOkPeer", peer)
            put("lastOk", maxOf(localAt, remoteAt))
            put("connected", if (remoteAt > localAt) remoteAt > cfg.optLong("lastAttempt") &&
                System.currentTimeMillis() - remoteAt in 0L..150000L else cfg.optBoolean("connected", false))
            put("pulled", cfg.optInt("pulled", 0))
            put("pushed", cfg.optInt("pushed", 0))
            put("conflicts", SyncConflicts.count(SyncConflicts.list(db)))
            put("failures", cfg.optInt("failures", 0))
            runCatching { gapStore.summary(sharedId) }?.getOrNull()?.let { put("gapSummary", it) }
            scheduler?.appendStatus(this)
        }
        cachedStatus = JSONObject().put("sync", view).toString(); return view
    }
}
