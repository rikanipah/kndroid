package com.incremental.reading

import android.app.Activity
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

internal interface RustRestoreHost {
    fun inspectPackage(knPath: String): JSONObject
    fun importPackage(knPath: String, targetDir: String): JSONObject
}

internal interface RestoreRegistry {
    fun activeEntry(): LibraryRegistry.Entry
    fun registerMounted(previous: String, id: String, name: String, dir: File): LibraryRegistry.Entry
}

/** SAF 内容读取的最小抽象，便于在纯 JVM 测试中替换系统解析器。 */
internal interface RestoreDocuments {
    fun open(uri: Uri): java.io.InputStream?
    fun displayName(uri: Uri): String?
}

internal class ContentRestoreDocuments(private val resolver: ContentResolver) : RestoreDocuments {
    override fun open(uri: Uri): java.io.InputStream? = resolver.openInputStream(uri)

    override fun displayName(uri: Uri): String? =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) {
                val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && !it.isNull(idx)) it.getString(idx) else null
            } else null
        }
}

/**
 * 挂载库系统 SAF `.kn` 恢复：选文件 → 私有缓存暂存并调用 Rust 检视 → 用户确认 → 独立目录导入与登记。
 * 仅做系统能力桥接，包校验与导入均由共享 Rust 核心完成；不切换活动库，也不开启网络同步。
 */
