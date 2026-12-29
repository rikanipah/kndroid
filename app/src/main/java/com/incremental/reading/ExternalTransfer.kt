package com.incremental.reading

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** 安卓「设置 → 数据」Anki (.apkg/.colpkg) 与 Markdown (文件夹/.zip) SAF 外部导入导出桥。 */
internal class ExternalTransfer(
    private val host: Activity,
    private val view: WebView,
    private val page: LibraryPage,
    private val libraries: LibraryRegistry,
    private val images: CardImages,
    private val publish: () -> Unit,
    private val currentDb: () -> Db,
) {
    companion object {
        const val REQUEST = 8429
    }

    private enum class Mode { IMPORT_ANKI, EXPORT_ANKI, IMPORT_MD_ZIP, IMPORT_MD_FOLDER, EXPORT_MD_ZIP }

    private val busy = AtomicBoolean()
    private var mode: Mode = Mode.IMPORT_ANKI
    private var entryRef: LibraryRegistry.Entry? = null
    private var optMemory = true
    private var optMedia = true

    fun idle(): Boolean = !busy.get()

    private fun ready(): Boolean = page.alone() && !host.isFinishing && !host.isDestroyed

    private fun safeName(name: String): String =
        name.map { if (it in "\\/:*?\"<>|") '_' else it }.joinToString("").ifBlank { "Kasaneri" }

    private fun attachmentFile(id: String): File? {
        val orig = File(host.noBackupFilesDir, "originals/$id")
        if (orig.isFile) return orig
        val cache = File(host.noBackupFilesDir, "attachments/$id")
        return if (cache.isFile) cache else null
    }

    private fun notifyPage(payload: JSONObject) = host.runOnUiThread {
        busy.set(false)
        if (ready() && view.url == CardImages.PAGE) {
            view.evaluateJavascript("window.__knExternalTransferResult?.($payload)", null)
        }
    }

    private fun fail(e: Exception) {
        val raw = e.message?.takeIf { it.any { c -> c.code > 255 } }
        notifyPage(JSONObject().put("error", raw ?: "外部导入导出失败，请检查文件格式与访问授权。"))
    }

    private fun launch(nextMode: Mode, intent: Intent, memory: Boolean = true, media: Boolean = true) = host.runOnUiThread {
        if (view.url != CardImages.PAGE || !busy.compareAndSet(false, true)) return@runOnUiThread
        try {
            check(ready()) { "请先关闭其他窗口后再操作。" }
            mode = nextMode
            optMemory = memory
            optMedia = media
            entryRef = libraries.activeEntry()
            host.startActivityForResult(intent, REQUEST)
        } catch (e: Exception) {
            entryRef = null
            fail(e)
        }
    }

    @JavascriptInterface
    fun importAnki(memory: Boolean, media: Boolean) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        launch(Mode.IMPORT_ANKI, intent, memory, media)
    }

    @JavascriptInterface
    fun exportAnki(memory: Boolean, media: Boolean) {
        val name = runCatching { safeName(libraries.activeEntry().name) }.getOrDefault("Kasaneri")
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, "$name-anki.colpkg")
        }
        launch(Mode.EXPORT_ANKI, intent, memory, media)
    }

    @JavascriptInterface
    fun importMarkdownZip() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        launch(Mode.IMPORT_MD_ZIP, intent)
    }

    @JavascriptInterface
    fun importMarkdownFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        launch(Mode.IMPORT_MD_FOLDER, intent)
    }

    @JavascriptInterface
    fun exportMarkdownZip() {
        val name = runCatching { safeName(libraries.activeEntry().name) }.getOrDefault("Kasaneri")
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "$name-markdown.zip")
        }
        launch(Mode.EXPORT_MD_ZIP, intent)
    }

    fun result(uri: Uri?) {
        val selected = entryRef ?: return
        val curMode = mode
        val keepMemory = optMemory
        val keepMedia = optMedia
        entryRef = null
        if (uri == null) return notifyPage(JSONObject().put("cancel", true))

        Thread {
            var temp: File? = null
            try {
                require(uri.scheme == "content" && ready()) { "无法访问所选文件或目录。" }
                val resolver = host.contentResolver
                val originalsDir = File(host.noBackupFilesDir, "originals")
                val out: JSONObject = when (curMode) {
                    Mode.IMPORT_ANKI -> {
                        val part = File.createTempFile("kn-anki-in-", ".apkg", host.cacheDir).also { temp = it }
                        checkNotNull(resolver.openInputStream(uri)).use { input ->
                            part.outputStream().use { input.copyTo(it) }
                        }
                        var imported: AnkiImportCodec.ImportResult? = null
                        val newAssets = ArrayList<String>()
                        page.access {
                            check(ready() && libraries.activeEntry() == selected) { "资料库已切换，请重新导入。" }
                            val db = currentDb()
                            check(db.databaseName == selected.dbName) { "资料库已切换，请重新导入。" }
                            SyncConflicts.editSnapshot(db, rebuildScale = true) { root ->
                                imported = AnkiImportCodec.importPackage(
                                    part, root, db, host.cacheDir, originalsDir, keepMemory, keepMedia,
                                ) { aid -> newAssets.add(aid) }
                                true
                            }
                            publish()
                        }
                        newAssets.forEach { runCatching { images.indexImported(it) } }
                        val r = checkNotNull(imported)
                        JSONObject()
                            .put("ok", true).put("kind", "anki-import")
                            .put("decks", r.decks).put("cards", r.cards).put("history", r.history)
                            .put("media", r.media).put("batchTitle", r.batchTitle)
                    }

                    Mode.EXPORT_ANKI -> {
                        val part = File.createTempFile("kn-anki-out-", ".colpkg", host.cacheDir).also { temp = it }
                        var exported: AnkiExportCodec.ExportResult? = null
                        page.access {
                            check(ready() && libraries.activeEntry() == selected) { "资料库已切换，请重新导出。" }
                            val db = currentDb()
                            check(db.databaseName == selected.dbName) { "资料库已切换，请重新导出。" }
                            SyncConflicts.editSnapshot(db, rebuildScale = true) { root ->
                                exported = AnkiExportCodec.exportColpkg(
                                    root, db, host.cacheDir, part, keepMemory, keepMedia,
                                    ::attachmentFile, images::kind,
                                )
                                false
                            }
                        }
                        checkNotNull(resolver.openOutputStream(uri, "wt")).use { os ->
                            part.inputStream().use { it.copyTo(os) }
                        }
                        val r = checkNotNull(exported)
                        JSONObject()
                            .put("ok", true).put("kind", "anki-export")
                            .put("decks", r.decks).put("cards", r.cards)
                            .put("reviews", r.reviews).put("media", r.media)
                    }

                    Mode.IMPORT_MD_ZIP -> {
                        val part = File.createTempFile("kn-md-in-", ".zip", host.cacheDir).also { temp = it }
                        checkNotNull(resolver.openInputStream(uri)).use { input ->
                            part.outputStream().use { input.copyTo(it) }
                        }
                        var imported: MarkdownTransferCodec.ImportResult? = null
                        val newAssets = ArrayList<String>()
                        page.access {
                            check(ready() && libraries.activeEntry() == selected) { "资料库已切换，请重新导入。" }
                            val db = currentDb()
                            check(db.databaseName == selected.dbName) { "资料库已切换，请重新导入。" }
                            SyncConflicts.editSnapshot(db, rebuildScale = true) { root ->
                                imported = MarkdownTransferCodec.importZip(part, root, originalsDir) { aid -> newAssets.add(aid) }
                                true
                            }
                            publish()
                        }
                        newAssets.forEach { runCatching { images.indexImported(it) } }
                        val r = checkNotNull(imported)
                        JSONObject()
                            .put("ok", true).put("kind", "md-import")
                            .put("folders", r.folders).put("cards", r.cards)
                            .put("media", r.media).put("batchTitle", r.batchTitle)
                    }

                    Mode.IMPORT_MD_FOLDER -> {
                        var imported: MarkdownTransferCodec.ImportResult? = null
                        val newAssets = ArrayList<String>()
                        page.access {
                            check(ready() && libraries.activeEntry() == selected) { "资料库已切换，请重新导入。" }
                            val db = currentDb()
                            check(db.databaseName == selected.dbName) { "资料库已切换，请重新导入。" }
                            SyncConflicts.editSnapshot(db, rebuildScale = true) { root ->
                                imported = MarkdownTransferCodec.importDocumentTree(resolver, uri, root, originalsDir) { aid ->
                                    newAssets.add(aid)
                                }
                                true
                            }
                            publish()
                        }
                        newAssets.forEach { runCatching { images.indexImported(it) } }
                        val r = checkNotNull(imported)
                        JSONObject()
                            .put("ok", true).put("kind", "md-import")
                            .put("folders", r.folders).put("cards", r.cards)
                            .put("media", r.media).put("batchTitle", r.batchTitle)
                    }

                    Mode.EXPORT_MD_ZIP -> {
                        val part = File.createTempFile("kn-md-out-", ".zip", host.cacheDir).also { temp = it }
                        var exported: MarkdownTransferCodec.ExportResult? = null
                        page.access {
                            check(ready() && libraries.activeEntry() == selected) { "资料库已切换，请重新导出。" }
                            val db = currentDb()
                            check(db.databaseName == selected.dbName) { "资料库已切换，请重新导出。" }
                            SyncConflicts.editSnapshot(db, rebuildScale = true) { root ->
                                exported = MarkdownTransferCodec.exportZip(root, part, ::attachmentFile, images::kind)
                                false
                            }
                        }
                        checkNotNull(resolver.openOutputStream(uri, "wt")).use { os ->
                            part.inputStream().use { it.copyTo(os) }
                        }
                        val r = checkNotNull(exported)
                        JSONObject()
                            .put("ok", true).put("kind", "md-export")
                            .put("folders", r.folders).put("cards", r.cards).put("media", r.media)
                    }
                }
                notifyPage(out)
            } catch (e: Exception) {
                fail(e)
            } finally {
                temp?.delete()
            }
        }.start()
    }
}
