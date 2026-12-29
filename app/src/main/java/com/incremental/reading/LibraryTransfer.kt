package com.incremental.reading

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebView
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import org.json.JSONArray
import org.json.JSONObject

internal class LibraryTransfer(
    private val host: Activity,
    private val view: WebView,
    private val page: LibraryPage,
    private val libraries: LibraryRegistry,
    private val images: CardImages,
    private val picker: FolderPicker,
    private val assets: PrivateAssets,
    private val publish: () -> Unit,
    private val cleanupOriginals: (Db) -> Unit,
    private val currentDb: () -> Db
) {
    companion object {
        const val REQUEST = 8422
        const val LEGACY_TRANSFER_CANCELLED = "已取消资料库合并与局部传输，请使用整库备份或设备间同步。"
        private val initialized = AtomicBoolean()
    }

    private enum class Action { EXPORT_FULL, IMPORT_NEW, IMPORT_MERGE, EXPORT_SELECTIVE }

    private data class StagedMerge(
        val file: File,
        val plan: PortableLibrary.Plan,
        val libraryId: String
    )

    init {
        // 上次进程在确认导入前退出时，回收本功能留下的临时副本。
        if (initialized.compareAndSet(false, true)) {
            host.cacheDir.listFiles()?.filter {
                it.isFile && it.name.startsWith("kn-transfer-") && it.name.endsWith(".part")
            }?.forEach { it.delete() }
        }
    }

    private val busy = AtomicBoolean()
    private var selection: LibraryRegistry.Entry? = null
    private var action: Action = Action.EXPORT_FULL
    private var pendingExportSelection: SelectiveTransfer.ExportSelection? = null
    private data class StagedImport(
        val file: File,
        val plan: PortableLibrary.Plan,
        val archive: File?,
        val scaleDirect: Boolean = false
    ) {
        fun discard() {
            file.delete()
            if (archive != file) archive?.delete()
        }
    }

    @Volatile private var staged: StagedImport? = null
    @Volatile private var stagedMerge: StagedMerge? = null

    fun idle() = !busy.get() && staged == null && stagedMerge == null

    private fun ready() = page.alone() && !host.isFinishing && !host.isDestroyed

    private fun safeFileName(name: String) =
        name.map { if (it in "\\/:*?\"<>|") '_' else it }.joinToString("")

    private fun notifyPage(data: JSONObject, afterReady: (() -> Unit)? = null) = host.runOnUiThread {
        busy.set(false)
        if (ready() && view.url == CardImages.PAGE) {
            view.evaluateJavascript("window.__knTransferResult?.($data)", null)
        } else discard()
        afterReady?.invoke()
    }

    private fun failure(e: Exception) {
        val msg = if (e is IllegalStateException || e is IllegalArgumentException) e.message else null
        notifyPage(
            JSONObject().put(
                "error",
                msg?.takeIf { it.any { c -> c.code > 255 } }
                    ?: "无法读写安卓资料库，请检查文件格式、授权及可用空间。"
            )
        )
    }

    private fun discardStagedMerge() {
        val old = stagedMerge
        stagedMerge = null
        old?.file?.delete()
    }

    @JavascriptInterface
    fun start(id: String) = host.runOnUiThread {
        if (view.url != CardImages.PAGE || !busy.compareAndSet(false, true)) return@runOnUiThread
        try {
            check(ready()) { "请先关闭其他资料库窗口。" }
            val entry = libraries.activeEntry()
            val importing = id.isEmpty()
            check(importing || id == entry.id) { "当前资料库已变化，请重试。" }
            action = if (importing) Action.IMPORT_NEW else Action.EXPORT_FULL
            pendingExportSelection = null
            selection = entry
            val intent = Intent(if (importing) Intent.ACTION_OPEN_DOCUMENT else Intent.ACTION_CREATE_DOCUMENT)
            intent.addCategory(Intent.CATEGORY_OPENABLE)
            intent.type = if (importing) "*/*" else "application/octet-stream"
            if (!importing) {
                intent.putExtra(Intent.EXTRA_TITLE, "备份-${safeFileName(entry.name)}.kn")
            }
            host.startActivityForResult(intent, REQUEST)
        } catch (e: Exception) {
            selection = null
            pendingExportSelection = null
            failure(e)
        }
    }

    private fun rejectLegacyTransfer() = host.runOnUiThread {
        busy.set(false)
        selection = null
        pendingExportSelection = null
        discardStagedMerge()
        if (ready() && view.url == CardImages.PAGE) {
            view.evaluateJavascript(
                "window.__knTransferResult?.(${JSONObject().put("error", LEGACY_TRANSFER_CANCELLED)})",
                null
            )
        }
    }

    @JavascriptInterface
    fun startMerge() = rejectLegacyTransfer()

    @JavascriptInterface
    fun startSelectiveExport(libraryId: String, payloadJson: String) = rejectLegacyTransfer()

    fun result(uri: Uri?) {
        val selected = selection ?: return
        val currentAction = action
        val exportSel = pendingExportSelection
        selection = null
        pendingExportSelection = null
        if (currentAction == Action.IMPORT_MERGE || currentAction == Action.EXPORT_SELECTIVE) {
            rejectLegacyTransfer()
            return
        }
        if (uri == null) return notifyPage(JSONObject().put("cancel", true))
        Thread {
            var temp: File? = null
            try {
                require(uri.scheme == "content" && ready())
                val file = File.createTempFile("kn-transfer-", ".part", host.cacheDir)
                temp = file
                val resolver = host.contentResolver
                var postCleanupDb: Db? = null
                val response = when (currentAction) {
                    Action.IMPORT_NEW -> {
                        checkNotNull(resolver.openInputStream(uri)).use { input ->
                            file.outputStream().use { PortableLibrary.copy(input, it, file.parentFile!!.usableSpace) }
                        }
                        val versions = DesktopArchives.list(file)
                        if (versions.isEmpty()) previewVersion(file, null) else chooseVersion(file, versions)
                        temp = null
                        return@Thread
                    }

                    Action.IMPORT_MERGE -> {
                        checkNotNull(resolver.openInputStream(uri)).use { input ->
                            file.outputStream().use { PortableLibrary.copy(input, it, file.parentFile!!.usableSpace) }
                        }
                        val inspected = PortableLibrary.inspect(file, ::readDesktopPackage)
                        val plan = SelectiveTransfer.planForMerge(inspected)
                        val preview = page.access {
                            check(ready() && libraries.activeEntry() == selected) { "资料库已切换，请重新导入。" }
                            val db = currentDb()
                            check(db.databaseName == selected.dbName) { "资料库已切换，请重新导入。" }
                            SelectiveTransfer.inspectMergePreview(db.loadSnapshot(), plan)
                        }
                        if (plan.referencesOnly) {
                            val srcCards = JSONObject(plan.snapshot).optJSONArray("cards") ?: JSONArray()
                            val liveAssets = PortableLibrary.cardAssets(JSONObject().put("cards", srcCards).toString())
                            check(liveAssets.all(assets::verified)) { "本机缺少附件，请使用原设备导出的含附件备份。" }
                        }
                        check(ready())
                        stagedMerge = StagedMerge(file, plan, selected.id)
                        temp = null
                        preview.toJson()
                    }

                    Action.EXPORT_FULL -> {
                        MountedBackupSink.checkDestination(host, uri, selected.tree)
                        page.access {
                            check(ready() && libraries.activeEntry() == selected) { "资料库已切换，请重新导出。" }
                            val db = currentDb()
                            check(db.databaseName == selected.dbName)
                            db.writePortableBackup(file, selected.name, ::attachment)
                        }
                        MountedBackupSink.write(host, uri, selected.tree, file)
                        JSONObject().put("exported", true)
                    }

                    Action.EXPORT_SELECTIVE -> {
                        val sel = checkNotNull(exportSel)
                        MountedBackupSink.checkDestination(host, uri, selected.tree)
                        val baselineAndExport = page.access {
                            check(ready() && libraries.activeEntry() == selected) { "资料库已切换，请重新导出。" }
                            val db = currentDb()
                            check(db.databaseName == selected.dbName)
                            val baselineSnapshot = db.loadSnapshot()
                            val exported = SelectiveTransfer.buildSelectiveExport(baselineSnapshot, sel) { cardIds ->
                                db.exportReviewsForCards(cardIds)
                            }
                            PortableLibrary.write(file, selected.name, exported.snapshot, exported.reviews, ::attachment)
                            baselineSnapshot to exported
                        }
                        val (baselineSnapshot, exported) = baselineAndExport
                        MountedBackupSink.write(host, uri, selected.tree, file)

                        var removed = 0
                        var warning: String? = null
                        if (sel.mode == "move") {
                            page.access {
                                val db = currentDb()
                                val unchanged = ready() && libraries.activeEntry() == selected &&
                                    db.databaseName == selected.dbName &&
                                    db.loadSnapshot() == baselineSnapshot
                                if (!unchanged) {
                                    warning = "已导出到文件，但导出期间资料库已变化，原卡片未删除。"
                                } else {
                                    val cleaned = SelectiveTransfer.applySelectiveMoveCleanup(
                                        baselineSnapshot,
                                        exported.exportedCardIds,
                                        exported.removableFolderIds
                                    )
                                    db.commitSelectiveMove(
                                        nextSnapshot = cleaned.snapshot,
                                        removedCardIds = cleaned.removedCardIds,
                                        removedAssetIds = cleaned.removedAssetIds,
                                        expectedSnapshot = baselineSnapshot
                                    ) { ids -> db.captureOriginals(assets, ids) }
                                    publish()
                                    removed = cleaned.removedCardIds.size
                                    postCleanupDb = db
                                }
                            }
                        }
                        JSONObject()
                            .put("exported", true)
                            .put("selective", true)
                            .put("mode", sel.mode)
                            .put("cards", exported.exportedCardIds.size)
                            .put("folders", exported.exportedFolderIds.size)
                            .put("assets", exported.assetIds.size)
                            .put("reviews", exported.reviews.length())
                            .put("removed", removed)
                            .apply { if (warning != null) put("warning", warning) }
                    }
                }
                val cleanupTarget = postCleanupDb
                notifyPage(response) {
                    if (cleanupTarget != null) cleanupOriginals(cleanupTarget)
                }
            } catch (_: StackOverflowError) {
                failure(IllegalArgumentException("资料库层级异常。"))
            } catch (e: Exception) {
                failure(e)
            } finally {
                temp?.delete()
            }
        }.start()
    }

    private fun previewVersion(file: File, version: DesktopArchives.Version?, archive: File? = null) {
        val route = inspectImportVersion(file, version?.library, host.cacheDir)
        if (route is ImportVersion.Stream) {
            val preview = route.preview
            val emptySnap = JSONObject()
                .put("priorityScale", SyncProtocol.ASCENDING)
                .put("decks", JSONArray())
                .put("cards", JSONArray())
                .toString()
            val placeholder = PortableLibrary.Plan(
                name = preview.optString("name", "大库导入"),
                snapshot = emptySnap,
                grades = JSONArray(),
                ids = emptySet(),
                count = preview.optInt("count", 0),
                referencesOnly = false,
                readings = preview.optInt("readings", 0),
            )
            check(ready())
            host.runOnUiThread {
                if (ready() && view.url == CardImages.PAGE) {
                    staged = StagedImport(file, placeholder, archive, scaleDirect = true)
                    notifyPage(preview)
                } else {
                    StagedImport(file, placeholder, archive, scaleDirect = true).discard()
                    notifyPage(JSONObject().put("cancel", true))
                }
            }
            return
        }
        check(ready())
        val plan = (route as ImportVersion.Standard).plan
        val preview = JSONObject().put("name", plan.name).put("count", plan.count)
            .put("assets", plan.ids.size)
            .put("referencesOnly", plan.referencesOnly).put("desktop", plan.desktopPaths != null)
            .put("reviews", plan.grades.length())
            .put("readings", plan.readings)
        previewImport(file, plan, preview, archive)
    }

    private fun chooseVersion(file: File, versions: List<DesktopArchives.Version>) = host.runOnUiThread {
        fun cancel() {
            file.delete()
            notifyPage(JSONObject().put("cancel", true))
        }
        if (!ready() || view.url != CardImages.PAGE) {
            cancel()
            return@runOnUiThread
        }
        val date = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
        val choices = listOf("备份时的当前版本") + versions.map {
            "${it.label}  ${date.format(java.util.Date(it.at))}  ·  ${it.id.take(8)}"
        }
        fun select(index: Int, keep: Boolean) {
            Thread {
                var target: File? = file
                try {
                    check(ready())
                    val version = versions.getOrNull(index - 1)
                    val selected = if (version == null) file else
                        File.createTempFile("kn-transfer-", ".part", host.cacheDir)
                    target = selected
                    if (version != null) DesktopArchives.materialize(file, version, selected)
                    previewVersion(selected, version, if (keep) file else null)
                    target = null
                } catch (_: StackOverflowError) {
                    failure(IllegalArgumentException("存档层级异常。"))
                } catch (e: Exception) {
                    failure(e)
                } finally {
                    target?.delete()
                    if (index != 0 && (!keep || target != null)) file.delete()
                }
            }.start()
        }
        AlertDialog.Builder(host)
            .setTitle("选择一个版本导入为独立新库")
            .setItems(choices.toTypedArray()) { _, index ->
                AlertDialog.Builder(host)
                    .setTitle("是否保留全部存档？")
                    .setMessage("新库将打开「${choices[index]}」。保留全部会占用额外空间，整库导出时会带上仍在保留期内的存档及旧附件。选卡导出不包含存档。")
                    .setPositiveButton("保留全部存档") { _, _ -> select(index, true) }
                    .setNeutralButton("仅导入所选版本") { _, _ -> select(index, false) }
                    .setNegativeButton("取消") { _, _ -> cancel() }
                    .setOnCancelListener { cancel() }
                    .show()
            }
            .setNegativeButton("取消") { _, _ -> cancel() }
            .setOnCancelListener { cancel() }
            .show()
    }

    // 在用户同意前不开放 confirm。取消、返回或页面失效均不创建资料库。
    private fun previewImport(file: File, plan: PortableLibrary.Plan, preview: JSONObject, archive: File?) = host.runOnUiThread {
        fun finish(accepted: Boolean, selected: PortableLibrary.Plan = plan) {
            if (accepted && ready() && view.url == CardImages.PAGE) {
                staged = StagedImport(file, selected, archive)
                notifyPage(preview.put("count", selected.count).put("hiddenCount", selected.hiddenCount))
            } else {
                StagedImport(file, plan, archive).discard()
                notifyPage(JSONObject().put("cancel", true))
            }
        }
        if (plan.recoveredCount == 0 || !ready() || view.url != CardImages.PAGE) {
            finish(plan.recoveredCount == 0)
            return@runOnUiThread
        }
        AlertDialog.Builder(host)
            .setTitle("导入回收站内容")
            .setMessage("回收站里有 ${plan.recoveredCount} 项。可在新库保留删除状态，稍后从资料库菜单逐项还原。选择全部还原会沿用删除前的排程。当前库和原文件保持不变。")
            .setNegativeButton("取消") { _, _ -> finish(false) }
            .setNeutralButton("全部还原") { _, _ -> finish(true) }
            .setPositiveButton("保留在回收站") { _, _ -> finish(true, checkNotNull(plan.kept)) }
            .setOnCancelListener { finish(false) }
            .show()
    }

    @JavascriptInterface
    fun cancelMerge() {
        if (busy.get()) return
        discardStagedMerge()
    }

    @JavascriptInterface
    fun discard() {
        if (busy.get()) return
        val old = staged
        staged = null
        old?.discard()
        discardStagedMerge()
    }

    @JavascriptInterface
    fun confirmMerge(adoptParameters: Boolean) = rejectLegacyTransfer()

    @JavascriptInterface
    fun confirm(name: String, path: String, ticket: String) {
        if (!busy.compareAndSet(false, true)) return
        Thread {
            try {
                val pending = checkNotNull(staged) { "请重新选择文件。" }
                val created = page.access {
                    check(ready())
                    val initialize: (Db) -> Unit = { db ->
                        if (pending.scaleDirect) {
                            ScaleDesktopImport.importKnFile(db, pending.file, host.cacheDir, host.noBackupFilesDir) { id ->
                                images.indexImported(id)
                            }
                            pending.archive?.let { ArchiveShelf.install(db, it) }
                        } else {
                            db.restoreOffline(pending.plan)
                            pending.archive?.let { ArchiveShelf.install(db, it) }
                            installAssets(pending.file, pending.plan)
                        }
                        check(ready())
                    }
                    if (ticket.isEmpty()) libraries.create(name, path, false, initialize = initialize)
                    else libraries.createInFolder(picker.take(ticket), name, initialize)
                }
                staged = null
                pending.discard()
                notifyPage(JSONObject().put("createdId", created.id))
            } catch (e: Exception) {
                failure(e)
            }
        }.start()
    }

    private fun attachment(id: String): File {
        val original = File(host.noBackupFilesDir, "originals/$id")
        return if (original.isFile) original else File(host.noBackupFilesDir, "attachments/$id")
    }

    private fun rollbackInstalledAssets(db: Db, newlyInstalled: Set<String>) {
        assets.rollbackMergeOriginals(newlyInstalled, RecoveryStore(host.noBackupFilesDir),
            images::protectedDrafts) { db.readableDatabase.localAssetIds() + libraries.otherAssetIds(db) }
    }

    private fun installMergeAssets(db: Db, file: File, plan: PortableLibrary.Plan, liveAssets: Set<String>): Set<String> {
        if (liveAssets.isEmpty()) return emptySet()
        if (plan.referencesOnly) {
            check(liveAssets.all(assets::verified)) { "本机缺少附件，请使用原设备导出的含附件备份。" }
            return emptySet()
        }
        val dir = File(host.noBackupFilesDir, "originals")
        check(dir.isDirectory || dir.mkdir())
        val pending = mutableMapOf<File, Pair<String, File>>()
        val newlyInstalled = linkedSetOf<String>()
        try {
            ZipFile(file).use { zip ->
                for (id in liveAssets) {
                    val entry = checkNotNull(zip.getEntry(plan.entry(id)))
                    val dest = File(dir, id)
                    if (dest.isFile) {
                        check(dest.length() == entry.size) { "附件校验失败，文件长度与本机原件不一致。" }
                        check(dest.inputStream().use { PortableLibrary.copy(it, PortableLibrary.sink, entry.size) } == id) {
                            "本机同名附件损坏，已停止导入。"
                        }
                        val digest = zip.getInputStream(entry).use { PortableLibrary.copy(it, PortableLibrary.sink, entry.size) }
                        check(digest == id) { "附件校验失败，已停止导入。" }
                        continue
                    }
                    check(!dest.exists()) { "本机同名附件损坏，已停止导入。" }
                    val part = File.createTempFile("import-", ".part", dir)
                    pending[part] = id to dest
                    part.outputStream().use { out ->
                        val actual = zip.getInputStream(entry).use { PortableLibrary.copy(it, out, entry.size) }
                        check(actual == id && part.length() == entry.size) { "附件校验失败，已停止导入。" }
                        out.fd.sync()
                    }
                }
            }
            for ((part, target) in pending) {
                val (id, dest) = target
                check(!dest.exists() && part.renameTo(dest))
                newlyInstalled.add(id)
            }
            return newlyInstalled
        } catch (e: Exception) {
            rollbackInstalledAssets(db, newlyInstalled)
            throw e
        } finally {
            pending.keys.forEach { it.delete() }
        }
    }

    private fun installAssets(file: File, plan: PortableLibrary.Plan) {
        val store = PrivateAssets(host.noBackupFilesDir)
        if (plan.referencesOnly) {
            check(plan.ids.all(store::verified)) { "本机缺少附件，请使用原设备导出的含附件备份。" }
        } else if (plan.ids.isNotEmpty()) {
            val dir = File(host.noBackupFilesDir, "originals")
            check(dir.isDirectory || dir.mkdir())
            val pending = mutableMapOf<File, File>()
            try {
                ZipFile(file).use { zip ->
                    for (id in plan.ids) {
                        val entry = checkNotNull(zip.getEntry(plan.entry(id)))
                        val dest = File(dir, id)
                        if (dest.isFile) {
                            check(dest.length() == entry.size) { "附件校验失败，文件长度与本机原件不一致。" }
                            check(dest.inputStream().use { PortableLibrary.copy(it, PortableLibrary.sink, entry.size) } == id) {
                                "本机同名附件损坏，已停止导入。"
                            }
                            val digest = zip.getInputStream(entry).use { PortableLibrary.copy(it, PortableLibrary.sink, entry.size) }
                            check(digest == id) { "附件校验失败，已停止导入。" }
                            continue
                        }
                        check(!dest.exists()) { "本机同名附件损坏，已停止导入。" }
                        val part = File.createTempFile("import-", ".part", dir)
                        pending[part] = dest
                        part.outputStream().use { out ->
                            val actual = zip.getInputStream(entry).use { PortableLibrary.copy(it, out, entry.size) }
                            check(actual == id && part.length() == entry.size) { "附件校验失败，已停止导入。" }
                            out.fd.sync()
                        }
                    }
                }
                for ((part, dest) in pending) check(!dest.exists() && part.renameTo(dest))
            } finally {
                pending.keys.forEach { it.delete() }
            }
        }
        for (id in plan.ids) images.indexImported(id)
    }
}
