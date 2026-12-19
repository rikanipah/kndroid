package com.incremental.reading

import android.app.Activity
import android.app.AlertDialog
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import java.util.concurrent.atomic.AtomicBoolean

/** 只注册到随应用打包的页面。确认框与进度框由原生侧持有，页面不能选择恢复来源。 */
internal class RecoveryDialog(
    private val activity: Activity, private val view: WebView, private val db: Db,
    private val page: LibraryPage, private val images: CardImages, private val version: String
) {
    private val active = AtomicBoolean(false)
    private var dialog: AlertDialog? = null

    fun close() {
        active.set(false)
        dialog?.dismiss()
        dialog = null
    }

    private fun ready() = active.get() && page.alone() && !images.choosing() &&
        !activity.isFinishing && !activity.isDestroyed

    private fun stop(message: String) {
        close()
        if (!activity.isFinishing && !activity.isDestroyed)
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private fun checkPage(next: () -> Unit) {
        if (!ready() || view.url != CardImages.PAGE) return stop("请先结束其他编辑或文件选择。")
        view.evaluateJavascript("window.__kasaneriRecoveryReady?.() === true") {
            if (it == "true" && ready() && view.url == CardImages.PAGE) next()
            else stop("请先保存编辑，结束操作后再回溯。")
        }
    }

    @JavascriptInterface
    fun request() {
        if (!active.compareAndSet(false, true)) return
        val proposal = try {
            RecoveryRequest.prepare(db, activity.noBackupFilesDir, page)
        } catch (e: Exception) {
            activity.runOnUiThread { stop(e.message ?: "无法核对回溯资料库。") }
            return
        }
        activity.runOnUiThread {
            checkPage {
                dialog = AlertDialog.Builder(activity)
                    .setTitle("应用桌面回溯快照？")
                    .setMessage("资料库：${proposal.name}\n桌面：${proposal.address}\n\n" +
                        "将先备份本机资料库，再用桌面当前分发的快照替换。原有 ${proposal.count} 条待发记录会留在备份里，不再发送。")
                    .setNegativeButton("取消") { _, _ -> close() }
                    .setOnCancelListener { close() }
                    .setPositiveButton("备份并回溯") { _, _ ->
                        dialog = AlertDialog.Builder(activity).setMessage("正在核对快照并备份本机资料库…")
                            .setCancelable(false).show()
                        checkPage { apply(proposal) }
                    }.show()
            }
        }
    }

    private fun apply(proposal: RecoveryRequest) {
        Thread {
            val result = runCatching { proposal.install(version, ::ready) }
            activity.runOnUiThread {
                if (!active.get()) return@runOnUiThread
                if (result.isSuccess) {
                    close()
                    if (!activity.isDestroyed && !activity.isFinishing) activity.recreate()
                } else {
                    val reason = result.exceptionOrNull()?.message.orEmpty()
                    stop(when {
                        "版本" in reason -> "版本或优先度刻度不一致，已停止回溯。"
                        "编辑" in reason || "草稿" in reason -> "请先保存编辑，结束操作后再回溯。"
                        "共享" in reason -> "共享授权已变化，请重新核对。"
                        "没有可应用" in reason -> reason
                        else -> "未能完成回溯，请核对桌面连接与快照后重试。"
                    })
                }
            }
        }.start()
    }
}
