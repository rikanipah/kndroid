package com.incremental.reading

import android.app.Activity
import android.app.AlertDialog
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal typealias RecoveryProgress = (stage: String, done: Long, total: Long) -> Unit

/** 只注册到随应用打包的页面。确认框与进度框由原生侧持有，页面不能选择恢复来源。 */
internal class RecoveryDialog(
    private val activity: Activity, private val view: WebView, db: Db,
    private val page: LibraryPage, private val images: CardImages, private val version: String,
    private val libraries: LibraryRegistry, private val idle: () -> Boolean,
    private val currentDb: () -> Db = { db }
) {
    private val active = AtomicBoolean(false)
    @Volatile private var source: Db? = null
    private var dialog: AlertDialog? = null

    fun close() {
        active.set(false)
        dialog?.dismiss()
        dialog = null
    }

    private fun ready() = active.get() && source === currentDb() && page.alone() && !images.choosing() &&
        !activity.isFinishing && !activity.isDestroyed

    private fun stop(message: String) {
        close()
        if (!activity.isFinishing && !activity.isDestroyed)
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private fun checkPage(local: Boolean = false, next: () -> Unit) {
        if (!ready() || view.url != CardImages.PAGE) return stop("请先结束其他编辑或文件选择。")
        val guard = if (local) "__knLocalRecoveryReady" else "__kasaneriRecoveryReady"
        view.evaluateJavascript("window.$guard?.() === true") {
            if (it == "true" && ready() && view.url == CardImages.PAGE) next()
            else stop("请先保存编辑，结束操作后再恢复存档。")
        }
    }

    private fun showProgressDialog(initialStage: String): RecoveryProgress {
        val density = activity.resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val gap = (12 * density).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (16 * density).toInt(), pad, pad)
        }
        val label = TextView(activity).apply {
            text = initialStage
            textSize = 15f
        }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = gap }
        }
        container.addView(label)
        container.addView(bar)
        dialog = AlertDialog.Builder(activity)
            .setView(container)
            .setCancelable(false)
            .show()

        var lastStage = initialStage
        var lastAt = 0L
        return { stage, done, total ->
            val now = android.os.SystemClock.uptimeMillis()
            val force = stage != lastStage || (total > 0L && done >= total)
            if (force || now - lastAt >= 80L) {
                lastStage = stage
                lastAt = now
                val detail = when {
                    total <= 0L -> "$stage…"
                    stage == "下载桌面快照" -> {
                        val pct = ((done * 100L) / total).coerceIn(0L, 100L)
                        String.format(Locale.US, "%s %.1f / %.1f MB (%d%%)", stage, done / 1048576.0, total / 1048576.0, pct)
                    }
                    else -> {
                        val pct = ((done * 100L) / total).coerceIn(0L, 100L)
                        "$stage $done / $total ($pct%)"
                    }
                }
                val progressValue = if (total > 0L) ((done * 1000L) / total).toInt().coerceIn(0, 1000) else 0
                activity.runOnUiThread {
                    if (!active.get() || dialog == null) return@runOnUiThread
                    label.text = detail
                    if (total > 0L) {
                        if (bar.isIndeterminate) bar.isIndeterminate = false
                        bar.progress = progressValue
                    } else if (!bar.isIndeterminate) {
                        bar.isIndeterminate = true
                    }
                }
            }
        }
    }

    @JvmOverloads
    @JavascriptInterface
    fun request(selectionJson: String? = null) {
        if (!active.compareAndSet(false, true)) return
        val proposal = try {
            page.access {
                val current = currentDb()
                source = current
                RecoveryRequest.prepare(current, activity.noBackupFilesDir, page, selectionJson)
            }
        } catch (e: Exception) {
            active.set(false)
            activity.runOnUiThread { stop(e.message ?: "无法核对恢复存档。") }
            return
        }
        val chosen = RecoveryRequest.selectionSummary(selectionJson)?.let {
            "\n所选对端设备：${it.first}\n所选基准：${it.second}\n"
        }.orEmpty()
        activity.runOnUiThread {
            checkPage {
                dialog = AlertDialog.Builder(activity)
                    .setTitle("恢复存档？")
                    .setMessage("资料库：${proposal.name}\n桌面：${proposal.address}\n$chosen\n" +
                        "将用桌面当前分发的存档替换本机资料库。原有 ${proposal.count} 条待发记录会留在恢复前存档里，不再发送。")
                    .setNegativeButton("取消") { _, _ -> close() }
                    .setOnCancelListener { close() }
                    .setPositiveButton("恢复存档") { _, _ ->
                        val onProgress = showProgressDialog("正在连接桌面并准备恢复存档…")
                        checkPage { apply(proposal, onProgress) }
                    }.show()
            }
        }
    }

    // 页面仅传当前资料库编号。文件名必须来自本库回溯事务写入的指针。
    private fun backup(db: Db): String? = db.getKv("local_recovery_hold")
        ?: db.getKv("desktop_restore")?.let { org.json.JSONObject(it).optString("backup", "").ifBlank { null } }

    @JavascriptInterface
    fun canRecoverLocal(id: String): Boolean = runCatching {
        page.access {
            val entry = libraries.activeEntry()
            val db = currentDb()
            entry.id == id && entry.tree == null && entry.dbName == db.databaseName && backup(db) != null
        }
    }.getOrDefault(false)

    @JavascriptInterface
    fun recoverLocal(id: String) {
        if (!active.compareAndSet(false, true)) return
        try {
            page.access {
                val db = currentDb()
                source = db
                val entry = libraries.activeEntry()
                check(ready() && idle() && entry.id == id && entry.tree == null && entry.dbName == db.databaseName)
                val file = checkNotNull(backup(db))
                val date = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(file.substringBefore('-').toLong()))
                val state = db.getKv("library_snapshot")
                val config = db.getKv("sync_config")
                val pending = db.pendingOps().associate { it.first to it.second.toString() }
                val count = pending.size
                val hold = db.getKv("local_recovery_hold") != null
                activity.runOnUiThread {
                    checkPage(local = true) {
                        dialog = AlertDialog.Builder(activity)
                            .setTitle("恢复存档？")
                            .setMessage("资料库：${entry.name}\n存档时间：$date\n\n" +
                                "将先用当前库和 $count 条待发记录生成新存档，再恢复所选存档。单文件快照将清空。" +
                                "其他设备不受影响。恢复后同步保持停用，旧记录不会发送。可在同一入口反向恢复。")
                            .setNegativeButton("取消") { _, _ -> close() }
                            .setOnCancelListener { close() }
                            .setPositiveButton("恢复存档") { _, _ ->
                                val onProgress = showProgressDialog("正在校验存档并恢复…")
                                checkPage(local = true) {
                                    Thread {
                                        val result = runCatching {
                                            page.access {
                                                check(ready() && idle() && libraries.activeEntry() == entry &&
                                                    backup(db) == file && db.getKv("library_snapshot") == state &&
                                                    db.getKv("sync_config") == config &&
                                                    db.pendingOps().associate { it.first to it.second.toString() } == pending)
                                                MobileRecovery(db, activity.noBackupFilesDir).recover(file, { ready() && idle() }, onProgress)
                                            }
                                        }
                                        activity.runOnUiThread {
                                            if (active.get()) {
                                                if (result.isFailure) stop("恢复存档未完成，请核对存档、附件、草稿和资料库状态。")
                                                else {
                                                    close()
                                                    if (!activity.isDestroyed && !activity.isFinishing) activity.recreate()
                                                }
                                            }
                                        }
                                    }.start()
                                }
                            }.show()
                    }
                }
            }
        } catch (_: Exception) {
            activity.runOnUiThread { stop("没有可用于当前资料库的本机回退记录，或其他操作尚未结束。") }
        }
    }

    private fun apply(proposal: RecoveryRequest, onProgress: RecoveryProgress) {
        Thread {
            val result = runCatching { proposal.install(version, ::ready, onProgress) }
            activity.runOnUiThread {
                if (!active.get()) return@runOnUiThread
                if (result.isSuccess) {
                    close()
                    if (!activity.isDestroyed && !activity.isFinishing) activity.recreate()
                } else {
                    val err = result.exceptionOrNull()
                    android.util.Log.e("KasaneriRecovery", "apply failed: ${err?.message}", err)
                    val reason = err?.message.orEmpty()
                    stop(when {
                        "版本" in reason -> "版本或优先度刻度不一致，已停止恢复存档。"
                        "编辑" in reason || "草稿" in reason -> "请先保存编辑，结束操作后再恢复存档。"
                        "共享" in reason -> "共享授权已变化，请重新核对。"
                        "没有可应用" in reason -> reason
                        else -> "未能完成恢复存档：${reason.ifBlank { err?.javaClass?.simpleName ?: "请核对桌面连接与快照后重试。" }}"
                    })
                }
            }
        }.start()
    }
}
