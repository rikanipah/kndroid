package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 挂载库 HTTP 同步宿主：把 [MountedSyncTransport] 接入实际同步流程。
 * - 设备级身份/口令/配对表由 [GlobalSyncIdentity] 统一维护，单库暂停与开关仍由 Rust `mobileSyncStatus` 落盘；
 * - `syncRun` 按桌面协议顺序逐台同步，失败记录状态并保留原游标，回溯冲突整轮中止；
 * - 状态与日志写入应用私有目录的独立文件，不触碰旧库同步表、快照或 SharedPreferences。
 */
internal class MountedSyncHost(
    private val stateDir: File,
    private val version: String,
    private val activeId: () -> String,
    private val sharedId: () -> String = activeId,
    private val storage: (op: String, args: JSONObject, session: String) -> Any,
    private val session: () -> String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val uniqueName: (String, List<String>) -> String = { desired, _ -> desired },
    private val configureServer: ((JSONObject) -> Unit)? = null,
    private val createSharedLibrary: ((String, String) -> String)? = null,
) : AutoCloseable {
    private val startedAt = clock()
    private val state = MountedSyncState(File(stateDir, "mounted-sync-state.json"))
    private val gapStore = GapSummaryStore(stateDir, gapCall = { op, args -> RustSyncHost.call(op, args.toString()).let(::JSONObject) }, clock = clock)
    private val pairing = MountedSyncPairing(
        stateDir, version, { controlConfig() }, { persistGlobal(it) }, uniqueName,
        { notifiedShared, _, _ -> scheduleNotifySync(notifiedShared) }, content = ::contentSession,
    )
    private val notifyWorker = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kn-mounted-notify-sync").apply { isDaemon = true }
    }
    @Volatile private var closed = false

    private fun scheduleNotifySync(notifiedShared: String?) {
        if (closed) return
        val sid = session()
        if (sid.isBlank()) return
        if (!notifiedShared.isNullOrBlank() && notifiedShared != sharedId()) return
        runCatching {
            notifyWorker.execute {
                if (closed || session() != sid) return@execute
                runCatching { runChecked(JSONObject().put("storageSession", sid).toString()) }
                    .onSuccess { if (!JSONObject(it).has("error")) runCatching { gapStore.summary(sharedId()) } }
            }
        }
    }

    init {
        GlobalSyncIdentity.init(stateDir)
    }

    private fun parseObject(json: String): JSONObject = if (json.isBlank()) JSONObject() else JSONObject(json)

    private fun globalConfig(): JSONObject {
        val cfg = GlobalSyncIdentity.overlay(JSONObject())
        if (cfg.optJSONArray("peers") == null) cfg.put("peers", JSONArray())
        return cfg
    }

    private fun persistGlobal(cfg: JSONObject) {
        GlobalSyncIdentity.persist(cfg)
    }

    private fun configureControl(cfg: JSONObject) {
        val hook = configureServer
        if (hook != null) hook(cfg) else pairing.configure(cfg)
    }

    private fun rustStatus(sessionId: String): JSONObject {
        val data = storage(
            "mobileSyncStatus",
            JSONObject().put("action", "status").put("storageSession", sessionId),
            sessionId,
        ) as? JSONObject ?: error("无法读取挂载库同步状态。")
        return data.optJSONObject("sync")?.let { JSONObject(it.toString()) } ?: error("无法读取挂载库同步状态。")
    }

    // 共享授权由控制服务核对；存储调用必须始终绑定同一挂载会话。
    private fun contentSession(requestedId: String): (String, JSONObject) -> Any {
        val sid = session()
        fun verify() {
            if (requestedId.isBlank() || sharedId() != requestedId || session() != sid) {
                throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Inactive library")
            }
            val flags = rustStatus(sid)
            if (!globalConfig().optBoolean("enabled") || flags.optBoolean("libraryPaused") ||
                !flags.optBoolean("librarySyncEnabled", false)) {
                throw MobileSyncControlServer.HttpStatusError("403 Forbidden", "Paused library")
            }
        }
        verify()
        return { op, input ->
            verify()
            storage(op, input.put("storageSession", sid), sid)
        }
    }

    private fun controlConfig(): JSONObject {
        val cfg = globalConfig()
        val flags = rustStatus(session())
        cfg.put("restoreGeneration", flags.opt("restoreGeneration")).put("invalidGeneration", flags.optBoolean("invalidGeneration"))
        cfg.put("libraryPaused", flags.optBoolean("libraryPaused", false))
        cfg.put("librarySyncEnabled", flags.optBoolean("librarySyncEnabled", true))
        cfg.put("libraryGroup", state.read(activeId()).optString("group", ""))
        return cfg
    }

    private fun publicView(sessionId: String): JSONObject {
        val flags = rustStatus(sessionId)
        val cfg = globalConfig()
        val entryId = activeId()
        val lib = state.read(entryId)
        val view = JSONObject(flags.toString())
        val passphrase = cfg.optString("passphrase", "")
        view.put("enabled", cfg.optBoolean("enabled", false))
            .put("deviceId", cfg.optString("deviceId"))
            .put("pairingId", cfg.optString("pairingId", cfg.optString("deviceId")))
            .put("deviceName", cfg.optString("deviceName", "安卓手机"))
            .put("port", cfg.optInt("port", SyncCategory.port)).put("defaultPort", SyncCategory.port)
            .put("passphrase", passphrase)
            .put("hasPassphrase", passphrase.isNotEmpty())
            .put("sharedId", sharedId())
            .put("version", version)
            .put("connected", cfg.optBoolean("enabled", false) && lib.optBoolean("connected", false))
            .put("lastOk", lib.optLong("lastOk", 0L))
            .put("lastOkPeer", lib.optString("lastOkPeer", ""))
            .put("pulled", lib.optInt("pulled", 0))
            .put("pushed", lib.optInt("pushed", 0))
            .put("failures", lib.optInt("failures", 0))
            .put("restoreBlocked", lib.optBoolean("restoreBlocked", false))
            .put("libraryGroup", lib.optString("group", ""))
            .put("logs", JSONArray((lib.optJSONArray("logs") ?: JSONArray()).toString()))
            .put("localAddresses", LanSyncHelper.localAddresses(cfg.optInt("port", SyncCategory.port)))
            .put("traffic", SyncTraffic.read())
            .put("uptime", ((clock() - startedAt) / 1000L).coerceAtLeast(0L))
            .put("running", false)
            .put("pendingPush", false)
        if (lib.optString("error", "").isNotEmpty()) view.put("error", lib.optString("error", ""))
        val localId = cfg.optString("pairingId", cfg.optString("deviceId"))
        view.put("shares", runCatching { ShareInvites(stateDir).list(localId) }.getOrElse { JSONArray() })
        pairing.status(cfg, view)
        view.put("peers", JSONArray((cfg.optJSONArray("peers") ?: JSONArray()).toString()))
        val gapSummary = runCatching { gapStore.summary(sharedId()) }.getOrNull()
        if (gapSummary != null) {
            view.put("gapSummary", gapSummary)
            val totals = gapSummary.optJSONObject("totals")
            val send = totals?.optInt("pendingSend", -1) ?: -1
            val receive = totals?.optInt("pendingReceive", -1) ?: -1
            val apply = totals?.optInt("pendingApply", -1) ?: -1
            if (totals?.optBoolean("complete", false) == true && send >= 0 && receive == 0 && apply == 0) {
                view.put("pendingCount", send).put("pendingCountsKnown", true)
            }
        }
        return view
    }

    /** 供 RustLibraryBridge.rustSyncStatus 调用：读写当前挂载库同步配置并返回合并状态。 */
    fun status(json: String): String = try {
        val request = parseObject(json)
        val sid = request.optString("storageSession", "")
        check(sid.isNotEmpty() && sid == session()) { "资料库已切换，请重新打开卡片。" }
        when (request.optString("action", "status")) {
            "status" -> {
                check(!request.has("patch")) { "无效的同步配置。" }
                JSONObject().put("sync", publicView(sid)).toString()
            }
            "save" -> {
                val patch = request.optJSONObject("patch") ?: error("无效的同步配置。")
                applyPatch(patch, sid)
                JSONObject().put("sync", publicView(sid)).toString()
            }
            else -> error("无效的同步配置。")
        }
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "同步配置失败。").toString()
    }

    private fun applyPatch(patch: JSONObject, sid: String) {
        val cfg = globalConfig()
        val snapshot = JSONObject(cfg.toString())
        val beforeFlags = rustStatus(sid)
        val rustPatch = JSONObject()
        val hostPatch = JSONObject()
        var pair: JSONObject? = null
        var group: String? = null
        var dismissRestore = false
        val keys = patch.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = patch.opt(key)
            when (key) {
                "enabled" -> {
                    check(value is Boolean) { "同步开关无效。" }
                    hostPatch.put(key, value)
                }
                "port" -> {
                    check(value is Number && Math.floor(value.toDouble()) == value.toDouble()) { "同步端口无效。" }
                    val port = value.toInt()
                    check(port in 1024..65535) { "请输入 1024 至 65535 的端口。" }
                    hostPatch.put(key, port)
                }
                "deviceName" -> {
                    check(value is String) { "设备名无效。" }
                    hostPatch.put(key, value.trim().ifEmpty { "安卓手机" })
                }
                "passphrase" -> {
                    check(value is String) { "同步口令无效。" }
                    hostPatch.put(key, value)
                }
                "peers" -> {
                    check(value is JSONArray) { "对端设备列表无效。" }
                    for (i in 0 until value.length()) check(value.opt(i) is JSONObject) { "对端设备列表无效。" }
                    hostPatch.put(key, JSONArray(value.toString()))
                }
                "pair" -> {
                    check(value is JSONObject) { "配对请求无效。" }
                    pair = JSONObject(value.toString())
                }
                "libraryPaused", "librarySyncEnabled" -> {
                    check(value is Boolean) { "同步偏好无效。" }
                    rustPatch.put(key, value)
                }
                "libraryGroup" -> {
                    check(value is String) { "资料库分组无效。" }
                    group = value.trim()
                }
                "dismissRestore" -> {
                    check(value is Boolean) { "取消覆盖状态无效。" }
                    dismissRestore = value
                }
                "libraryPath" -> {
                    val raw = (value as? String)?.trim().orEmpty()
                    check(raw.isEmpty()) { "挂载库不支持移动资料库路径。" }
                }
                "libraryId", "deviceId" -> Unit
                else -> error("不支持的同步配置项：$key")
            }
        }
        try {
            if (rustPatch.length() > 0) {
                storage(
                    "mobileSyncStatus",
                    JSONObject().put("action", "save").put("patch", rustPatch).put("storageSession", sid),
                    sid,
                )
            }
            val keySet = hostPatch.keys()
            while (keySet.hasNext()) {
                val key = keySet.next()
                cfg.put(key, hostPatch.get(key))
            }
            val pendingPair = pair
            if (pendingPair != null) {
                configureControl(cfg)
                pairing.command(cfg, pendingPair)
            }
            if (hostPatch.length() > 0 || pair != null) {
                persistGlobal(cfg)
                configureControl(cfg)
            }
            if (group != null) {
                state.update(activeId()) { it.put("group", group) }
            }
            if (dismissRestore) {
                state.update(activeId()) { it.put("restoreBlocked", false).put("connected", false).put("error", "") }
            }
        } catch (e: Exception) {
            runCatching {
                if (rustPatch.length() > 0) {
                    val restore = JSONObject()
                    for (key in listOf("libraryPaused", "librarySyncEnabled")) {
                        if (beforeFlags.has(key)) restore.put(key, beforeFlags.get(key))
                    }
                    if (restore.length() > 0) {
                        storage(
                            "mobileSyncStatus",
                            JSONObject().put("action", "save").put("patch", restore).put("storageSession", sid),
                            sid,
                        )
                    }
                }
                persistGlobal(snapshot)
                configureControl(snapshot)
            }
            throw e
        }
    }

    /** 供 RustLibraryBridge.mountedSyncAsync 的 `syncRun` 调用。 */
    fun run(json: String): String = try {
        runChecked(json)
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "同步未完成。").toString()
    }

    @Synchronized
    private fun runChecked(json: String): String {
        val request = parseObject(json)
        val sid = request.optString("storageSession", "")
        check(sid.isNotEmpty() && sid == session()) { "资料库已切换，请重新打开卡片。" }
        val full = request.optBoolean("full", false)
        val entryId = activeId()
        val cfg = controlConfig()
        check(cfg.optBoolean("enabled", false)) { "请先开启「启用同步」。" }
        check(!cfg.optBoolean("libraryPaused", false)) { "资料库同步已暂停。" }
        check(cfg.optBoolean("librarySyncEnabled", true)) { "当前资料库已移出同步。" }
        val peers = cfg.optJSONArray("peers") ?: JSONArray()
        check(peers.length() > 0) { "请先至少添加一个对端设备。" }
        val localId = cfg.optString("pairingId", cfg.optString("deviceId")).trim().lowercase()
        val invites = ShareInvites(stateDir)
        val shared = sharedId()
        val activePeers = (0 until peers.length()).mapNotNull { peers.optJSONObject(it) }
            .filter { !it.optBoolean("paused", false) && invites.isLibrarySharedWith(localId, shared, it.optString("deviceId")) != null }
        check(activePeers.isNotEmpty()) { "没有已授权共享且未暂停的设备。" }
        val prepared = if (full) {
            storage("mobileContentPrepareFull", JSONObject(), sid) as? JSONObject
                ?: error("无法准备全量内容同步。")
        } else null
        check(session() == sid) { "资料库已切换，请重新打开卡片。" }
        val started = clock()
        val runner = MountedSyncRunner(
            invites = invites, sharedId = shared,
            version = version,
            clock = clock,
            storage = storage,
            discovered = { pid -> pairing.discoveredAddresses(pid) to pairing.discoveredLastSeenAt(pid) },
            session = { session() },
            gapSink = { peerId, fields -> runCatching { gapStore.recordContentGap(shared, localId, peerId, fields) } },
        )
        var pulled = 0
        var pushed = 0
        var settings = 0
        var settingConflicts = 0
        var replayConflicts = 0
        var decisionsApplied = 0
        var treeApplied = 0
        var contentReceived = 0
        var contentApplied = 0
        var contentMerged = 0
        var contentAttachments = 0
        var contentConflicts = 0
        var contentStructureConflicts = 0
        var contentPending = 0
        var pointsPushed = 0
        var pointsApplied = 0
        var pointsDeferred = 0
        var pointsConflicts = 0
        var history = 0
        var confirmed = 0
        var lastError = "对端地址不可用。"
        var lastPeer = ""
        var restoreError: RestoreRequired? = null
        for (peer in activePeers) {
            try {
                val outcome = runner.syncPeer(cfg, peer, localId, sid)
                pulled += outcome.pulled
                replayConflicts += outcome.replayConflicts
                pushed += outcome.pushed
                decisionsApplied += outcome.decisionsApplied
                treeApplied += outcome.treeApplied
                contentReceived += outcome.contentReceived
                contentApplied += outcome.contentApplied
                contentMerged += outcome.contentMerged
                contentAttachments += outcome.contentAttachments
                contentConflicts += outcome.contentConflicts
                contentStructureConflicts += outcome.contentStructureConflicts
                contentPending += outcome.contentPending
                pointsPushed += outcome.pointsPushed
                pointsApplied += outcome.pointsApplied
                pointsDeferred += outcome.pointsDeferred
                pointsConflicts += outcome.pointsConflicts
                settingConflicts += outcome.settingsConflicts + outcome.deckSettingsConflicts
                settings += outcome.settingsPulled + outcome.settingsPushed +
                    outcome.deckSettingsPulled + outcome.deckSettingsPushed
                history += outcome.clearMarkersPulled + outcome.clearMarkersPushed +
                    outcome.clearDecisionsPulled + outcome.clearDecisionsPushed
                confirmed++
                lastPeer = peer.optString("deviceId", "").trim().lowercase().ifBlank { peer.optString("name", "") }
            } catch (restore: RestoreRequired) {
                restoreError = restore
                break
            } catch (err: Exception) {
                lastError = err.message ?: err.javaClass.simpleName
            }
        }
        val counts = JSONObject()
            .put("contentReceived", contentReceived)
            .put("contentApplied", contentApplied)
            .put("contentMerged", contentMerged)
            .put("contentConflicts", contentConflicts)
            .put("contentStructureConflicts", contentStructureConflicts)
            .put("contentPending", contentPending)
            .put("contentAttachments", contentAttachments)
            .put("pointsPushed", pointsPushed)
            .put("pointsApplied", pointsApplied)
            .put("pointsDeferred", pointsDeferred)
            .put("pointsConflicts", pointsConflicts)
        check(session() == sid) { "资料库已切换，请重新打开页面。" }
        val elapsed = (clock() - started).coerceAtLeast(1L)
        val restore = restoreError
        if (restore != null) {
            val message = restore.message ?: "对端资料库已回溯或恢复记录不一致，普通同步已暂停。"
            state.update(entryId) { lib ->
                lib.put("connected", false)
                    .put("failures", lib.optInt("failures", 0) + 1)
                    .put("error", message)
                    .put("restoreBlocked", true)
            }
            state.record(entryId, lastPeer, message, false, message, pulled, pushed, elapsed, clock(), counts)
            return JSONObject().put("error", message).toString()
        }
        if (confirmed == activePeers.size) {
            val contentTouched = contentReceived > 0 || contentApplied > 0 || contentMerged > 0 ||
                contentAttachments > 0 || contentConflicts > 0 || contentStructureConflicts > 0 ||
                contentPending > 0
            val pointsTouched = pointsPushed > 0 || pointsApplied > 0 || pointsDeferred > 0 ||
                pointsConflicts > 0
            val changed = pulled > 0 || pushed > 0 || settings > 0 || history > 0 ||
                decisionsApplied > 0 || treeApplied > 0 || contentTouched || pointsTouched
            val summary = if (changed || settingConflicts > 0 || replayConflicts > 0) {
                "拉取 $pulled 条 / 推送 $pushed 条" +
                    (if (decisionsApplied > 0) " / 排程裁决 $decisionsApplied" else "") +
                    (if (treeApplied > 0) " / 整树 $treeApplied" else "") +
                    (if (contentReceived > 0) " / 内容接收 $contentReceived" else "") +
                    (if (contentApplied > 0) " / 内容写入 $contentApplied" else "") +
                    (if (contentMerged > 0) " / 自动合并 $contentMerged" else "") +
                    (if (contentAttachments > 0) " / 附件 $contentAttachments" else "") +
                    (if (contentConflicts > 0) " / 内容冲突 $contentConflicts" else "") +
                    (if (contentStructureConflicts > 0) " / 结构冲突 $contentStructureConflicts" else "") +
                    (if (contentPending > 0) " / 待处理 $contentPending" else "") +
                    (if (pointsTouched) {
                        " / 阅读点 推送 $pointsPushed / 应用 $pointsApplied / 暂缓 $pointsDeferred / 冲突 $pointsConflicts"
                    } else "") +
                    (if (settings > 0) " / 设置 $settings" else "") +
                    (if (replayConflicts > 0) " / 重放冲突 $replayConflicts" else "") +
                    (if (settingConflicts > 0) " / 设置冲突 $settingConflicts" else "") +
                    (if (history > 0) " / 归零 $history" else "")
            } else "检查完成，无需同步"
            state.update(entryId) { lib ->
                lib.put("connected", true)
                    .put("lastOk", clock())
                    .put("lastOkPeer", lastPeer)
                    .put("pulled", lib.optInt("pulled", 0) + pulled)
                    .put("pushed", lib.optInt("pushed", 0) + pushed)
                    .put("failures", 0)
                    .put("error", "")
                    .put("restoreBlocked", false)
            }
            state.record(entryId, lastPeer, null, changed, summary, pulled, pushed, elapsed, clock(), counts)
            runCatching { persistGlobal(cfg) }
            val result = JSONObject().put("sync", publicView(sid)).put("reloaded", false)
            if (prepared != null) result.put("prepared", prepared)
            return result.toString()
        }
        val message = "同步未完成（$confirmed/${activePeers.size}）：$lastError"
        state.update(entryId) { lib ->
            lib.put("connected", false)
                .put("failures", lib.optInt("failures", 0) + 1)
                .put("error", message)
        }
        state.record(entryId, lastPeer, message, false, message, pulled, pushed, elapsed, clock(), counts)
        if (confirmed > 0) runCatching { persistGlobal(cfg) }
        return JSONObject().put("error", message).toString()
    }

    fun discover(): String = try {
        JSONObject().put("peers", pairing.discover(controlConfig())).toString()
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "局域网发现失败。").toString()
    }

    fun probe(): String = try {
        JSONObject().put("results", LanSyncHelper.probePeers(controlConfig(), version)).toString()
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "对端探测失败。").toString()
    }

    fun shares(json: String): String = try {
        val cmd = parseObject(json)
        val sid = session()
        if (cmd.optString("action", "list").trim().lowercase() != "list") {
            check(sid.isNotBlank()) { "资料库已切换，请重新打开卡片。" }
            val identity = sharedId()
            val cfg = controlConfig()
            MountedShareActions.mountedShareAction(stateDir, version, cfg, identity, cmd, createSharedLibrary, {
                sid == session() && identity == sharedId()
            }, activeId())
        }
        val view = publicView(sid)
        JSONObject().put("sync", view).put("shares", view.optJSONArray("shares") ?: JSONArray()).toString()
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "共享操作失败。").toString()
    }
    fun peerHistory(json: String): String {
        val cfg = controlConfig()
        return MountedConflictPeerHistory.handle(
            json, version, { cfg }, { null }, { sharedId() }, ShareInvites(stateDir),
        )
    }
    override fun close() {
        closed = true
        pairing.close()
        notifyWorker.shutdownNow()
    }
}