internal class MountedRestoreTransfer(
    private val activity: Activity,
    private val resolver: RestoreDocuments,
    private val view: WebView,
    private val page: LibraryPage,
    private val rust: RustRestoreHost,
    private val libraries: RestoreRegistry,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val onResult: (JSONObject) -> Unit = {},
) : AutoCloseable {
    companion object {
        const val REQUEST = 8425
        internal const val TICKET_TTL_MS = 5 * 60 * 1000L
        private const val COPY_LIMIT = 4L * 1024 * 1024 * 1024
    }

    private class Request {
        @Volatile var cancelled = false
        var waiting = false
    }

    internal class Preview(
        val ticket: String,
        val file: File,
        val name: String,
        val atMs: Long,
        val info: JSONObject,
    )

    private val selection = AtomicReference<Request?>(null)
    internal val preview = AtomicReference<Preview?>(null)
    @Volatile private var closed = false

    fun idle(): Boolean = selection.get() == null && preview.get() == null

    internal fun alive(): Boolean = !closed && !activity.isFinishing && !activity.isDestroyed && page.current()

    private fun post(action: () -> Unit) {
        if (alive()) activity.runOnUiThread(action)
    }

    private fun cancelSelection() {
        selection.get()?.cancelled = true
        selection.set(null)
    }

    private fun invalidatePending() {
        cancelSelection()
        preview.getAndSet(null)?.file?.delete()
    }

    private fun failure(e: Exception): JSONObject {
        val message = if (e is IllegalStateException || e is IllegalArgumentException) e.message else null
        return JSONObject().put("error", message?.takeIf { it.any { c -> c.code > 255 } }
            ?: "无法恢复 .kn 备份，请检查文件格式、授权及可用空间。")
    }

    private fun report(data: JSONObject) {
        post { view.evaluateJavascript("window.__knTransferResult?.($data)", null) }
    }

    private fun finish(data: JSONObject) {
        invalidatePending()
        // 取消和错误必须直接回报前端；预览/成功结果由桥接的异步回调负责清理对话框。
        if (data.optBoolean("cancel") || data.has("error")) report(data)
        else onResult(data)
    }

    @JavascriptInterface
    fun start(id: String): Boolean {
        if (id.isNotEmpty() || !alive() || !page.alone()) return false
        val request = Request()
        if (!selection.compareAndSet(null, request)) return false
        // 只作废旧的待确认预览，不能清掉刚登记的选择请求。
        preview.getAndSet(null)?.file?.delete()
        return try {
            post {
                if (!alive() || request.cancelled || selection.get() !== request || view.url != CardImages.PAGE) {
                    if (selection.compareAndSet(request, null)) finish(JSONObject().put("cancel", true))
                    return@post
                }
                try {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    request.waiting = true
                    activity.startActivityForResult(intent, REQUEST)
                } catch (e: Exception) {
                    if (selection.compareAndSet(request, null)) finish(failure(e))
                }
            }
            true
        } catch (e: Exception) {
            if (selection.compareAndSet(request, null)) finish(failure(e))
            false
        }
    }

    fun restoreResult(uri: Uri?) = post {
        val request = selection.get() ?: return@post
        if (!request.waiting || !selection.compareAndSet(request, null)) return@post
        if (uri == null || request.cancelled || !alive() || view.url != CardImages.PAGE) {
            finish(JSONObject().put("cancel", true))
            return@post
        }
        Thread({
            val response = try {
                stage(uri)
            } catch (e: Exception) {
                failure(e)
            } catch (_: StackOverflowError) {
                failure(IllegalArgumentException("资料库层级异常。"))
            }
            finish(response)
        }, "kn-mounted-restore").start()
    }

    /** 拷贝 SAF 内容到私有缓存并调用 Rust 检视；失败或无效包立即回收临时文件。 */
    internal fun stage(uri: Uri): JSONObject {
        check(alive() && uri.scheme == "content" && page.alone()) { "请选择有效的 .kn 备份文件。" }
        // 展示名可用时以其为准，避免把改名的非 .kn 文件误当备份。
        val display = resolver.displayName(uri)
        check((display ?: uri.toString()).lowercase().endsWith(".kn")) { "仅支持 .kn 备份文件。" }
        val temp = File.createTempFile("kn-restore-", ".kn", activity.cacheDir)
        var valid = false
        try {
            check(temp.isFile && temp.length() == 0L) { "临时文件异常。" }
            checkNotNull(resolver.open(uri)).use { input ->
                temp.outputStream().use { output ->
                    check(PortableLibrary.copy(input, output, COPY_LIMIT).isNotBlank()) { "文件校验失败。" }
                }
            }
            val size = temp.length()
            check(size > 0 && size <= COPY_LIMIT) { "备份文件为空或过大。" }
            val info = rust.inspectPackage(temp.absolutePath)
            check(info.optBoolean("valid")) { "备份包已损坏或缺少附件，已取消恢复。" }
            val pending = Preview(UUID.randomUUID().toString(), temp, info.optString("libraryName"), nowMs(), info)
            check(preview.compareAndSet(null, pending)) { "恢复请求已失效，请重新选择文件。" }
            valid = true
            return payload(pending)
        } finally {
            if (!valid) temp.delete()
        }
    }

    private fun payload(pending: Preview, name: String = pending.name): JSONObject =
        JSONObject().put("name", name.ifBlank { "恢复资料库" })
            .put("count", pending.info.optLong("cardCount"))
            .put("assets", pending.info.optInt("assetCount"))
            .put("schemaVersion", pending.info.optInt("schemaVersion"))
            .put("valid", true)
            .put("mounted", true)
            .put("ticket", pending.ticket)

    /** Web 展示预览前复核包完整性与票据时效；票据在确认前一次性保持有效。 */
    internal fun preview(ticket: String): JSONObject {
        check(!closed && alive() && page.alone()) { "恢复请求已失效，请重新选择 .kn 文件。" }
        val pending = preview.get() ?: throw IllegalStateException("请先选择 .kn 备份文件。")
        check(pending.ticket == ticket && ticket.isNotBlank()) { "恢复票据无效，请重新选择文件。" }
        check(nowMs() - pending.atMs <= TICKET_TTL_MS) { "恢复票据已过期，请重新选择文件。" }
        check(pending.file.isFile && pending.file.length() > 0) { "备份临时文件缺失，请重新选择文件。" }
        val info = rust.inspectPackage(pending.file.absolutePath)
        check(info.optBoolean("valid")) { "备份包校验失败，已取消恢复。" }
        return payload(pending)
    }

    /** 一次性确认：准备独立目录，Rust 导入成功后登记独立资料库，绝不切换活动库。 */
    internal fun confirm(ticket: String, name: String): JSONObject {
        check(!closed && alive() && page.alone()) { "恢复请求已失效，请重新选择 .kn 文件。" }
        val pending = preview.get()
        check(pending != null && pending.ticket == ticket && ticket.isNotBlank()) { "恢复票据无效，请重新选择文件。" }
        check(nowMs() - pending.atMs <= TICKET_TTL_MS) { "恢复票据已过期，请重新选择文件。" }
        check(pending.file.isFile && pending.file.length() > 0) { "备份临时文件缺失，请重新选择文件。" }
        val claimed = checkNotNull(preview.compareAndSet(pending, null)) { "恢复票据已使用，请重新选择文件。" }
        val info = pending.info
        val tempFile = pending.file
        try {
            val label = name.trim().ifBlank { pending.name.ifBlank { "恢复资料库" } }
            val previous = libraries.activeEntry()
            check(previous.mountedV48 && previous.tree == null) { "当前资料库不是挂载库。" }
            val id = UUID.randomUUID().toString()
            val dir = File(activity.filesDir, "kn-v48-live/$id")
            val target = File(activity.filesDir, "kn-v48-live/$id-restore")
            check(Files.notExists(dir.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                Files.notExists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) { "恢复目标目录已被占用，请重试。" }
            val currentDir = File(activity.filesDir, "kn-v48-live/${previous.id}")
            val result = rust.importPackage(tempFile.absolutePath, target.absolutePath)
            check(result.optBoolean("invariantsOk")) { "恢复库不变量校验失败。" }
            check(Files.notExists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) { "恢复目标目录已被占用，请重试。" }
            check(target.renameTo(dir)) { "恢复目录落盘失败。" }
            val registered = try {
                libraries.registerMounted(previous.id, id, label, dir)
            } catch (e: Exception) {
                dir.deleteRecursively()
                throw e
            }
            val payload = JSONObject().put("createdId", registered.id).put("name", registered.name)
                .put("restored", true).put("switched", false)
                .put("cards", result.optLong("cardCount", info.optLong("cardCount")))
                .put("assets", result.optInt("assetsInstalled", info.optInt("assetCount")))
            return payload
        } finally {
            // 导入已复制到独立目录，暂存文件无论成败都回收。
            tempFile.delete()
        }
    }

    @JavascriptInterface
    fun discard(ticket: String) {
        if (ticket.isBlank()) return
        val pending = preview.get()
        if (pending?.ticket == ticket && preview.compareAndSet(pending, null)) pending.file.delete()
    }

    /** 取消当前待确认的恢复预览（用户关闭对话框或发起新请求时回收暂存文件）。 */
    fun discardCurrent() {
        invalidatePending()
    }

    override fun close() {
        closed = true
        invalidatePending()
    }
}
