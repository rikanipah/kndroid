package com.incremental.reading

import android.webkit.WebView
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** 后台任务只消费已取出的样本，不持有资料库锁。切换后不得把结果交给新会话。 */
internal class MountedOptimizer(private val view: WebView, private val session: () -> String) : AutoCloseable {
    private val busy = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "kn-mounted-fsrs6") }

    private fun reply(id: String, raw: String) {
        if (view.url != CardImages.PAGE || worker.isShutdown) return
        view.evaluateJavascript("window.__knNativeResolve?.(${JSONObject.quote(id)},${JSONObject.quote(raw)})", null)
    }

    private fun failure(message: String) = JSONObject().put("error", message).toString()

    fun run(id: String, op: String, args: String, origin: String) {
        require(id.isNotBlank() && id.length <= 128 && origin == session()) { "训练会话已失效。" }
        require(op == "coreOptimizeFsrs6Csv" || op == "coreRetentionReport") { "不支持的训练请求。" }
        if (!busy.compareAndSet(false, true)) {
            val busyReply = JSONObject().put("code", "OPTIMIZER_BUSY")
                .put("error", "上一项训练尚未退出，请稍后重试。").toString()
            view.post { reply(id, busyReply) }
            return
        }
        worker.execute {
            val response = try {
                if (op == "coreOptimizeFsrs6Csv") CoreNative.optimizeFsrs6CsvJson(args)
                else CoreNative.retentionReportJson(args)
            } catch (_: Exception) {
                failure("参数计算失败，原设置已保留。")
            } finally {
                busy.set(false)
            }
            view.post {
                if (!worker.isShutdown) {
                    val valid = runCatching { origin == session() }.getOrDefault(false)
                    reply(id, if (valid) response else failure("资料库已切换，请重新优化。"))
                }
            }
        }
    }

    override fun close() { worker.shutdownNow() }
}
