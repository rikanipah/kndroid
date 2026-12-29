package com.incremental.reading

import android.webkit.WebView
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal fun mountedPackageVersion(context: android.content.Context): String =
    context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

/** 后台执行网络同步，完成后经 `window.__knNativeResolve` 回传；切库后不得把结果交给新会话。 */
internal class MountedSyncAsync(
    private val session: () -> String,
    private val handler: (String, String) -> String,
) : AutoCloseable {
    private val busy = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kn-mounted-sync").apply { isDaemon = true }
    }

    private fun reply(view: WebView, callId: String, raw: String) {
        if (view.url != CardImages.PAGE) return
        view.evaluateJavascript(
            "window.__knNativeResolve?.(${JSONObject.quote(callId)},${JSONObject.quote(raw)})",
            null,
        )
    }

    fun dispatch(view: WebView, callId: String, op: String, argJson: String, origin: String) {
        require(callId.isNotBlank() && callId.length <= 128 && origin == session()) { "同步会话已失效。" }
        if (!busy.compareAndSet(false, true)) {
            val busyReply = JSONObject().put("error", "上一项同步尚未结束，请稍后重试。").toString()
            view.post { reply(view, callId, busyReply) }
            return
        }
        worker.execute {
            val response = try {
                handler(op, argJson)
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "同步操作失败。").toString()
            } finally {
                busy.set(false)
            }
            view.post {
                if (worker.isShutdown) return@post
                val valid = runCatching { origin == session() }.getOrDefault(false)
                val text = if (valid) response else JSONObject().put("error", "资料库已切换，请重新打开页面。").toString()
                reply(view, callId, text)
            }
        }
    }

    override fun close() {
        worker.shutdownNow()
    }
}
