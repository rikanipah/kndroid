package com.incremental.reading

import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
/** 已接收的 PC 库独占一个 Rust 连接。只暴露已接入的方法，禁止回退到旧库。 */
internal class RustLibraryBridge(
    private val page: LibraryPage,
    private val root: File,
    private val libraries: LibraryRegistry,
    private var active: LibraryRegistry.Entry,
    private val theme: (Boolean) -> Unit = {},
) : AutoCloseable, RustRestoreHost {
    private var images: CardImages? = null
    companion object {
        private fun mountedDir(root: File, entry: LibraryRegistry.Entry): File? {
            if (!entry.id.matches(Regex("[a-zA-Z0-9_-]+"))) return null
            return File(root, entry.id).takeIf { it.isDirectory && it.canonicalFile.parentFile == root.canonicalFile }
        }
        fun mounted(page: LibraryPage, files: File, libraries: LibraryRegistry,
                    active: LibraryRegistry.Entry, theme: (Boolean) -> Unit): RustLibraryBridge? {
            val root = File(files, "kn-v48-live")
            mountedDir(root, active) ?: return null
            return RustLibraryBridge(page, root, libraries, active, theme)
        }
    }
    private var transfer: MountedBackupTransfer? = null
    private var restore: MountedRestoreTransfer? = null
    private var optimizer: MountedOptimizer? = null
    private var pageView: android.webkit.WebView? = null
    private var syncHost: MountedSyncHost? = null
    private var syncAsync: MountedSyncAsync? = null
    @Synchronized private fun host(): MountedSyncHost = syncHost ?: createHost(checkNotNull(pageView).context.applicationContext)
    private fun createHost(context: android.content.Context) = MountedSyncHost(
        context.noBackupFilesDir, mountedPackageVersion(context), { active.id },
        sharedId = { mountedSharedId() },
        { op, args, expected -> storageCall(op, args, expected) }, { storageSession() },
        uniqueName = { desired, existing ->
            CoreNative.callDomain(
                "uniqueName",
                JSONObject().put("desired", desired).put("existing", JSONArray(existing)).put("maxLength", 80),
            ) as String
        },
        createSharedLibrary = ::createSharedMounted,
    ).also { syncHost = it }
    private fun mountedSharedId(): String = mountedDir(root, active)?.let {
        runCatching { JSONObject(File(it, ".kasaneri-identity.json").readText()).optString("sharedId") }.getOrNull()
    }?.trim().orEmpty().ifEmpty { active.id }
    @Synchronized private fun syncWorker(): MountedSyncAsync = syncAsync ?: MountedSyncAsync({ storageSession() }) { op, argJson ->
        when (op) {
            "syncRun" -> host().run(argJson)
            "syncDiscoverLan" -> host().discover()
            "syncProbePeers" -> host().probe()
            "syncShares" -> host().shares(argJson)
            "syncConflictPeerHistory" -> host().peerHistory(argJson)
            "syncInspectForce", "syncExecuteForce" -> JSONObject().put("error", "当前挂载库暂不支持强制同步").toString()
            else -> JSONObject().put("error", "未知挂载同步操作：$op").toString()
        }
    }.also { syncAsync = it }
    internal fun storageCall(op: String, args: JSONObject, expected: String): Any = page.access {
        check(!closed && active.mountedV48) { "资料库已关闭。" }
        val session = current()
        check(expected == session.toString()) { "资料库已切换，请重新打开卡片。" }
        val data = invoke(op, args, session).get("data")
        if (op == "mobileInfo" && data is JSONObject) data.put("rev", "$session:" + data.getString("rev"))
        data
    }
    @JavascriptInterface fun mountedSyncAsync(callId: String, op: String, json: String, session: String) {
        val view = checkNotNull(pageView) { "页面未就绪。" }
        syncWorker().dispatch(view, callId, op, json, session)
    }
    @JavascriptInterface fun rustOptimizerAsync(id: String, op: String, args: String, session: String) {
        checkNotNull(optimizer).run(id, op, args, session)
    }
    fun backupResult(uri: android.net.Uri?) { transfer?.result(uri) }
    fun restoreResult(uri: android.net.Uri?) { restore?.restoreResult(uri) }
    private fun deliver(view: android.webkit.WebView, data: JSONObject) {
        val payload = data.toString()
        view.post {
            if (view.url == CardImages.PAGE) view.evaluateJavascript("window.__knTransferResult?.($payload)", null)
        }
    }
    private fun restoreFailure(e: Exception): JSONObject {
        val message = if (e is IllegalStateException || e is IllegalArgumentException) e.message else null
        return JSONObject().put("error", message?.takeIf { it.any { c -> c.code > 255 } }
            ?: "无法恢复 .kn 备份，请检查文件格式、授权及可用空间。")
    }
    fun attach(activity: MainActivity, view: android.webkit.WebView): CardImages {
        pageView = view
        optimizer = MountedOptimizer(view, ::storageSession)
        val cardImages = CardImages(activity, view, libraries.imageStorage)
        // 同一 KasaneriTransfer 对象承接导出与恢复：start(空串) 走恢复、start(id) 走导出，请求码与状态各自独立。
        val backed = MountedBackupTransfer(activity, view, page, this)
        val restoreTransfer = MountedRestoreTransfer(
            activity, ContentRestoreDocuments(activity.contentResolver), view, page, this,
            object : RestoreRegistry {
                override fun activeEntry(): LibraryRegistry.Entry = libraries.activeEntry()
                override fun registerMounted(previous: String, id: String, name: String, dir: File): LibraryRegistry.Entry =
                    libraries.registerMounted(previous, id, name, dir)
            },
        ) { data -> deliver(view, data) }
        transfer = backed
        restore = restoreTransfer
        view.addJavascriptInterface(object {
            @JavascriptInterface fun start(id: String): Boolean = when {
                id.isEmpty() -> backed.idle() && restoreTransfer.start(id)
                else -> restoreTransfer.idle() && backed.idle() && backed.start(id)
            }
            @JavascriptInterface fun confirm(name: String, folder: String, ticket: String) {
                val response = try {
                    restoreTransfer.confirm(ticket, name)
                } catch (e: Exception) {
                    restoreFailure(e)
                }
                deliver(view, response)
            }
            @JavascriptInterface fun discard() {
                backed.discard()
                restoreTransfer.discardCurrent()
            }
        }, "KasaneriTransfer")
        images = cardImages
        view.webViewClient = object : android.webkit.WebViewClient() {
            override fun shouldInterceptRequest(v: android.webkit.WebView, request: android.webkit.WebResourceRequest) =
                media(request) ?: BundledAssetLoader.intercept(v.context.assets, request.url)
                    ?: super.shouldInterceptRequest(v, request)
        }
        view.addJavascriptInterface(this, "KasaneriNative")
        view.addJavascriptInterface(CoreJsBridge(), "KasaneriCore")
        view.addJavascriptInterface(cardImages, "CardImages")
        return cardImages
    }
    // 文件与字节范围只在本机流式读取，路径不经过页面。
    private fun media(request: android.webkit.WebResourceRequest): android.webkit.WebResourceResponse? {
        val uri = request.url
        if (uri.host != "card-images.invalid") return null
        val id = uri.path?.removePrefix("/").orEmpty()
        val range = request.requestHeaders.entries.firstOrNull { it.key.equals("Range", true) }?.value
        val headers = mapOf("Cache-Control" to "no-store")
        return runCatching {
            page.access {
                check(uri.scheme == "https" && request.method == "GET")
                val session = current()
                uri.getQueryParameter("kn")?.let { check(it == session.toString()) }
                val asset = invoke("mobileAssetStream", JSONObject().put("id", id), session).getJSONObject("data")
                CardMedia.serve(File(asset.getString("path")), asset.getString("mime"), range).apply {
                    responseHeaders = responseHeaders + headers
                }
            }
        }.getOrElse { android.webkit.WebResourceResponse("text/plain", "UTF-8", 404, "Missing", headers, null) }
    }

    private var handle: Long? = null
    private var closed = false

    private fun invoke(op: String, args: JSONObject = JSONObject(), target: Long? = handle): JSONObject {
        return RustLibraryStorage.invoke(op, args, target)
    }

    private fun open(entry: LibraryRegistry.Entry): Long {
        val dir = checkNotNull(mountedDir(root, entry)) { "未找到已接入的资料库。" }
        return invoke("openPcTransfer", JSONObject().put("dataDir", dir.absolutePath), null)
            .getJSONObject("data").getLong("handle")
    }

    private fun current(): Long {
        check(!closed) { "资料库已关闭" }
        return handle ?: open(active).also { handle = it }
    }
    /** 后台预热：与 WebView 创建并行打开挂载资料库，首屏 JS 第一次调用时无需再等打开。 */
    fun prewarm() { Thread({ runCatching { storageSession() } }, "kasaneri-boot-open").apply { isDaemon = true }.start() }

    private fun call(op: String, args: JSONObject = JSONObject()): String = page.access {
        val session = current()
        val data = invoke(op, args, session).get("data")
        if (op == "mobileInfo" && data is JSONObject) data.put("rev", "$session:" + data.getString("rev"))
        data.toString()
    }

    private fun listing(): JSONObject {
        val items = org.json.JSONArray()
        val removed = org.json.JSONArray()
        for (entry in libraries.mountedEntries()) {
            val row = JSONObject().put("id", entry.id).put("name", entry.name).put("active", entry.id == active.id)
                .put("path", "应用存储/kn-v48-live/" + entry.id).put("external", false).put("pending", false)
            if (entry.detached) removed.put(row) else if (mountedDir(root, entry) != null) items.put(row)
        }
        return JSONObject().put("activeId", active.id).put("libraries", items).put("removed", removed)
            .put("folders", org.json.JSONArray()).put("name", active.name)
    }

    fun backupTicket(id: String): String = page.access {
        check(page.alone() && id == active.id && active.mountedV48 && libraries.activeEntry() == active) {
            "当前挂载资料库已变化，请重新导出。"
        }
        current().toString()
    }

    fun packBackup(id: String, ticket: String, output: File) = page.access {
        check(backupTicket(id) == ticket) { "资料库已切换，请重新导出。" }
        val source = checkNotNull(mountedDir(root, active)) { "挂载目录已失效。" }
        check(!output.exists()) { "备份目标已存在。" }
        RustSyncHost.packBackup(source.absolutePath, output.absolutePath, active.name)
        Unit
    }

    /** 共享 Rust 引擎校验 .kn 备份包内容、附件与层级，返回检视摘要。 */
    override fun inspectPackage(knPath: String): JSONObject = page.access {
        check(!closed) { "资料库已关闭。" }
        RustSyncHost.inspectPackage(knPath)
    }

    /** 共享 Rust 引擎导入 .kn 至全新目录；由登记方在成功后写入资料库登记表并回收暂存文件。 */
    override fun importPackage(knPath: String, targetDir: String): JSONObject = page.access {
        check(!closed && page.alone() && active.mountedV48 && libraries.activeEntry() == active) {
            "当前挂载资料库已变化，请重新恢复。"
        }
        current()
        check(mountedDir(root, active) != null) { "挂载目录已失效。" }
        check(java.nio.file.Files.notExists(File(targetDir).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            "恢复目标目录已存在。"
        }
        RustSyncHost.importPackage(knPath, targetDir)
    }

    @JavascriptInterface fun renameLibrary(id: String, name: String): String = page.access {
        try {
            check(!closed) { "资料库已关闭。" }
            val updated = libraries.renameMounted(active.id, id, name)
            if (active.id == id) active = updated
            listing().put("name", updated.name).toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "重命名失败。").toString()
        }
    }

    @JavascriptInterface fun switchLibrary(id: String): String = page.access {
        try {
            check(transfer?.idle() != false && restore?.idle() != false) { "请等待备份或恢复完成。" }
            check(!closed && page.alone()) { "请关闭其他资料库窗口后再切换。" }
            if (active.id != id) {
                val entry = checkNotNull(libraries.entryById(id)) { "目标资料库不存在。" }
                val next = open(entry)
                try {
                    libraries.selectMounted(active.id, entry)
                } catch (e: Exception) {
                    invoke("close", target = next)
                    throw e
                }
                val previous = handle
                handle = next
                active = entry
                previous?.let { invoke("close", target = it) }
            }
            listing().toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "切换资料库失败。").toString()
        }
    }

    private fun newMounted(name: String): LibraryRegistry.Entry {
        check(transfer?.idle() != false && restore?.idle() != false) { "请等待备份或恢复完成。" }
        return libraries.mountedCreate(active.id, java.util.UUID.randomUUID().toString(), name, RustLibraryStorage::initialize)
    }

    // 接受桌面共享邀请时按邀请 sharedId 建库，目录身份与桌面一致；已有同标识库直接复用。
    private fun createSharedMounted(sharedId: String, name: String): String = page.access {
        check(!closed) { "资料库已关闭。" }
        check(UUID.fromString(sharedId).toString() == sharedId) { "共享标识无效。" }
        MountedRegistry.requireAlone(page.alone())
        val existing = libraries.mountedEntries().firstOrNull { it.id == sharedId }
        if (existing != null) {
            if (existing.detached) libraries.mountedAttach(sharedId)
            return@access sharedId
        }
        check(transfer?.idle() != false && restore?.idle() != false) { "请等待备份或恢复完成。" }
        libraries.mountedCreate(active.id, sharedId, name) { dir ->
            RustLibraryStorage.initialize(dir)
            File(dir, ".kasaneri-identity.json").writeText(
                JSONObject().put("schemaVersion", 1).put("sharedId", sharedId).toString(),
            )
        }
        sharedId
    }

    private fun manageMounted(action: String, id: String, value: String): String = try {
        page.access {
            check(!closed) { "资料库已关闭。" }
            MountedRegistry.requireAlone(page.alone())
            when (action) {
                "create" -> listing().put("createdId", newMounted(value).id).toString()
                "detach" -> {
                    libraries.mountedDetach(active.id, id)
                    listing().toString()
                }
                else -> {
                    libraries.mountedAttach(id)
                    listing().toString()
                }
            }
        }
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "资料库操作失败。").toString()
    }

    @JavascriptInterface fun createLibrary(name: String): String = try {
        page.access {
            check(!closed) { "资料库已关闭。" }
            MountedRegistry.requireAlone(page.alone())
            val entry = newMounted(name)
            val next = open(entry)
            try {
                libraries.selectMounted(active.id, entry)
            } catch (e: Exception) {
                invoke("close", target = next)
                throw e
            }
            handle?.let { invoke("close", target = it) }
            handle = next
            active = entry
            listing().put("name", entry.name).toString()
        }
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "新建资料库失败。").toString()
    }

    @JavascriptInterface fun deleteLibrary(id: String): String = try {
        page.access {
            check(!closed) { "资料库已关闭。" }
            MountedRegistry.requireAlone(page.alone())
            val next = libraries.mountedDelete(id)
            listing().put("name", next.name).toString()
        }
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "删除资料库失败。").toString()
    }

    override fun close() {
        optimizer?.close()
        transfer?.close()
        restore?.close()
        syncHost?.close()
        syncAsync?.close()
        pageView = null
        synchronized(LibraryAccess) {
            if (!closed) {
                closed = true
                if (handle != null) invoke("close")
                handle = null
            }
        }
    }

    @JavascriptInterface fun firstLibrarySetup() = false
    @JavascriptInterface fun setTheme(value: String) = theme(value == "dark")
    @JavascriptInterface fun listLibraries(): String = page.access { listing().toString() }
    @JavascriptInterface fun storageSession(): String = page.access { current().toString() }
    @JavascriptInterface fun scaleInfo() = call("mobileInfo")
    @JavascriptInterface fun scaleBootstrap() = call("mobileBootstrap")
    @JavascriptInterface fun loadSnapshot(): String = page.access {
        // 仅返回首屏容器与设置。空数组满足离线引擎切库契约，卡片均走分页查询。
        JSONObject(scaleBootstrap()).put("cards", org.json.JSONArray()).toString()
    }
    @JavascriptInterface fun scaleStudyConfig() = scaleBootstrap()
    @JavascriptInterface fun scaleAllTags() = call("mobileTags")
    @JavascriptInterface fun scaleCardHistory(id: String, category: String) =
        call("mobileCardHistory", JSONObject().put("id", id).put("category", category))
    @JavascriptInterface fun scaleCardGet(id: String) = call("mobileCardGet", JSONObject().put("id", id))
    @JavascriptInterface fun scaleCardSave(json: String) = write("mobileCardSave", json)
    @JavascriptInterface fun scaleCardStateOp(json: String) = write("mobileCardStateOp", json)
    @JavascriptInterface fun rustReadingPoint(json: String) = write("mobileReadingPoint", json)
    @JavascriptInterface fun rustReschedule(json: String) = write("mobileReschedule", json)
    @JavascriptInterface fun rustSyncStatus(json: String) = host().status(json)
    @JavascriptInterface fun rustSyncIndex(json: String) = write("mobileSyncIndex", json)
    @JavascriptInterface fun rustSyncExportOps(json: String) = write("mobileSyncExportOps", json)
    @JavascriptInterface fun rustSyncApplyOps(json: String) = write("mobileSyncApplyOps", json)
    @JavascriptInterface fun rustSyncCursor(json: String) = write("mobileSyncCursor", json)
    @JavascriptInterface fun rustSyncConflictsList(json: String) = write("mobileSyncConflictsList", json)
    @JavascriptInterface fun rustSyncConflictDetail(json: String) = write("mobileSyncConflictDetail", json)
    @JavascriptInterface fun rustSyncScheduleResolve(json: String) = write("mobileSyncScheduleResolve", json)
    @JavascriptInterface fun rustSyncTreeConflicts(json: String): String = page.access {
        check(!closed && active.mountedV48) { "资料库已关闭。" }
        val session = JSONObject(json).optString("storageSession")
        MountedTreeExchange.bridgeList(json, storageSession()) { op, args -> storageCall(op, args, session) }
    }
    @JavascriptInterface fun rustSyncTreeResolve(json: String): String = page.access {
        check(!closed && active.mountedV48) { "资料库已关闭。" }
        val session = JSONObject(json).optString("storageSession")
        MountedTreeExchange.bridgeResolve(json, storageSession()) { op, args -> storageCall(op, args, session) }
    }
    @JavascriptInterface fun rustSyncContentConflicts(json: String) = write("mobileContentConflictsList", json)
    @JavascriptInterface fun rustSyncContentResolve(json: String) = write("mobileContentResolve", json)
    @JavascriptInterface fun rustSettingsSyncExport(json: String) = write("mobileSettingsSyncExport", json)
    @JavascriptInterface fun rustSettingsSyncReceive(json: String) = write("mobileSettingsSyncReceive", json)
    @JavascriptInterface fun rustSettingsSyncConflicts(json: String) = write("mobileSettingsSyncConflicts", json)
    @JavascriptInterface fun rustSettingsSyncResolveConflict(json: String) = write("mobileSettingsSyncResolveConflict", json)
    @JavascriptInterface fun rustDeckSyncExport(json: String) = write("mobileDeckSyncExport", json)
    @JavascriptInterface fun rustDeckSyncReceive(json: String) = write("mobileDeckSyncReceive", json)
    @JavascriptInterface fun rustDeckSyncConflicts(json: String) = write("mobileDeckSyncConflicts", json)
    @JavascriptInterface fun rustDeckSyncResolveConflict(json: String) = write("mobileDeckSyncResolveConflict", json)
    @JavascriptInterface fun rustClearMarkersCollect(json: String) = write("mobileClearMarkersCollect", json)
    @JavascriptInterface fun rustClearMarkersApply(json: String) = write("mobileClearMarkersApply", json)
    @JavascriptInterface fun rustClearRatingsList(json: String) = write("mobileClearRatingsList", json)
    @JavascriptInterface fun rustClearRatingsResolve(json: String) = write("mobileClearRatingsResolve", json)
    @JavascriptInterface fun rustClearDecisionsCollect(json: String) = write("mobileClearDecisionsCollect", json)
    @JavascriptInterface fun rustClearDecisionsApply(json: String) = write("mobileClearDecisionsApply", json)
    @JavascriptInterface fun rustTrainingCursor(json: String) = write("mobileTrainingCursor", json)
    @JavascriptInterface fun rustProfilesSave(json: String) = write("mobileProfilesSave", json)
    @JavascriptInterface fun rustSettingsSave(json: String) = write("mobileSettingsSave", json)
    @JavascriptInterface fun rustDeckSettingsSave(json: String) = write("mobileDeckSettingsSave", json)
    @JavascriptInterface fun rustReference(json: String) = write("mobileReference", json)
    @JavascriptInterface fun rustReset(json: String) = write("mobileReset", json)
    @JavascriptInterface fun rustOpenDiary(json: String) = write("mobileOpenDiary", json)
    @JavascriptInterface fun rustZoneCreate(json: String) = write("mobileZoneCreate", json)
    @JavascriptInterface fun rustZoneRename(json: String) = write("mobileZoneRename", json)
    @JavascriptInterface fun rustZoneRemove(json: String) = write("mobileZoneRemove", json)
    @JavascriptInterface fun rustZoneUndo(json: String) = write("mobileZoneUndo", json)
    @JavascriptInterface fun rustBatchCards(json: String) = write("mobileBatchCards", json)
    @JavascriptInterface fun rustMoveNode(json: String) = write("mobileMoveNode", json)
    @JavascriptInterface fun rustChangeCardKind(json: String) = write("mobileChangeCardKind", json)
    @JavascriptInterface fun rustSetRelatedEdge(json: String) = write("mobileSetRelatedEdge", json)
    @JavascriptInterface fun rustRemoveRelatedEdge(json: String) = write("mobileRemoveRelatedEdge", json)
    @JavascriptInterface fun rustSetPrerequisite(json: String) = write("mobileSetPrerequisite", json)
    @JavascriptInterface fun rustMemoryTree(json: String) = call("mobileMemoryTree", JSONObject(json))
    @JavascriptInterface fun rustReviewSelected(json: String) = call("mobileReviewSelected", JSONObject(json))
    @JavascriptInterface fun rustReviewHead(json: String) = call("mobileReviewQueue", JSONObject(json))
    @JavascriptInterface fun scaleReviewGrade(json: String) = write("mobileReviewGrade", json)
    @JavascriptInterface fun scaleUndoReviewGrade(json: String) = write("mobileReviewUndo", json)
    @JavascriptInterface fun scaleReviewLoadWindow(json: String) = call("mobileReviewLoads", JSONObject(json))
    @JavascriptInterface fun scalePrereqDependents(id: String) = call("mobileReviewChoices", JSONObject().put("id", id))
    @JavascriptInterface fun scaleTodoGrade(json: String) = write("mobileTodoGrade", json)
    @JavascriptInterface fun scaleUndoReadingGrade(json: String) = write("mobileTodoUndo", json)
    @JavascriptInterface fun scaleTodoCardScheduleMeta(json: String) = call("mobileTodoMeta", JSONObject(json))
    @JavascriptInterface fun rustTodoHead(json: String) = call("mobileTodoQueue", JSONObject(json))

    private fun write(op: String, json: String): String = page.access {
        val args = JSONObject(json)
        check(!closed && active.mountedV48) { "资料库已关闭。" }
        check(args.optString("storageSession") == storageSession()) { "资料库已切换，请重新打开卡片。" }
        val session = current()
        if (op == "mobileCardSave") {
            for (asset in images?.stagedAssets().orEmpty()) {
                invoke("mobileAssetInstall", JSONObject().put("id", asset.id).put("mime", asset.mime)
                    .put("filename", asset.filename).put("size", asset.file.length())
                    .put("sourcePath", asset.file.absolutePath), session)
                images?.assetInstalled(asset.id)
            }
        }
        val data = invoke(op, args, session).get("data")
        if (op == "mobileInfo" && data is JSONObject) data.put("rev", "$session:" + data.getString("rev"))
        data.toString()
    }
    @JavascriptInterface fun scaleTreeOutline(zone: String) = call("mobileOutline", JSONObject().put("zone", zone))

    @JavascriptInterface fun scaleTreeChildren(
        zone: String, containerId: String, parentId: String, afterSort: String, afterNid: String, limit: Int,
    ) = scaleTreeChildrenSorted(zone, containerId, parentId, "default", afterSort, "", afterNid, limit)
    @JavascriptInterface fun scaleTreeChildrenSorted(
        zone: String, containerId: String, parentId: String, sortMode: String,
        afterSort: String, afterTitle: String, afterNid: String, limit: Int,
    ) = call("mobileTree", JSONObject().put("zone", zone).put("containerId", containerId)
        .put("parentId", parentId).put("sortMode", sortMode).put("afterSort", afterSort.toLongOrNull())
        .put("afterTitle", afterTitle).put("afterNid", afterNid.toLongOrNull()).put("limit", limit))
    @JavascriptInterface fun scaleBrowse(
        query: String, scope: String, containerId: String, afterUpdated: String, afterNid: String, limit: Int,
    ) = call("mobileBrowse", JSONObject().put("zone", scope).put("query", query)
        .put("containerId", containerId).put("afterSort", afterUpdated.toLongOrNull())
        .put("afterNid", afterNid.toLongOrNull()).put("limit", limit))
    @JavascriptInterface fun rustGraph(json: String) = call("mobileGraphNeighborhood", JSONObject(json))
    @JavascriptInterface fun rustStats(json: String) = call("mobileStats", JSONObject(json))
    @JavascriptInterface fun scaleGraphNeighborhood(centerId: String, depth: Int, limit: Int, maxEdges: Int) =
        call("mobileGraphNeighborhood", JSONObject().put("scope", "local").put("centerId", centerId)
            .put("depth", depth).put("limit", limit).put("maxEdges", maxEdges))
    @JavascriptInterface fun rustStorageInfo() = call("info")
    @JavascriptInterface fun rustStorageInvariants() = call("assertInvariants")
    @JavascriptInterface fun trashPending(): Boolean =
        JSONObject(call("mobileTrashPending")).optBoolean("pending", false)
    @JavascriptInterface fun manageLibrary(action: String, id: String, value: String): String {
        if (action == "create" || action == "detach" || action == "attach") return manageMounted(action, id, value)
        // 挂载库未注册旧绑定同步宿主，预检通过后由本库的回收站事务处理删除。
        if (action in setOf("boundDeletePreview", "boundBranchPreview", "boundBatchPreview")) {
            return page.access {
                if (id != active.id) JSONObject().put("error", "资料库已切换，请重试。").toString()
                else JSONObject().put("bound", false).toString()
            }
        }
        if (action !in setOf("trashList", "trashMove", "trashRestore", "trashPurge", "trashCleanup", "trashDays")) {
            return JSONObject().put("error", "当前挂载库暂不支持该管理操作。").toString()
        }
        return runCatching {
            page.access {
                if (id.isNotBlank() && id != active.id) error("只能操作当前活动资料库。")
                invoke("mobileTrash", JSONObject().put("action", action).put("value", value), current())
                    .get("data").toString()
            }
        }.getOrElse { JSONObject().put("error", it.message ?: action).toString() }
    }
}