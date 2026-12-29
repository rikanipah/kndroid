package com.incremental.reading

import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 安卓端多资料库同步统一管理（对齐桌面端同步管理中心）：
 * - 一次性汇总本机全部未移除资料库的同步状态、分组、共享设备、冲突数与待发队列；
 * - 支持直接对任意非当前库执行单库暂停/恢复、重新扫描、查看与裁决冲突、编辑名称/分组/共享；
 * - 支持真正的「全部暂停 / 全部恢复 / 全部重新扫描」（覆盖全部已加入同步的资料库）。
 */
internal class MultiLibrarySync(
    private val libraries: LibraryRegistry,
    private val currentDb: () -> Db,
    private val installedVersion: String,
    private val assets: PrivateAssets,
    private val images: CardImages?,
    private val pairs: PairControl,
    private val noBackupDir: File,
    private val syncReceipts: SharedPreferences,
    private val notifyProgress: (Int) -> Unit,
    private val publish: () -> Unit,
    private val executeActiveRound: (Boolean) -> Pair<String?, Boolean>,
    private val fastAssetCount: () -> Long,
) {
    fun sharedIdMap(active: LibraryRegistry.Entry, activeSharedId: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (entry in libraries.liveEntries()) {
            val sid = if (entry.id == active.id) activeSharedId
            else runCatching { libraries.manage("identity", entry.id, "").getString("id") }.getOrElse { entry.id }
            map[entry.id] = entry.name
            if (sid.isNotBlank()) map[sid] = entry.name
        }
        return map
    }

    fun listAllViews(
        activeDb: Db,
        activeCfg: JSONObject,
        activeSharedId: String,
        shares: JSONArray,
        activeCards: Long,
    ): JSONArray {
        val active = libraries.activeEntry()
        val entries = libraries.liveEntries()
        val peers = activeCfg.optJSONArray("peers") ?: JSONArray()
        val out = JSONArray()
        for (entry in entries) {
            val isActive = entry.id == active.id
            val sid = if (isActive) activeSharedId
            else runCatching { libraries.manage("identity", entry.id, "").getString("id") }.getOrElse { entry.id }
            val sharedPeers = JSONArray()
            for (i in 0 until shares.length()) {
                val r = shares.optJSONObject(i) ?: continue
                if (r.optString("sharedId") != sid || r.optString("status") != "accepted" || r.optBoolean("queued")) continue
                val tid = r.optString("targetId").trim().lowercase()
                val label = (0 until peers.length()).mapNotNull { peers.optJSONObject(it) }
                    .firstOrNull { it.optString("deviceId").trim().lowercase() == tid }
                    ?.optString("name")?.ifBlank { null } ?: tid
                sharedPeers.put(label)
            }
            val view = JSONObject()
                .put("id", entry.id)
                .put("sharedId", sid)
                .put("name", entry.name)
                .put("path", libraries.displayPath(entry))
                .put("active", isActive)
                .put("external", entry.tree != null)
                .put("sharedPeers", sharedPeers)
            if (isActive) {
                populateActiveFields(view, activeDb, activeCfg, sid, activeCards)
            } else {
                populateInactiveFields(view, entry, activeCfg, sid)
            }
            out.put(view)
        }
        return out
    }

    private fun populateActiveFields(
        view: JSONObject,
        activeDb: Db,
        cfg: JSONObject,
        sid: String,
        activeCards: Long,
    ) {
        val receipt = syncReceipts.getString(sid, null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val remoteAt = receipt?.optLong("at") ?: 0L
        val localAt = cfg.optLong("lastOk", 0L)
        val lastPeer = if (remoteAt > localAt) receipt?.optString("peer") else cfg.optString("lastOkPeer")
        var pendingCount = 0L
        var pendingBytes = 0L
        runCatching {
            activeDb.readableDatabase.rawQuery("SELECT count(*), coalesce(sum(length(cast(op AS blob))),0) FROM sync_pending", null).use { c ->
                if (c.moveToFirst()) {
                    pendingCount = c.getLong(0)
                    pendingBytes = c.getLong(1)
                }
            }
        }
        val restoreGen = runCatching { activeDb.getKv("desktop_restore")?.let { JSONObject(it).optString("generation", "") } }.getOrNull().orEmpty()
        view.put("group", cfg.optString("libraryGroup", "").trim())
            .put("paused", cfg.optBoolean("libraryPaused", false))
            .put("syncEnabled", cfg.optBoolean("librarySyncEnabled", true))
            .put("connected", cfg.optBoolean("connected", false))
            .put("lastOk", maxOf(localAt, remoteAt))
            .put("lastOkPeer", lastPeer.orEmpty())
            .put("pendingCount", pendingCount)
            .put("pendingBytes", pendingBytes)
            .put("cards", activeCards)
            .put("assets", fastAssetCount())
            .put("conflicts", SyncConflicts.count(SyncConflicts.list(activeDb)))
            .put("restoreGeneration", restoreGen)
            .put("restoreBlocked", cfg.optString("restoreBlockedAddress").isNotBlank())
    }

    private fun populateInactiveFields(
        view: JSONObject,
        entry: LibraryRegistry.Entry,
        activeCfg: JSONObject,
        sid: String,
    ) {
        val file = libraries.dbFile(entry)
        var group = ""
        var paused = false
        var syncEnabled = true
        var connected = false
        var localAt = 0L
        var localPeer = ""
        var pendingCount = 0L
        var pendingBytes = 0L
        var cards = -1L
        var conflicts = 0
        var restoreGen = ""
        var restoreBlocked = false
        if (file.isFile && file.length() > 0L) {
            runCatching {
                SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { sql ->
                    sql.readKv("sync_config")?.let { cfgText ->
                        val c = JSONObject(cfgText)
                        group = c.optString("libraryGroup", "").trim()
                        paused = c.optBoolean("libraryPaused", false)
                        syncEnabled = c.optBoolean("librarySyncEnabled", true)
                        connected = c.optBoolean("connected", false)
                        localAt = c.optLong("lastOk", 0L)
                        localPeer = c.optString("lastOkPeer", "")
                        restoreBlocked = c.optString("restoreBlockedAddress").isNotBlank()
                    }
                    sql.readKv("desktop_restore")?.let { restText ->
                        restoreGen = runCatching { JSONObject(restText).optString("generation", "") }.getOrDefault("")
                    }
                    sql.readKv("sync_conflicts_store")?.let { confText ->
                        conflicts = runCatching { SyncConflicts.count(JSONObject(confText)) }.getOrDefault(0)
                    }
                    runCatching {
                        sql.rawQuery("SELECT count(*), coalesce(sum(length(cast(op AS blob))),0) FROM sync_pending", null).use { cur ->
                            if (cur.moveToFirst()) {
                                pendingCount = cur.getLong(0)
                                pendingBytes = cur.getLong(1)
                            }
                        }
                    }
                    runCatching {
                        sql.rawQuery("SELECT count(*) FROM nodes WHERE deleted_at IS NULL", null).use { cur ->
                            if (cur.moveToFirst()) cards = cur.getLong(0)
                        }
                    }
                }
            }
        }
        val receipt = syncReceipts.getString(sid, null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val remoteAt = receipt?.optLong("at") ?: 0L
        val lastPeer = if (remoteAt > localAt) receipt?.optString("peer").orEmpty() else localPeer
        val globalOn = activeCfg.optBoolean("enabled", false)
        view.put("group", group)
            .put("paused", paused)
            .put("syncEnabled", syncEnabled)
            .put("connected", globalOn && connected)
            .put("lastOk", maxOf(localAt, remoteAt))
            .put("lastOkPeer", lastPeer)
            .put("pendingCount", pendingCount)
            .put("pendingBytes", pendingBytes)
            .put("cards", if (cards >= 0L) cards else JSONObject.NULL)
            .put("assets", JSONObject.NULL)
            .put("conflicts", conflicts)
            .put("restoreGeneration", restoreGen)
            .put("restoreBlocked", restoreBlocked)
    }

    private fun <T> withLibraryDb(libraryId: String, block: (Db, LibraryRegistry.Entry, Boolean) -> T): T {
        val active = libraries.activeEntry()
        if (libraryId.isBlank() || libraryId == active.id) return block(currentDb(), active, true)
        val entry = libraries.entryById(libraryId) ?: error("目标资料库不存在。")
        return libraries.openDb(entry).use { targetDb -> block(targetDb, entry, false) }
    }

    private fun updateLibraryFlags(libraryId: String, paused: Boolean?, syncEnabled: Boolean?, group: String?) {
        withLibraryDb(libraryId) { targetDb, _, _ ->
            val cfg = targetDb.loadSyncConfig()
            if (paused != null) cfg.put("libraryPaused", paused)
            if (syncEnabled != null) cfg.put("librarySyncEnabled", syncEnabled)
            if (group != null) cfg.put("libraryGroup", group.trim())
            targetDb.saveSyncConfig(cfg)
        }
    }

    private fun runInactiveRound(targetDb: Db, entry: LibraryRegistry.Entry, full: Boolean): String? {
        val cfg = targetDb.loadSyncConfig()
        if (!cfg.optBoolean("enabled", false)) return "请先点击「恢复同步」。"
        if (cfg.optBoolean("libraryPaused", false) || !cfg.optBoolean("librarySyncEnabled", true)) return "该资料库已暂停或未加入同步。"
        val sid = runCatching { libraries.manage("identity", entry.id, "").getString("id") }.getOrElse { entry.id }
        val beforePull = cfg.optInt("pulled")
        val beforePush = cfg.optInt("pushed")
        val startedAt = System.currentTimeMillis()
        val error = try {
            targetDb.runMobileSync(
                cfg, installedVersion, full, assets,
                images?.let { it::savedOriginal }, { id -> images?.indexDownloaded(id) }, null, sid,
                lanDiscovery = { pid -> pairs.discoveredAddresses(pid) to pairs.discoveredLastSeenAt(pid) },
            ) { step -> notifyProgress(step) }
        } catch (e: Exception) {
            e.message ?: "同步未完成"
        }
        val elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
        val down = cfg.optInt("pulled") - beforePull
        val up = cfg.optInt("pushed") - beforePush
        if (error == null && (down > 0 || up > 0)) {
            runCatching { ScaleStore.rebuildFromSnapshot(targetDb) }
        }
        val peer = if (error == null) cfg.optString("lastOkPeer") else "本次扫描"
        val message = error ?: if (down > 0 || up > 0) "拉取 $down 条 / 推送 $up 条" else "检查完成，无需同步"
        syncReceipts.logEvent(sid, peer, System.currentTimeMillis(), error, error == null && (down > 0 || up > 0), message, down, up, elapsedMs)
        return error
    }

    fun manage(cmd: JSONObject): JSONObject {
        val action = cmd.optString("action", "").trim()
        val libraryId = cmd.optString("libraryId", "").trim()
        val active = libraries.activeEntry()
        return when (action) {
            "pause" -> {
                updateLibraryFlags(libraryId.ifBlank { active.id }, paused = true, syncEnabled = null, group = null)
                JSONObject().put("ok", true)
            }
            "resume" -> {
                updateLibraryFlags(libraryId.ifBlank { active.id }, paused = false, syncEnabled = true, group = null)
                JSONObject().put("ok", true)
            }
            "pauseAll" -> {
                for (entry in libraries.liveEntries()) {
                    updateLibraryFlags(entry.id, paused = true, syncEnabled = null, group = null)
                }
                JSONObject().put("ok", true)
            }
            "resumeAll" -> {
                for (entry in libraries.liveEntries()) {
                    withLibraryDb(entry.id) { targetDb, _, _ ->
                        val cfg = targetDb.loadSyncConfig()
                        if (cfg.optBoolean("librarySyncEnabled", true)) {
                            cfg.put("libraryPaused", false)
                            targetDb.saveSyncConfig(cfg)
                        }
                    }
                }
                JSONObject().put("ok", true)
            }
            "rescan" -> {
                val targetId = libraryId.ifBlank { active.id }
                val err = if (targetId == active.id) {
                    executeActiveRound(false).first
                } else {
                    withLibraryDb(targetId) { targetDb, entry, _ -> runInactiveRound(targetDb, entry, false) }
                }
                if (err != null) JSONObject().put("error", err) else JSONObject().put("ok", true)
            }
            "rescanAll" -> {
                val errors = ArrayList<String>()
                var scanned = 0
                for (entry in libraries.liveEntries()) {
                    val skipped = withLibraryDb(entry.id) { targetDb, _, _ ->
                        val c = targetDb.loadSyncConfig()
                        c.optBoolean("libraryPaused", false) || !c.optBoolean("librarySyncEnabled", true)
                    }
                    if (skipped) continue
                    val err = if (entry.id == active.id) {
                        executeActiveRound(false).first
                    } else {
                        withLibraryDb(entry.id) { targetDb, e, _ -> runInactiveRound(targetDb, e, false) }
                    }
                    scanned++
                    if (err != null && !err.contains("没有已授权共享")) errors.add("${entry.name}：$err")
                }
                if (scanned == 0) JSONObject().put("error", "没有可扫描的已启用资料库。")
                else if (errors.isNotEmpty()) JSONObject().put("error", errors.joinToString("；"))
                else JSONObject().put("ok", true).put("scanned", scanned)
            }
            "conflictsList" -> {
                withLibraryDb(libraryId) { targetDb, entry, _ ->
                    SyncConflicts.list(targetDb).put("libraryId", entry.id).put("libraryName", entry.name)
                }
            }
            "resolveConflict" -> {
                withLibraryDb(libraryId) { targetDb, entry, isActive ->
                    val (_, store) = SyncConflicts.resolve(targetDb, cmd)
                    if (isActive) publish()
                    JSONObject().put("ok", true).put("libraryId", entry.id).put("conflicts", store)
                }
            }
            "editLib" -> {
                val targetId = libraryId.ifBlank { active.id }
                val nextName = cmd.optString("name", "").trim()
                if (nextName.isNotEmpty()) {
                    val existing = libraries.entryById(targetId)
                    if (existing != null && existing.name != nextName) libraries.rename(targetId, nextName)
                }
                val hasGroup = cmd.has("group")
                val hasSyncEnabled = cmd.has("syncEnabled")
                updateLibraryFlags(
                    targetId,
                    paused = null,
                    syncEnabled = if (hasSyncEnabled) cmd.optBoolean("syncEnabled", true) else null,
                    group = if (hasGroup) cmd.optString("group", "") else null,
                )
                JSONObject().put("ok", true)
            }
            else -> JSONObject().put("error", "无效的资料库同步操作：$action")
        }
    }
}
