package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 先逐台探测，再开始交换。回溯中断整轮，不能当作普通断线改走备用地址。 */
internal fun Db.runMobileSync(
    cfg: JSONObject, installedVersion: String, full: Boolean, assets: PrivateAssets,
    savedOriginal: ((String) -> Pair<File, String>)?, indexDownloaded: (String) -> Unit, restoreCard: JSONObject? = null,
    sharedId: String? = null,
    lanDiscovery: ((String) -> Pair<List<String>, Long>)? = null,
    onContentGapEvidence: ((String, LegacyContentGapEvidence) -> Unit)? = null,
    progress: (Int) -> Unit = {},
): String? = synchronized(LibraryAccess) {
    if (getKv("local_recovery_hold") != null) {
        cfg.put("enabled", false).put("connected", false)
        saveSyncConfig(cfg)
        return "本机资料库已回退，须先核对整库恢复记录。旧待发记录未发送。"
    }
    val binding = getKv("desktop_restore")?.let { JSONObject(it) }
    if (restoreCard != null) {
        check(binding != null && cfg.getBoolean("enabled") &&
            (cfg.singleDesktop() == binding.getString("address") || binding.getString("address") in cfg.singleDesktopAddresses()) &&
            cfg.optString("restoreBlockedAddress").isEmpty()) { "请先核对共享库连接与回溯状态。" }
        check(pendingOps().isEmpty()) { "请先同步待发记录，再还原卡片。" }
    }
    val db = this
    val peers = cfg.getJSONArray("peers")
    check(peers.length() > 0 && cfg.getBoolean("enabled"))
    val passphrase = cfg.optString("passphrase", "")
    val confirmed = mutableListOf<SyncClient>()
    var groupsTotal = 0
    var pulled = 0
    var lastError = "对端地址不可用。"
    fun failed() { cfg.put("failures", cfg.optInt("failures", 0) + 1) }
    data class PeerGroup(
        val peer: JSONObject,
        val deviceId: String,
        val route: JSONObject?,
        val candidates: List<String>,
    )
    fun reportGapEvidence(client: SyncClient, evidence: LegacyContentGapEvidence) {
        val peerId = client.peerDeviceId.trim().lowercase()
        if (onContentGapEvidence != null && peerId.isNotEmpty()) onContentGapEvidence(peerId, evidence)
    }
    fun connect(address: String, route: JSONObject?, connectTimeoutMs: Int = 4500, readTimeoutMs: Int? = null): SyncClient {
        if (binding == null && route == null) assets.invites.requireUnmanaged(address)
        val id = if (binding == null && route == null) cfg.getString("deviceId") else cfg.pairingId()
        val session = binding?.let {
            val selected = route ?: it.getJSONObject("route")
            assets.invites.requireActive(selected, address)
            ForceLineage.session(it, selected, id, address)
        }
        val knownHeads = runCatching {
            JSONObject(getKv("content_heads") ?: "{}").let { heads ->
                heads.keys().asSequence().mapTo(hashSetOf()) { key -> heads.getString(key) }
            }
        }.getOrDefault(emptySet())
        val client = SyncClient(
            address, passphrase, installedVersion, id, syncPriorityScale(), session, assets.invites,
            connectTimeoutMs = connectTimeoutMs, readTimeoutMs = readTimeoutMs,
            sharedRoute = route, knownContentHeads = knownHeads
        )
        client.assertClockAligned()
        client.onTransfer = { active -> progress(if (active) -1 else -2) }
        return client
    }
    fun buildCandidates(peer: JSONObject, pid: String, grantAddress: String?): List<String> {
        val configured = LinkedHashSet<String>()
        val last = peer.optString("lastAddress", "").trim()
        if (last.isNotEmpty()) configured.add(last)
        val arr = peer.optJSONArray("addresses")
        if (arr != null) {
            for (j in 0 until arr.length()) {
                val a = arr.optString(j, "").trim()
                if (a.isNotEmpty()) configured.add(a)
            }
        }
        val single = peer.optString("address", "").trim()
        if (single.isNotEmpty()) configured.add(single)
        if (!grantAddress.isNullOrBlank()) configured.add(grantAddress.trim())
        val baseList = configured.toList()
        if (pid.isEmpty() || lanDiscovery == null) return baseList
        val (discovered, seenAt) = lanDiscovery(pid)
        if (discovered.isEmpty()) return baseList
        val extra = discovered.filter { it.isNotBlank() && it !in configured }
        if (extra.isEmpty()) return baseList
        val fresh = System.currentTimeMillis() - seenAt <= LanSyncHelper.ANNOUNCE_TTL_MS
        return if (fresh) extra + baseList else baseList + extra
    }
    cfg.put("connected", false).put("lastAttempt", System.currentTimeMillis())
    var stage = "核对连接"
    fun describe(e: Exception): String {
        if (e.message != "Check failed.") return e.message ?: e.javaClass.simpleName
        val source = e.stackTrace.firstOrNull { it.className.startsWith("com.incremental.reading.") }
        return stage + "未通过校验，已保留待发记录（" + source?.fileName + " 第 " + source?.lineNumber + " 行）。"
    }
    try {
        check(!cfg.optBoolean("libraryPaused")) { "资料库同步已暂停。" }
        check(cfg.optBoolean("librarySyncEnabled", true)) { "当前资料库已移出同步。" }
        val localPairId = runCatching { cfg.pairingId() }.getOrNull().orEmpty().trim().lowercase()
        val active = (0 until peers.length()).filter {
            val p = peers.getJSONObject(it)
            if (p.optBoolean("paused")) return@filter false
            val pid = p.optString("deviceId", "").trim().lowercase()
            if (pid.isEmpty()) {
                p.optBoolean("shared", true)
            } else if (binding != null && binding.optJSONObject("route")?.optString("targetId").equals(pid, ignoreCase = true)) {
                true
            } else if (!sharedId.isNullOrBlank() && localPairId.isNotEmpty()) {
                assets.invites.isLibrarySharedWith(localPairId, sharedId, pid) != null
            } else {
                false
            }
        }
        check(active.isNotEmpty()) { "没有已授权共享且未暂停的设备。" }
        groupsTotal = active.size
        val groups = active.map { i ->
            val peer = peers.getJSONObject(i)
            val pid = peer.optString("deviceId", "").trim().lowercase()
            if (binding == null || binding.optJSONObject("route")?.optString("targetId") != pid) {
                check(binding == null || (pid.isNotBlank() && restoreCard == null)) { "请核对共享设备。" }
                if (pid.isEmpty()) {
                    PeerGroup(peer, "", null, buildCandidates(peer, "", null))
                } else {
                    val grant = checkNotNull(assets.invites.isLibrarySharedWith(localPairId, sharedId.orEmpty(), pid)) {
                        "请先确认资料库共享邀请。"
                    }
                    val route = JSONObject().apply {
                        for (key in listOf("inviteId", "sharedId", "deviceId", "targetId")) put(key, grant.getString(key))
                    }
                    val candidates = buildCandidates(peer, pid, grant.optString("address", ""))
                    check(candidates.isNotEmpty()) { "请核对共享设备地址。" }
                    PeerGroup(peer, pid, route, candidates)
                }
            } else {
                val route = binding.getJSONObject("route")
                check(route.optString("targetId").equals(pid, ignoreCase = true)) { "设备与整库恢复记录不一致，请核对共享设备。" }
                val approved = assets.invites.approved(localPairId, binding.getString("address"), route)
                val candidates = buildCandidates(peer, pid, approved.optString("address", ""))
                check(candidates.isNotEmpty()) { "已授权的设备缺少可用地址，请核对设备地址。" }
                PeerGroup(peer, pid, null, candidates)
            }
        }
        // 发生过代次冲突时，离线、删除配置、普通/全量切换都不是恢复成功的凭据。
        val blocked = cfg.optString("restoreBlockedAddress", "")
        if (blocked.isNotEmpty()) {
            val probeGroup = groups.firstOrNull { blocked in it.candidates }
                ?: if (binding != null) groups.firstOrNull() else null
            if (probeGroup == null) throw RestoreRequired(blocked)
            val probeList = if (blocked in probeGroup.candidates) {
                listOf(blocked) + probeGroup.candidates.filter { it != blocked }
            } else {
                probeGroup.candidates
            }
            var cleared = false
            for (addr in probeList) {
                if (runCatching { connect(addr, probeGroup.route) }.isSuccess) {
                    cleared = true
                    break
                }
            }
            if (!cleared) throw RestoreRequired(blocked)
            cfg.remove("restoreBlockedAddress")
        }
        val ready = groups.map { group ->
            val ordered = if (group.candidates.size >= 2) {
                val raceId = if (binding == null && group.route == null) cfg.getString("deviceId") else cfg.pairingId()
                val scale = syncPriorityScale()
                val race = AddressRace.firstReachable(group.candidates, { addr, timeoutMs ->
                    val probeClient = SyncClient(
                        addr, passphrase, installedVersion, raceId, scale, null, null,
                        connectTimeoutMs = timeoutMs, readTimeoutMs = timeoutMs,
                    )
                    probeClient.probeHealth(group.deviceId.ifBlank { null })
                })
                if (race.winner != null) {
                    listOf(race.winner) + group.candidates.filter { it != race.winner }
                } else {
                    group.candidates
                }
            } else {
                group.candidates
            }
            var first: Triple<PeerGroup, SyncClient, List<String>>? = null
            for ((index, address) in ordered.withIndex()) {
                try {
                    first = Triple(group, connect(address, group.route), ordered.drop(index + 1))
                    break
                } catch (restore: RestoreRequired) {
                    throw restore
                } catch (err: Exception) {
                    lastError = describe(err)
                    // 身份校验已通过但版本/协议/刻度不匹配时，切换同设备备用地址无意义且会掩盖真实原因。
                    if (err is IllegalStateException && err !is DeviceMismatch) break
                }
            }
            first
        }
        if (ready.any { it != null }) progress(1)
        val pending = pendingOps()
        fun exchange(client: SyncClient, last: Boolean): Int {
            // 先检查完整版本图和本地内容，避免已知冲突时推送评分。
            fun pullVersions(client: SyncClient): List<ContentChecks.Version> =
                client.pullContentVersionsIncremental(db, onGapEvidence = { evidence -> reportGapEvidence(client, evidence) })
            fun prepare(uploads: Boolean, textEdits: Boolean = false) =
                db.prepareContent(
                    pullVersions(client),
                    allowUploads = uploads,
                    ensureAsset = { id ->
                        assets.receive(id, client::readAssetChunk)
                        indexDownloaded(id)
                    },
                    allowTextEdits = textEdits,
                )
            val targets = restoreCard?.let { BoundTrash.selection(checkNotNull(binding), it).toSet() }
            val expected = restoreCard?.let { selected ->
                val versions = pullVersions(client)
                val checked = db.prepareContent(versions, false) { id ->
                    assets.receive(id, client::readAssetChunk)
                    indexDownloaded(id)
                }
                check(checked.plans.all { !it.update && (!it.insert || it.head.node in checkNotNull(targets)) }) {
                    "请先同步其他变更，再还原卡片。"
                }
                if (selected.has("batch")) {
                    BoundTrash.restoreBranch(db, checkNotNull(binding), selected, versions, client::restoreBranch)
                    null
                } else BoundTrash.request(db, checkNotNull(binding), selected, versions, client::restoreDeletedCard)
            }
            stage = "核对卡片和附件"
            val initial = prepare(
                uploads = savedOriginal != null && restoreCard == null,
                textEdits = client.peerSupportsMobileText && restoreCard == null,
            )
            if (targets != null) check(initial.plans.filter { it.recovered != null }.map { it.head.node }.toSet() == targets) {
                "还原范围已变化，请重新同步。"
            }
            if (expected != null) check(initial.plans.any {
                it.head.id == expected && it.head.node == restoreCard.getString("id") && it.recovered != null
            }) { "未核对到桌面还原版本，请重新同步。" }
            val profiles = if (binding?.has("deckProfiles") == true) {
                try {
                    RestoredSettings.pull(client, initial.root, binding)
                } catch (err: Exception) {
                    runCatching {
                        SyncConflicts.recordSettingsConflict(
                            db,
                            key = "studySettings",
                            title = "学习与牌组设置",
                            reason = err.message ?: "两端设置版本分歧",
                            localValue = initial.root.optJSONObject("settings")?.toString() ?: "{}",
                            remoteValue = "请核对桌面端设置",
                        )
                    }
                    throw err
                }
            } else null
            if (binding != null) {
                val snapshot = initial.root
                SystemTree.checkLocal(snapshot, binding)
                RelationAnchor.validate(snapshot, binding)
                PrerequisiteAnchors.validate(snapshot, binding)
            }
            val prepared = if (initial.uploads.isEmpty() && initial.textEdits.isEmpty()) initial else {
                val receipts = LinkedHashMap<String, String>()
                if (initial.uploads.isNotEmpty()) {
                    val originals = checkNotNull(savedOriginal)
                    for (item in initial.uploads) {
                        check(db.loadSnapshot() == initial.snapshot) { "上传期间卡片已变化，请重试。" }
                        receipts[item.node] = item.send(originals, client::uploadAttachment)
                    }
                }
                for (edit in initial.textEdits) {
                    check(db.loadSnapshot() == initial.snapshot) { "上传期间卡片已变化，请重试。" }
                    val reply = client.uploadTextEdit(
                        JSONObject()
                            .put("node", edit.node)
                            .put("parent", edit.parent)
                            .put("title", edit.title)
                            .put("content", edit.content)
                            .put("answer", edit.answer),
                    )
                    receipts[edit.node] = reply.getString("id")
                }
                val confirmed = prepare(uploads = false, textEdits = false)
                check(confirmed.snapshot == initial.snapshot && receipts.all { (node, id) ->
                    confirmed.plans.any { it.head.node == node && it.head.id == id && !it.update }
                }) { "正文或附件版本未完成核对，请重试。" }
                confirmed
            }
            if (binding != null && binding.has("deckTitles")) {
                DeckRename.checkLocal(prepared.root, binding)
            }
            stage = "核对学习记录"
            progress(2)
            val fetchedOps = client.exchange(
                pending.map { it.second }, db.knownOpIds(prepared.root), prepared.snapshot, prepared.plans, profiles,
                db.knownImportedOpIds(), db, prepared.root
            ) { batch ->
                try {
                    db.checkBeforePush(prepared, batch)
                } catch (err: Exception) {
                    runCatching {
                        val firstOp = pending.firstOrNull()?.second
                        val nodeId = firstOp?.optString("nodeId").orEmpty().ifBlank { "unknown" }
                        SyncConflicts.recordScheduleConflict(
                            db,
                            nodeId = nodeId,
                            title = "排程冲突（${nodeId.take(8)}）",
                            reason = err.message ?: "本机待发排程与对端冲突",
                            localOpId = firstOp?.optString("id").orEmpty(),
                            remoteOpId = batch.grades.firstOrNull()?.optString("id").orEmpty(),
                            localSummary = "本机待发 ${pending.size} 条学习记录",
                            remoteSummary = "对端变更（评分 ${batch.grades.size} / 阅读 ${batch.readings.size} / 撤销 ${batch.undos.size}）",
                        )
                    }
                    throw err
                }
            }

            // 所有对端都确认后才清待发。地址仅为同一对端的备用连接。
            stage = "确认同步结果"
            progress(3)
            client.checkGrant()
            db.commitSync(pending, prepared, fetchedOps, last, profiles, client.pendingForceProof)
            client.pendingOpCursor?.let { (opIdx, opSeq) ->
                if (client.peerDeviceId.isNotBlank() && opIdx.isNotBlank()) {
                    SyncCursorStore.saveCursor(db, client.peerDeviceId, "op_stream", opIdx, opSeq)
                }
            }
            if (restoreCard == null) {
                runCatching { SyncExtendedData.syncReadingPoints(db, client) }
                runCatching { SyncExtendedData.syncClearHistory(db, client) }
                runCatching { SyncExtendedData.syncScheduleDecisions(db, client) }
            }

            return fetchedOps.size + initial.textEdits.size + initial.uploads.size
        }
        for (item in ready) {
            if (item == null) {
                failed()
                continue
            }
            val (group, primary, fallback) = item
            var success = false
            for (index in -1 until fallback.size) {
                var client: SyncClient? = null
                try {
                    client = if (index < 0) primary else connect(fallback[index], group.route)
                    val activeClient = client
                    val count = try {
                        exchange(activeClient, confirmed.size + 1 == groups.size)
                    } catch (firstErr: Exception) {
                        if (!isTransientSyncError(firstErr)) throw firstErr
                        runCatching { Thread.sleep(1_500L) }
                        val retried = connect(activeClient.peer, group.route)
                        client = retried
                        exchange(retried, confirmed.size + 1 == groups.size)
                    }
                    pulled += count
                    val finalClient = checkNotNull(client)
                    finalClient.onTransfer(false)
                    val activeAddr = finalClient.peer
                    group.peer.put("lastAddress", activeAddr)
                    val inviteId = group.route?.optString("inviteId")?.ifBlank { null }
                        ?: binding?.optJSONObject("route")?.optString("inviteId")?.ifBlank { null }
                    if (inviteId != null) runCatching { assets.invites.updateAddress(inviteId, activeAddr) }
                    if (binding != null && group.route == null && binding.optString("address") != activeAddr) {
                        val latest = JSONObject(checkNotNull(getKv("desktop_restore")))
                        check(latest.getString("generation") == binding.getString("generation"))
                        setKv("desktop_restore", latest.put("address", activeAddr).toString())
                    }
                    confirmed.add(finalClient)
                    success = true
                    break
                } catch (restore: RestoreRequired) {
                    client?.onTransfer(false)
                    throw restore
                } catch (err: Exception) {
                    client?.onTransfer(false)
                    lastError = describe(err)
                    if (err is IllegalStateException && err !is DeviceMismatch) break
                }
            }
            if (!success) failed()
        }
        if (confirmed.size == groups.size) {
            if (full) cleanDownloadedAssets(assets, confirmed.map { it::unusedCache })
            if (pending.isNotEmpty()) {
                val localName = cfg.optString("deviceName", "安卓设备")
                val localPort = cfg.optInt("port", SyncCategory.port)
                for (client in confirmed) {
                    if (client.peerSupportsNudge) {
                        runCatching { client.notifyPeer(localName, localPort) }
                    }
                }
            }
            cfg.put("connected", true)
            cfg.put("lastOk", System.currentTimeMillis())
            val last = peers.getJSONObject(active.last())
            cfg.put("lastOkPeer", last.optString("deviceId").ifBlank { last.optString("name") })
            cfg.put("pulled", cfg.optInt("pulled", 0) + pulled)
            cfg.put("pushed", cfg.optInt("pushed", 0) + pending.size * confirmed.size)
        }
    } catch (restore: RestoreRequired) {
        cfg.put("restoreBlockedAddress", restore.address)
        cfg.put("conflicts", SyncConflicts.count(SyncConflicts.list(db)))
        failed()
        saveSyncConfig(cfg)
        return restore.message
    } catch (err: IllegalStateException) {
        failed()
        lastError = describe(err)
    }
    cfg.put("conflicts", SyncConflicts.count(SyncConflicts.list(db)))
    saveSyncConfig(cfg)
    return if (cfg.getBoolean("connected")) null else "同步未完成（${confirmed.size}/${groupsTotal}）：$lastError"
}

internal fun isTransientSyncError(error: Throwable): Boolean {
    if (error is RestoreRequired || error is DeviceMismatch) return false
    if (error is java.net.SocketTimeoutException || error is java.net.ConnectException ||
        error is java.net.SocketException || error is java.io.EOFException ||
        error is java.net.UnknownHostException) return true
    val msg = error.message.orEmpty()
    return msg.contains("HTTP 503") || msg.contains("Connection reset", ignoreCase = true) ||
        msg.contains("timed out", ignoreCase = true)
}
