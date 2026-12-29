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
internal data class StagedAsset(val id: String, val file: File, val mime: String, val filename: String)

internal class CardImages(
    private val activity: Activity,
    private val view: WebView,
    private val storage: CardImageStorage? = null,
) {
    private val root = storage?.root ?: activity.noBackupFilesDir
    private val draftLock = storage?.state ?: productionDrafts
    private val owners = draftLock.owners
    private val selections = mutableMapOf<String, String>()
    private val originals = File(root, "originals")
    private val drafts = storage?.drafts ?: File(root, "attachment-drafts")
    private val names by lazy { activity.getSharedPreferences("attachment-names", Activity.MODE_PRIVATE) }

    init {
        // 进程重启后旧页面已不存在。旋转或重建 Activity 时保留本进程草稿。
        synchronized(draftLock) {
            if (!draftLock.initialized) {
                drafts.listFiles()?.filter { it.isFile && draftName.matches(it.name) }?.forEach { it.delete() }
                if (storage == null) names.edit().clear().apply() else storage.names.clear()
                draftLock.initialized = true
            }
        }
    }

    private fun localFile(id: String): File {
        AssetPaths.findExisting(originals, id)?.let { return it }
        return File(drafts, id)
    }

    private fun resolveAssetFile(id: String): File? {
        AssetPaths.findExisting(originals, id)?.let { return it }
        val draft = File(drafts, id)
        if (draft.isFile) return draft
        return AssetPaths.findExisting(File(root, "attachments"), id)
    }

    // 先移动再提交快照，中途退出最多留下未引用的原件，不会产生已保存但缺文件的卡片。
    fun preserveReferences(snapshot: String) = synchronized(draftLock) {
        val files = drafts.listFiles()?.filter { it.isFile && digestName.matches(it.name) }.orEmpty()
        if (files.isNotEmpty()) {
            for (file in files) {
                if (!snapshot.contains(file.name)) continue
                check(originals.isDirectory || originals.mkdirs())
                Files.move(file.toPath(), File(originals, file.name).toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    @Volatile private var pending: String? = null
    fun choosing() = pending != null
    fun protectedDrafts(): Set<String> = synchronized(draftLock) {
        check(!choosing())
        owners.keys.toSet()
    }
    fun stagedAssets(): List<StagedAsset> = synchronized(draftLock) {
        drafts.listFiles()?.filter { it.isFile && digestName.matches(it.name) }
            .orEmpty().mapNotNull { file ->
                runCatching {
                    val filename = draftNameFor(file.name)?.takeIf { it.isNotBlank() } ?: file.name
                    StagedAsset(file.name, file, resolveMime(file.name, file), filename)
                }.getOrNull()
            }
    }
    private fun draftNameFor(id: String): String? =
        if (storage == null) names.getString(id, null) else storage.names[id]

    fun assetInstalled(id: String) {
        synchronized(draftLock) {
            if (storage == null) names.edit().remove(id).apply() else storage.names.remove(id)
        }
    }
    private val types by lazy { activity.getSharedPreferences("attachment-types", Activity.MODE_PRIVATE) }
    private val metaDb = storage?.metaDb ?: AssetMetaDb.forRoot(root)

    private fun fastSniffMime(file: File): String? {
        val h = ByteArray(16)
        val n = try { java.io.FileInputStream(file).use { it.read(h) } } catch (_: Exception) { return null }
        if (n < 4) return null
        val b0 = h[0].toInt() and 0xFF
        val b1 = h[1].toInt() and 0xFF
        val b2 = h[2].toInt() and 0xFF
        val b3 = h[3].toInt() and 0xFF
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return "image/png"
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return "image/jpeg"
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return "image/gif"
        if (n >= 12 && b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            h[8] == 'W'.code.toByte() && h[9] == 'E'.code.toByte() && h[10] == 'B'.code.toByte() && h[11] == 'P'.code.toByte()) return "image/webp"
        if (b0 == 0x49 && b1 == 0x44 && b2 == 0x33) return "audio/mpeg"
        if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) return "audio/mpeg"
        if (b0 == 0x4F && b1 == 0x67 && b2 == 0x67 && b3 == 0x53) return "audio/ogg"
        if (b0 == 0x66 && b1 == 0x4C && b2 == 0x61 && b3 == 0x43) return "audio/flac"
        if (n >= 12 && b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            h[8] == 'W'.code.toByte() && h[9] == 'A'.code.toByte() && h[10] == 'V'.code.toByte() && h[11] == 'E'.code.toByte()) return "audio/wav"
        if (b0 == 0x25 && b1 == 0x50 && b2 == 0x44 && b3 == 0x46) return "application/pdf"
        if (n >= 12 && h[4] == 'f'.code.toByte() && h[5] == 't'.code.toByte() && h[6] == 'y'.code.toByte() && h[7] == 'p'.code.toByte() &&
            h[8] == 'M'.code.toByte() && h[9] == '4'.code.toByte() && h[10] == 'A'.code.toByte()) return "audio/mp4"
        return null
    }

    private fun resolveMime(id: String, file: File): String {
        metaDb.getMime(id)?.let { return it }
        if (storage == null) types.getString(id, null)?.let { legacy ->
            metaDb.putMime(id, legacy, file.length(), file.lastModified())
            return legacy
        }
        val detected = fastSniffMime(file) ?: detect(file)
        metaDb.putMime(id, detected, file.length(), file.lastModified())
        return detected
    }

    private fun kindForMime(mime: String): String = when {
        mime.startsWith("audio/") -> "audio"
        mime.startsWith("video/") -> "video"
        mime.startsWith("image/") -> "image"
        else -> "file"
    }

    @JavascriptInterface
    fun kind(id: String): String {
        if (!digestName.matches(id)) return "missing"
        // 快速路径：若 SQLite/LruCache 已有 MIME 且文件存在，直接返回
        val file = resolveAssetFile(id) ?: return "missing"
        return kindForMime(resolveMime(id, file))
    }

    /** 批量查询附件类型（单次 JNI 跨桥返回 JSON 映射），千万级库/多附件页避免 N 次 JNI 往返。 */
    @JavascriptInterface
    fun kinds(idsJson: String): String {
        val arr = try { org.json.JSONArray(idsJson) } catch (_: Exception) { return "{}" }
        val sb = StringBuilder(arr.length() * 80)
        sb.append('{')
        var first = true
        for (i in 0 until arr.length()) {
            val id = arr.optString(i, "")
            if (!digestName.matches(id)) continue
            val k = metaDb.getMime(id)?.let { kindForMime(it) } ?: run {
                val file = resolveAssetFile(id)
                if (file == null) "missing" else kindForMime(resolveMime(id, file))
            }
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(id).append("\":\"").append(k).append('"')
        }
        sb.append('}')
        return sb.toString()
    }

    companion object {
        private val productionDrafts = DraftState()
        private val digestName = Regex("[a-f0-9]{64}")
        private val draftName = Regex("[a-f0-9]{64}|file-[0-9]+[.]part")
        const val PICK = 8107
        const val CAMERA = 8108
        const val PAGE = "https://kasaneri.app/mobile/index.html"
    }

    @Volatile private var cameraFile: File? = null

    @JavascriptInterface
    fun pick(token: String) {
        if (!Regex("[0-9]{1,18}").matches(token)) return
        activity.runOnUiThread {
            if (view.url != PAGE || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            if (storage != null) {
                notifyPage(token, "cancel")
                return@runOnUiThread
            }
            if (pending != null) {
                notifyPage(token, "busy")
                return@runOnUiThread
            }
            pending = token
            // 点击附件键先让用户选择：照相 / 相册 / 文件
            try {
                android.app.AlertDialog.Builder(activity)
                    .setTitle("添加附件")
                    .setItems(arrayOf("照相", "相册", "文件")) { _, which ->
                        when (which) {
                            0 -> launchCamera()
                            1 -> launchGallery()
                            else -> launchPicker()
                        }
                    }
                    .setNegativeButton("取消") { _, _ -> complete("cancel") }
                    .setOnCancelListener { complete("cancel") }
                    .show()
            } catch (_: Exception) {
                complete("error")
            }
        }
    }

    private fun launchGallery() {
        try {
            val intent = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                Intent(android.provider.MediaStore.ACTION_PICK_IMAGES)
            } else {
                Intent(Intent.ACTION_PICK, android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI).apply {
                    type = "image/*"
                }
            }
            activity.startActivityForResult(intent, PICK)
        } catch (_: Exception) {
            try {
                val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
                }
                activity.startActivityForResult(fallback, PICK)
            } catch (_: Exception) {
                complete("error")
            }
        }
    }

    private fun launchPicker() {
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

    private fun launchCamera() {
        try {
            val dir = File(activity.cacheDir, "camera-capture").apply { if (!isDirectory) mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, "capture-${System.currentTimeMillis()}.jpg")
            cameraFile = file
            val uri = Uri.parse("content://${activity.packageName}.camerafiles/${file.name}")
            val intent = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = android.content.ClipData.newRawUri("capture", uri)
            }
            activity.startActivityForResult(intent, CAMERA)
        } catch (_: Exception) {
            cameraFile = null
            complete("error")
        }
    }

    /** 相机返回：把拍摄的临时照片作为附件草稿导入（与选取文件共用同一导入/去重流程）。 */
    fun cameraResult(ok: Boolean) {
        val token = pending ?: return
        val file = cameraFile
        cameraFile = null
        if (!ok || file == null || !file.isFile || file.length() <= 0L) {
            file?.delete()
            complete("cancel")
            return
        }
        Thread {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
            val name = "拍摄-$stamp.jpg"
            val result = try {
                importFile(Uri.fromFile(file), file.length(), token, name)
            } catch (_: Exception) {
                "error"
            }
            file.delete()
            activity.runOnUiThread { complete(result, name) }
        }.start()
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
                importFile(uri, metadata.second, token, name)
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
        val file = AssetPaths.findExisting(originals, id) ?: error("找不到已保存的附件原件。")
        return file to resolveMime(id, file)
    }

    fun indexImported(id: String) {
        require(digestName.matches(id))
        val original = AssetPaths.findExisting(originals, id)
        if (original != null) {
            val mime = fastSniffMime(original) ?: detect(original)
            metaDb.putMime(id, mime, original.length(), original.lastModified())
        } else indexDownloaded(id)
    }

    fun indexDownloaded(id: String) {
        if (!digestName.matches(id) || metaDb.getMime(id) != null) return
        val file = AssetPaths.findExisting(File(root, "attachments"), id)
        if (file != null) {
            val mime = fastSniffMime(file) ?: detect(file)
            metaDb.putMime(id, mime, file.length(), file.lastModified())
        }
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
                assetInstalled(id)
            }
        }
    }

    private fun importFile(uri: Uri, expectedSize: Long?, token: String, filename: String): String =
        stageAttachment(drafts, expectedSize, { activity.contentResolver.openInputStream(uri) }) { tmp, id ->
            val contentType = fastSniffMime(tmp) ?: detect(tmp)
            metaDb.putMime(id, contentType, tmp.length(), tmp.lastModified())
            synchronized(draftLock) {
                check(token !in selections)
                if (filename.isNotBlank() && draftNameFor(id) == null) {
                    if (storage == null) names.edit().putString(id, filename).apply() else storage.names[id] = filename
                }
                Files.move(tmp.toPath(), File(drafts, id).toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                selections[token] = id
                owners[id] = (owners[id] ?: 0) + 1
            }
        }

    fun response(uri: Uri, range: String?): WebResourceResponse? {
        if (uri.host != "card-images.invalid") return null
        val id = uri.path?.removePrefix("/") ?: ""
        if (uri.scheme == "https" && digestName.matches(id)) {
            val file = resolveAssetFile(id)
            try {
                if (file != null) {
                    val type = resolveMime(id, file)
                    if (type != "application/octet-stream") return CardMedia.serve(file, type, range)
                }
            } catch (_: Exception) { /* 文件已被清理时显示缺图提示。 */ }
        }
        return WebResourceResponse("text/plain", "UTF-8", 404, "Missing", emptyMap(), null)
    }
}
