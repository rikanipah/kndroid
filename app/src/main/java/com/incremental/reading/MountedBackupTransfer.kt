package com.incremental.reading

import android.content.Intent
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.atomic.AtomicReference

/** 挂载库仅导出。选择器与回调由主线程调度，文件操作在后台完成。 */
internal class MountedBackupTransfer(
    private val activity: MainActivity,
    private val view: WebView,
    private val page: LibraryPage,
    private val bridge: RustLibraryBridge,
) : AutoCloseable {
    private class Request(val id: String) {
        lateinit var ticket: String
        var waiting = false
        @Volatile var cancelled = false
    }

    private val current = AtomicReference<Request?>(null)
    @Volatile private var closed = false

    fun idle(): Boolean = current.get() == null

    private fun alive() = !closed && !activity.isFinishing && !activity.isDestroyed && page.current()

    private fun checkReady(request: Request) {
        check(alive() && current.get() === request && !request.cancelled) { "备份请求已失效。" }
        check(page.alone()) { "请先关闭其他资料库窗口。" }
    }

    private fun active(request: Request): LibraryRegistry.Entry {
        checkReady(request)
        val entry = activity.libraries.activeEntry()
        check(entry.mountedV48 && entry.id == request.id) { "当前挂载资料库已变化，请重新导出。" }
        return entry
    }

    @JavascriptInterface
    fun start(id: String): Boolean {
        if (id.isBlank() || !alive() || !page.alone()) return false
        val request = Request(id)
        if (!current.compareAndSet(null, request)) return false
        return try {
            val name = page.access {
                val entry = active(request)
                request.ticket = bridge.backupTicket(id)
                entry.name.map { if (it in "\\/:*?\"<>|") '_' else it }.joinToString("")
            }
            checkReady(request)
            activity.runOnUiThread { choose(request, name) }
            true
        } catch (_: Exception) {
            current.compareAndSet(request, null)
            false
        }
    }

    private fun choose(request: Request, name: String) {
        if (!alive() || request.cancelled || view.url != CardImages.PAGE) {
            current.compareAndSet(request, null)
            return
        }
        try {
            checkReady(request)
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_TITLE, "备份-$name.kn")
            }
            request.waiting = true
            activity.startActivityForResult(intent, LibraryTransfer.REQUEST)
        } catch (e: Exception) {
            finish(request, failure(e))
        }
    }

    fun result(uri: Uri?) = activity.runOnUiThread {
        val request = current.get() ?: return@runOnUiThread
        if (!request.waiting) return@runOnUiThread
        request.waiting = false
        if (uri == null || request.cancelled || !alive() || view.url != CardImages.PAGE) {
            finish(request, JSONObject().put("cancel", true))
            return@runOnUiThread
        }
        Thread({
            val response = try {
                export(request, uri)
                JSONObject().put("exported", true)
            } catch (e: Exception) {
                failure(e)
            } catch (_: StackOverflowError) {
                failure(IllegalArgumentException("资料库层级异常。"))
            }
            finish(request, response)
        }, "kn-mounted-backup").start()
    }

    private fun export(request: Request, uri: Uri) {
        checkReady(request)
        MountedBackupSink.checkDestination(activity, uri, null)
        val dir = Files.createTempDirectory(activity.cacheDir.toPath(), "kn-mounted-backup-").toFile()
        try {
            val output = File(dir, "backup.kn")
            page.access {
                active(request)
                check(Files.notExists(output.toPath(), LinkOption.NOFOLLOW_LINKS)) { "备份临时文件已存在。" }
                bridge.packBackup(request.id, request.ticket, output)
            }
            check(Files.isRegularFile(output.toPath(), LinkOption.NOFOLLOW_LINKS) && output.length() > 0) {
                "未生成有效的备份文件。"
            }
            checkReady(request)
            MountedBackupSink.write(activity, uri, null, output) {
                check(bridge.backupTicket(request.id) == request.ticket) { "资料库已切换，请重新导出。" }
                checkReady(request)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun failure(e: Exception): JSONObject {
        val message = if (e is IllegalStateException || e is IllegalArgumentException) e.message else null
        return JSONObject().put("error", message?.takeIf { it.any { c -> c.code > 255 } }
            ?: "无法导出挂载资料库，请检查授权及可用空间。")
    }

    private fun finish(request: Request, response: JSONObject) = activity.runOnUiThread {
        if (!current.compareAndSet(request, null)) return@runOnUiThread
        if (!request.cancelled && alive() && view.url == CardImages.PAGE) {
            view.evaluateJavascript("window.__knTransferResult?.($response)", null)
        }
    }

    @JavascriptInterface
    fun discard() {
        // 同一请求码无法区分两次选择器，收到旧结果或后台任务结束前不接受新请求。
        current.get()?.cancelled = true
    }

    override fun close() {
        closed = true
        current.set(null)
    }
}
