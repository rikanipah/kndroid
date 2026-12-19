package com.incremental.reading

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebResourceResponse
import android.webkit.WebView
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** 手选附件先暂存，保存卡片时再移入私有原件目录，不参与可重新下载的附件缓存清理。 */
internal class CardImages(private val activity: Activity, private val view: WebView) {
    private val root = activity.noBackupFilesDir
    private val selections = mutableMapOf<String, String>()
    private val originals = File(root, "originals")
    private val drafts = File(root, "attachment-drafts")
    init {
        // 进程重启后旧页面已不存在。旋转或重建 Activity 时保留本进程草稿。
        synchronized(draftLock) {
            if (!initialized) {
                drafts.listFiles()?.filter { it.isFile && draftName.matches(it.name) }?.forEach { it.delete() }
                initialized = true
            }
        }
    }

    private fun localFile(id: String): File {
        val saved = File(originals, id)
        return if (saved.isFile) saved else File(drafts, id)
    }

    // 先移动再提交快照，中途退出最多留下未引用的原件，不会产生已保存但缺文件的卡片。
    fun preserveReferences(snapshot: String) = synchronized(draftLock) {
        val files = drafts.listFiles()?.filter { it.isFile && digestName.matches(it.name) }.orEmpty()
        if (files.isNotEmpty()) {
            val refs = digestName.findAll(snapshot).map { it.value }.toHashSet()
            for (file in files) {
                if (file.name !in refs) continue
                check(originals.isDirectory || originals.mkdirs())
                Files.move(file.toPath(), File(originals, file.name).toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    @Volatile private var pending: String? = null
    fun choosing() = pending != null
    private val types = activity.getSharedPreferences("attachment-types", Activity.MODE_PRIVATE)

    @JavascriptInterface
    fun kind(id: String): String {
        if (!Regex("[a-f0-9]{64}").matches(id)) return "missing"
        val local = localFile(id)
        if (!local.isFile && !File(File(root, "attachments"), id).isFile) return "missing"
        val mime = types.getString(id, null) ?: return "image"
        return when {
            mime.startsWith("audio/") -> "audio"
            mime.startsWith("video/") -> "video"
            mime.startsWith("image/") -> "image"
            else -> "file"
        }
    }

    companion object {
        private val draftLock = Any()
        private val owners = mutableMapOf<String, Int>()
        private var initialized = false
        private val digestName = Regex("[a-f0-9]{64}")
        private val draftName = Regex("[a-f0-9]{64}|file-[0-9]+[.]part")
        const val PICK = 8107
        const val PAGE = "file:///android_asset/mobile/index.html"
    }

    @JavascriptInterface
    fun pick(token: String) {
        if (!Regex("[0-9]{1,18}").matches(token)) return
        activity.runOnUiThread {
            if (view.url != PAGE || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            if (pending != null) {
                notifyPage(token, "busy")
                return@runOnUiThread
            }
            pending = token
            try {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                activity.startActivityForResult(intent, PICK)
            } catch (_: Exception) {
                complete("error")
            }
        }
    }

    fun selected(uri: Uri?) {
        val token = pending ?: return
        if (uri == null) return complete("cancel")
        if (uri.scheme != "content") return complete("error")
        Thread {
            var name = ""
            val result = try {
                val metadata = selectedMetadata(uri)
                name = metadata.first
                importFile(uri, metadata.second, token)
            } catch (_: Exception) { "error" }
            activity.runOnUiThread { complete(result, name) }
        }.start()
    }

    private fun selectedMetadata(uri: Uri): Pair<String, Long?> {
        val column = android.provider.OpenableColumns.DISPLAY_NAME
        val sizeColumn = android.provider.OpenableColumns.SIZE
        fun query(columns: Array<String>) = runCatching {
            activity.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val name = cursor.getColumnIndex(column).takeIf { it >= 0 }?.let(cursor::getString).orEmpty()
                val size = cursor.getColumnIndex(sizeColumn).takeIf { it >= 0 && !cursor.isNull(it) }
                    ?.let(cursor::getString)?.toLongOrNull()?.takeIf { it >= 0 }
                name.filterNot { it.isISOControl() || it == '/' || it.code == 92 }.trim().take(255) to size
            }
        }.getOrNull()
        return query(arrayOf(column, sizeColumn)) ?: query(arrayOf(column)) ?: ("" to null)
    }

    private fun complete(result: String, name: String = "") {
        val token = pending ?: return
        pending = null
        notifyPage(token, result, name)
    }

    private fun notifyPage(token: String, result: String, name: String = "") {
        if (!activity.isDestroyed && !activity.isFinishing && view.url == PAGE) {
            view.evaluateJavascript("window.cardImageResult?.('$token','$result',${org.json.JSONObject.quote(name)})", null)
        }
    }

    private fun mime(file: File): String? {
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, info)
        if (info.outWidth <= 0 || info.outHeight <= 0) return null
        return info.outMimeType?.takeIf { it in setOf("image/png", "image/jpeg", "image/webp", "image/gif") }
    }

    private fun detect(file: File): String {
        return mime(file) ?: runCatching { CardMedia.inspect(file) }.getOrDefault("application/octet-stream")
    }

    // 补下载在同步线程识别类型，避免编辑预览在界面线程解码媒体。
    fun savedOriginal(id: String): Pair<File, String> {
        require(digestName.matches(id))
        val file = File(originals, id)
        check(file.isFile) { "找不到已保存的附件原件。" }
        return file to (types.getString(id, null) ?: detect(file))
    }

    fun indexDownloaded(id: String) {
        if (types.contains(id) || !Regex("[a-f0-9]{64}").matches(id)) return
        val file = File(File(root, "attachments"), id)
        if (file.isFile) types.edit().putString(id, detect(file)).apply()
    }

    // 页面只能释放本次选择的临时文件。多个编辑引用同一份内容时等最后一份结束。
    @JavascriptInterface
    fun releaseDraft(token: String) {
        synchronized(draftLock) {
            val id = selections.remove(token) ?: return
            val count = owners.getValue(id)
            if (count > 1) owners[id] = count - 1
            else {
                owners.remove(id)
                File(drafts, id).delete()
            }
        }
    }

    private fun importFile(uri: Uri, expectedSize: Long?, token: String): String =
        stageAttachment(drafts, expectedSize, { activity.contentResolver.openInputStream(uri) }) { tmp, id ->
            val contentType = detect(tmp)
            if (types.getString(id, null) != contentType) {
                check(types.edit().putString(id, contentType).commit())
            }
            synchronized(draftLock) {
                check(token !in selections)
                Files.move(tmp.toPath(), File(drafts, id).toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                selections[token] = id
                owners[id] = (owners[id] ?: 0) + 1
            }
        }

    fun response(uri: Uri, range: String?): WebResourceResponse? {
        if (uri.host != "card-images.invalid") return null
        val id = uri.path?.removePrefix("/") ?: ""
        if (uri.scheme == "https" && Regex("[a-f0-9]{64}").matches(id)) {
            val local = localFile(id)
            val file = if (local.isFile) local else File(File(root, "attachments"), id)
            try {
                if (file.isFile) {
                    val type = types.getString(id, null) ?: mime(file)
                    if (type != null && type != "application/octet-stream") return CardMedia.serve(file, type, range)
                }
            } catch (_: Exception) { /* 文件已被清理时显示缺图提示。 */ }
        }
        return WebResourceResponse("text/plain", "UTF-8", 404, "Missing", emptyMap(), null)
    }
}
