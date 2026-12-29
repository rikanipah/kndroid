package com.incremental.reading

import android.content.SharedPreferences
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** WebView 原生桥接薄路由层（KasaneriNative）：仅负责 JNI 入口转发至各领域服务，零重逻辑堆积。 */
internal class NativeBridge(
    private val page: LibraryPage,
    private val currentDb: () -> Db,
    reopenDb: () -> Unit,
    private val libraries: LibraryRegistry,
    onSwitchDb: (LibraryRegistry.Entry) -> Unit,
    installedVersion: String,
    assets: PrivateAssets,
    private val images: CardImages?,
    pairs: PairControl,
    private val noBackupDir: File,
    pickerProvider: () -> FolderPicker?,
    folderWarning: () -> Unit,
    syncReceipts: SharedPreferences,
    notifyProgress: (Int) -> Unit,
    private val dispatchAsync: (String, String) -> Unit,
    private val scheduler: SyncScheduler? = null,
    private val rustStorage: RustStorageHost? = null,
    private val notifyForceProgress: (String, String, Int) -> Unit = { _, _, _ -> },
    private val applyTheme: (Boolean) -> Unit,
) {
    private val db: Db get() = currentDb()
    private val syncAsyncPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "kasaneri-sync-async").apply { isDaemon = true }
    }
    private val asyncPayloads = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val libraryOps = NativeLibraryOps(
        page, currentDb, libraries, onSwitchDb, installedVersion, assets, images, folderWarning
    )
    internal val syncOps = NativeSyncOps(
        page, currentDb, reopenDb, libraries, installedVersion, assets, images, pairs,
        noBackupDir, pickerProvider, syncReceipts, notifyProgress, libraryOps::publish, scheduler, notifyForceProgress
    )

    private fun markLocalChange() {
        scheduler?.notifyLocalChange()
    }

    @JavascriptInterface fun firstLibrarySetup(): Boolean = libraries.firstLaunch && images != null
    @JavascriptInterface fun listLibraries(): String = page.access { libraries.listJson().toString() }
    @JavascriptInterface fun manageLibrary(action: String, id: String, value: String): String = libraryOps.manageLibrary(action, id, value)
    @JavascriptInterface fun createLibrary(name: String): String = libraryOps.createLibrary(name)
    @JavascriptInterface fun switchLibrary(id: String): String = libraryOps.switchLibrary(id)
    @JavascriptInterface fun renameLibrary(id: String, name: String): String = libraryOps.renameLibrary(id, name)
    @JavascriptInterface fun deleteLibrary(id: String): String = libraryOps.deleteLibrary(id)
    @JavascriptInterface fun loadSnapshot(): String = libraryOps.loadSnapshot()
    @JavascriptInterface fun trainingRows(): String = page.access { db.trainingRows(libraries.activeEntry().id) }
    @JavascriptInterface fun reviewStatistics(nodeId: String): String = page.access { db.reviewStatistics(nodeId) }
    @JavascriptInterface fun cardHistory(nodeId: String): String = page.access { db.cardHistory(nodeId) }
    @JavascriptInterface fun setTheme(theme: String) = applyTheme(theme == "dark")

    @JavascriptInterface
    fun commitProfiles(json: String) = page.access {
        images?.preserveReferences(json)
        db.commitProfiles(json)
        libraryOps.publish()
        markLocalChange()
    }

    @JavascriptInterface
    fun saveEditedSnapshot(id: String, json: String) = page.access {
        images?.preserveReferences(json)
        FileHistory.edit(db, id, json)
        libraryOps.publish()
        markLocalChange()
    }

    @JavascriptInterface
    fun saveSnapshot(json: String) = page.access {
        images?.preserveReferences(json)
        db.saveSnapshot(json)
        libraryOps.publish()
        markLocalChange()
    }

    @JavascriptInterface
    fun clearCardAlgorithm(snapshot: String, cardId: String): String = page.access {
        try {
            check(page.alone()) { "请先关闭其他资料库窗口。" }
            images?.preserveReferences(snapshot)
            db.clearCardAlgorithm(snapshot, cardId)
            libraryOps.publish()
            markLocalChange()
            "{}"
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "清除算法数据失败。").toString()
        }
    }

    @JavascriptInterface fun queueOp(json: String) = page.access { db.queueOp(json); markLocalChange() }

    @JavascriptInterface
    fun commitHold(snapshot: String, event: String): Boolean =
        page.access { db.commitStudy(snapshot, JSONArray().put(JSONObject(event)), "schedule").also { if (it) { libraryOps.publish(); markLocalChange() } } }

    @JavascriptInterface
    fun commitHolds(snapshot: String, events: String): Boolean = page.access {
        db.commitStudy(snapshot, JSONArray(events), "schedule").also {
            if (it) { libraryOps.publish(); markLocalChange() }
        }
    }

    @JavascriptInterface
    fun undoHold(snapshot: String, id: String): Boolean =
        page.access { db.undoStudy(snapshot, JSONArray().put(id), "schedule").also { if (it) { libraryOps.publish(); markLocalChange() } } }

    @JavascriptInterface
    fun commitReview(snapshot: String, events: String): Boolean =
        page.access { db.commitStudy(snapshot, JSONArray(events), "fsrs").also { if (it) { libraryOps.publish(); markLocalChange() } } }

    @JavascriptInterface
    fun undoReview(snapshot: String, ids: String): Boolean =
        page.access { db.undoStudy(snapshot, JSONArray(ids), "fsrs").also { if (it) { libraryOps.publish(); markLocalChange() } } }

    @JavascriptInterface
    fun commitLater(snapshot: String, events: String): Boolean =
        page.access { db.commitStudy(snapshot, JSONArray(events), "later").also { if (it) { libraryOps.publish(); markLocalChange() } } }

    @JavascriptInterface
    fun undoLater(snapshot: String, ids: String): Boolean =
        page.access { db.undoStudy(snapshot, JSONArray(ids), "later").also { if (it) { libraryOps.publish(); markLocalChange() } } }

    @JavascriptInterface
    fun commitReading(snapshot: String, event: String): Boolean =
        page.access { db.commitStudy(snapshot, JSONArray().put(JSONObject(event)), "reading").also { if (it) { libraryOps.publish(); markLocalChange() } } }

    @JavascriptInterface
    fun undoReading(snapshot: String, id: String): Boolean =
        page.access { db.undoStudy(snapshot, JSONArray().put(id), "reading").also { if (it) { libraryOps.publish(); markLocalChange() } } }

    /** 异步执行网络与同步操作，零阻塞 WebView JS 渲染主线程，完成后回调 window.__knNativeResolve。 */
    @JavascriptInterface
    fun syncAsyncCall(callId: String, op: String, argJson: String) {
        syncAsyncPool.execute {
            val reply = try {
                when (op) {
                    "syncStatus" -> syncOps.syncStatus()
                    "syncDiscoverLan" -> syncOps.syncDiscoverLan()
                    "syncProbePeers" -> syncOps.syncProbePeers()
                    "syncSaveConfig" -> syncOps.syncSaveConfig(argJson)
                    "syncRun" -> syncOps.syncRun(runCatching { JSONObject(argJson).optBoolean("full", false) }.getOrDefault(false))
                    "syncConflictsList" -> syncOps.syncConflictsList()
                    "syncConflictPeerHistory" -> syncOps.syncConflictPeerHistory(argJson)
                    "syncResolveConflict" -> syncOps.syncResolveConflict(argJson)
                    "syncShares" -> syncOps.syncShares(argJson)
                    "syncInspectForce" -> syncOps.syncInspectForce()
                    "syncExecuteForce" -> syncOps.syncExecuteForce(argJson)
                    "syncManageLibrary" -> syncOps.syncManageLibrary(argJson)
                    "coreOptimizeFsrs6Csv" -> CoreNative.optimizeFsrs6CsvJson(argJson)
                    "coreRetentionReport" -> CoreNative.retentionReportJson(argJson)
                    "coreStorageCall" -> {
                        val req = JSONObject(argJson)
                        val host = checkNotNull(rustStorage) { "Rust 存储宿主未初始化" }
                        page.access {
                            host.callActive(
                                libraries.activeEntry().id,
                                db,
                                req.getString("op"),
                                req.optJSONObject("args")?.toString() ?: "{}",
                            )
                        }
                    }
                    "coreSyncCall" -> {
                        val req = JSONObject(argJson)
                        RustSyncHost.call(req.getString("op"), req.optJSONObject("args")?.toString() ?: "{}")
                    }
                    "scaleReviewQueueHead" -> {
                        val req = JSONObject(argJson)
                        val deckId = req.optString("deckId", "").ifBlank { null }
                        val limit = req.optInt("limit", 50)
                        page.access { ScaleStore.reviewQueueHead(db, deckId, limit).toString() }
                    }
                    "scaleCardGet" -> {
                        val req = JSONObject(argJson)
                        page.access { ScaleStore.cardGet(db, req.optString("id", "")).toString() }
                    }
                    "scaleExportDb" -> {
                        page.access { ScaleStore.exportDb(db) ?: "{}" }
                    }
                    else -> JSONObject().put("error", "未知异步同步操作: $op").toString()
                }
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "同步操作失败").toString()
            }
            if (reply.length > 262_144) {
                asyncPayloads[callId] = reply
                dispatchAsync(callId, "__KN_PULL__")
            } else {
                dispatchAsync(callId, reply)
            }
        }
    }

    @JavascriptInterface fun takeAsyncPayload(callId: String): String = asyncPayloads.remove(callId) ?: "{}"

    @JavascriptInterface fun syncStatus(): String = syncOps.syncStatus()
    @JavascriptInterface fun syncSaveConfig(json: String): String = syncOps.syncSaveConfig(json)
    @JavascriptInterface fun syncDiscoverLan(): String = syncOps.syncDiscoverLan()
    @JavascriptInterface fun syncProbePeers(): String = syncOps.syncProbePeers()
    @JavascriptInterface fun syncRun(full: Boolean): String = syncOps.syncRun(full)
    @JavascriptInterface fun syncConflictsList(): String = syncOps.syncConflictsList()
    @JavascriptInterface fun syncResolveConflict(json: String): String = syncOps.syncResolveConflict(json)
    @JavascriptInterface fun syncShares(json: String): String = syncOps.syncShares(json)
    @JavascriptInterface fun syncInspectForce(): String = syncOps.syncInspectForce()
    @JavascriptInterface fun syncExecuteForce(overrideJson: String): String = syncOps.syncExecuteForce(overrideJson)
    @JavascriptInterface fun syncManageLibrary(json: String): String = syncOps.syncManageLibrary(json)

    // ---- 千万/亿级关系型引擎 JNI 路由（ScaleStore） ----

    @JavascriptInterface fun scaleInfo(): String = page.access { ScaleStore.info(db).toString() }
    @JavascriptInterface fun scaleBootstrap(): String = page.access { ScaleStore.bootstrap(db).toString() }
    @JavascriptInterface fun scaleTreeOutline(zone: String): String = page.access { ScaleStore.treeOutlineJson(db, zone) }

    @JavascriptInterface
    fun scaleTreeChildren(
        zone: String, containerId: String, parentId: String,
        afterSort: String, afterNid: String, limit: Int,
    ): String = page.access {
        ScaleStore.treeChildren(
            db, zone, containerId.ifBlank { null }, parentId.ifBlank { null },
            afterSort.toLongOrNull(), afterNid.toLongOrNull(), limit
        ).toString()
    }

    @JavascriptInterface
    fun scaleTreeChildrenSorted(
        zone: String, containerId: String, parentId: String, sortMode: String,
        afterSort: String, afterTitle: String, afterNid: String, limit: Int,
    ): String = page.access {
        ScaleStore.treeChildren(
            db, zone, containerId.ifBlank { null }, parentId.ifBlank { null },
            afterSort.toLongOrNull(), afterNid.toLongOrNull(), limit,
            sortMode.ifBlank { "default" }, afterTitle.ifBlank { null }
        ).toString()
    }

    @JavascriptInterface fun scaleIdleMaintenance(ftsBatch: Int): String = page.access { ScaleStore.idleMaintenance(db, ftsBatch).toString() }
    @JavascriptInterface fun scaleCardGet(id: String): String = page.access { (ScaleStore.cardGet(db, id) ?: JSONObject().put("missing", true)).toString() }
    @JavascriptInterface fun scaleCardSave(json: String): String = page.access { ScaleStore.cardSave(db, JSONObject(json)).toString().also { markLocalChange() } }

    @JavascriptInterface
    fun scaleBrowse(
        query: String, scope: String, containerId: String,
        afterUpdated: String, afterNid: String, limit: Int,
    ): String = page.access {
        ScaleStore.browse(
            db, query, scope, containerId.ifBlank { null },
            afterUpdated.toLongOrNull(), afterNid.toLongOrNull(), limit
        ).toString()
    }

    @JavascriptInterface fun scaleAllTags(): String = page.access { ScaleStore.allTags(db).toString() }

    @JavascriptInterface fun scaleFtsPump(batchSize: Int): String = page.access { ScaleStore.ftsPump(db, batchSize).toString() }
    @JavascriptInterface fun scaleStreamImportBatch(batchJson: String, deferFts: Boolean): String = page.access { ScaleStore.streamImportBatch(db, batchJson, deferFts).toString() }
    @JavascriptInterface fun scaleEdgeUpsertBatch(edgesJson: String): String = page.access { ScaleStore.edgeUpsertBatch(db, edgesJson).toString().also { markLocalChange() } }
    @JavascriptInterface fun scaleGraphNeighborhood(focusCardId: String, hops: Int, maxNodes: Int, maxEdges: Int): String = page.access { ScaleStore.graphNeighborhood(db, focusCardId.ifBlank { null }, hops, maxNodes, maxEdges).toString() }
    @JavascriptInterface fun scaleTodoQueueHead(folderId: String, limit: Int): String = page.access { ScaleStore.todoQueueHead(db, folderId.ifBlank { null }, limit).toString() }
    @JavascriptInterface fun scaleTodoGrade(payloadJson: String): String = page.access { ScaleStore.todoGrade(db, JSONObject(payloadJson)).toString().also { markLocalChange() } }
    @JavascriptInterface fun scaleReviewQueueHead(deckId: String, limit: Int): String = page.access { ScaleStore.reviewQueueHead(db, deckId.ifBlank { null }, limit).toString() }
    @JavascriptInterface fun scaleReviewGrade(payloadJson: String): String = page.access { ScaleStore.reviewGrade(db, JSONObject(payloadJson)).toString().also { markLocalChange() } }
    @JavascriptInterface fun scaleUndoReviewGrade(payloadJson: String): String = page.access { ScaleStore.undoReviewGrade(db, JSONObject(payloadJson)).toString().also { markLocalChange() } }
    @JavascriptInterface fun scaleUndoReadingGrade(payloadJson: String): String = page.access { ScaleStore.undoReadingGrade(db, JSONObject(payloadJson)).toString().also { markLocalChange() } }
    @JavascriptInterface fun scalePrereqDependents(id: String): String = page.access { ScaleStore.prereqDependents(db, id).toString() }
    @JavascriptInterface fun scaleStudyConfig(): String = page.access { ScaleStore.studyConfigJson(db).toString() }
    @JavascriptInterface fun scaleReviewLoadWindow(payloadJson: String): String = page.access { ScaleStore.reviewLoadWindow(db, JSONObject(payloadJson)).toString() }
    @JavascriptInterface fun scaleTodoCardScheduleMeta(payloadJson: String): String = page.access { ScaleStore.todoCardScheduleMeta(db, JSONObject(payloadJson)).toString() }
    @JavascriptInterface
    fun scaleCommitSnapshot(base: String, json: String, mode: String, id: String): String = page.access {
        try {
            if (mode == "clear") check(page.alone()) { "请先关闭其他资料库窗口。" }
            images?.preserveReferences(json)
            ScaleSnapshotWrite.commit(db, base, json, mode, id)
            libraryOps.publish()
            markLocalChange()
            "{}"
        } catch (error: Exception) {
            JSONObject().put("error", error.message ?: "关系库保存失败。").toString()
        }
    }

    @JavascriptInterface fun scaleExportDb(): String? = page.access { ScaleStore.exportDb(db) }

    /** 自动清理前的廉价判断：不解析整库快照，只扫描是否含回收站数据，避免冷启动触发整库解析。 */
    @JavascriptInterface
    fun trashPending(): Boolean = page.access {
        val raw = db.loadSnapshot()
        raw.contains("\"offlineTrash\"") || raw.contains("\"offlineDefaultTrashAt\"")
    }

    @JavascriptInterface fun scaleCardStateOp(payloadJson: String): String = page.access { ScaleStore.cardStateOp(db, JSONObject(payloadJson)).toString().also { markLocalChange() } }
    @JavascriptInterface fun scaleFsrs6TrainingCursor(deckId: String, sinceMs: Long, afterSeq: Long, limit: Int): String = page.access { ScaleStore.fsrs6TrainingCursor(db, deckId.ifBlank { null }, sinceMs, afterSeq, limit).toString() }
    @JavascriptInterface fun scaleFsrs6RescheduleBatch(updatesJson: String, refreshCounts: Boolean): String = page.access { ScaleStore.fsrs6RescheduleBatch(db, updatesJson, refreshCounts).toString().also { markLocalChange() } }

    @JavascriptInterface
    fun scaleInspectDesktopKnPath(path: String): String {
        val kn = File(path)
        return ScaleDesktopImport.inspectKnFile(kn, kn.parentFile!!).toString()
    }

    @JavascriptInterface
    fun scaleImportDesktopKnPath(path: String): String = page.access {
        val kn = File(path)
        val res = ScaleDesktopImport.importKnFile(db, kn, kn.parentFile!!, noBackupDir) { id ->
            images?.indexImported(id)
        }
        Thread {
            runCatching { page.access { ScaleStore.idleMaintenance(db, 500) } }
        }.apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        res.toString()
    }

    @JavascriptInterface fun scaleGenerateSynthetic(count: Int): String = page.access { ScaleStore.generateSyntheticScale(db, count).toString() }
    @JavascriptInterface fun scaleAuditQueryPlans(): String = page.access {
        rustStorage?.auditPlansJson(libraries.activeEntry().id, db)
            ?: ScaleStore.auditQueryPlans(db).toString()
    }
    @JavascriptInterface fun rustStorageInfo(): String = page.access {
        checkNotNull(rustStorage) { "Rust 存储宿主未初始化" }.infoJson(libraries.activeEntry().id, db)
    }
    @JavascriptInterface fun rustStorageInvariants(): String = page.access {
        checkNotNull(rustStorage) { "Rust 存储宿主未初始化" }.assertInvariantsJson(libraries.activeEntry().id, db)
    }
    @JavascriptInterface fun rustStorageAuditPlans(): String = page.access {
        checkNotNull(rustStorage) { "Rust 存储宿主未初始化" }.auditPlansJson(libraries.activeEntry().id, db)
    }
    @JavascriptInterface fun rustStorageCall(op: String, argsJson: String): String = page.access {
        checkNotNull(rustStorage) { "Rust 存储宿主未初始化" }.callActive(libraries.activeEntry().id, db, op, argsJson)
    }
    @JavascriptInterface fun rustSyncCall(op: String, argsJson: String): String = RustSyncHost.call(op, argsJson)
    @JavascriptInterface fun scaleSyncOpDelta(peerId: String, afterSeq: String, limit: Int): String = page.access { ScaleStore.syncOpDelta(db, peerId, afterSeq.toLongOrNull(), limit).toString() }
    @JavascriptInterface fun scaleSyncAckCursor(peerId: String, opSeq: Long, contentSeq: Long): String = page.access { ScaleStore.syncAckCursor(db, peerId, opSeq, contentSeq).toString() }
}
