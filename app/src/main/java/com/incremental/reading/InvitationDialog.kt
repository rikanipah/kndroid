package com.incremental.reading

import android.app.Activity
import android.app.AlertDialog
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

/** 只有用户在内置页面明确开启接收时才监听。接受邀请不执行换库。 */
internal class InvitationDialog(
    private val activity: Activity, private val view: WebView, private val db: Db,
    private val page: LibraryPage, private val version: String
) {
    private val active = AtomicReference<Session?>()
    private val root = activity.noBackupFilesDir
    private val invites = ShareInvites(root)

    fun close() { active.getAndSet(null)?.stop() }

    @JavascriptInterface
    fun request() {
        if (active.get() != null) return
        val session = runCatching {
            page.access {
                val raw = checkNotNull(db.getKv("sync_config"))
                val cfg = JSONObject(raw)
                check(cfg.get("enabled") == true && cfg.getString("passphrase").isNotBlank())
                check(cfg.getInt("port") in 1024..65535)
                Session(raw, cfg, cfg.pairingId(), cfg.singleDesktop())
            }
        }.getOrNull()
        activity.runOnUiThread {
            if (view.url != CardImages.PAGE || !activity.hasWindowFocus() || !page.alone()) return@runOnUiThread
            if (session == null) {
                Toast.makeText(activity, "请先启用同步，设置口令和一个桌面地址。", Toast.LENGTH_LONG).show()
            } else if (active.compareAndSet(null, session)) {
                view.evaluateJavascript("window.__kasaneriInvitationReady?.() === true") {
                    if (active.get() === session) {
                        if (it == "true" && view.url == CardImages.PAGE) session.start() else close()
                    }
                }
            }
        }
    }

    private inner class Session(val raw: String, val cfg: JSONObject, val local: String, val peer: String) {
        private val port = cfg.getInt("port")
        private val client = SyncClient(peer, cfg.getString("passphrase"), version, local, SyncProtocol.ASCENDING)
        @Volatile private var receiver: InvitationReceiver? = null
        private var dialog: AlertDialog? = null

        fun stop() {
            runCatching { receiver?.close() }
            dialog?.dismiss()
        }

        private fun current() = active.get() === this && page.alone() && !activity.isDestroyed && !activity.isFinishing
        private fun valid() = current() && db.getKv("sync_config") == raw

        private fun end(text: String) {
            if (!active.compareAndSet(this, null)) return
            stop()
            if (!activity.isDestroyed && !activity.isFinishing) {
                Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
                if (view.url == CardImages.PAGE) view.evaluateJavascript("window.__kasaneriRefreshSharing?.()", null)
            }
        }

        private fun builder(title: String, body: String) = AlertDialog.Builder(activity)
            .setTitle(title).setMessage(body).setOnCancelListener { close() }

        fun start() {
            val waiting = try { invites.waiting(local, peer) } catch (_: Exception) {
                return end("无法读取本机邀请记录。")
            }
            if (waiting != null) return confirm(waiting)
            dialog = builder("接收桌面邀请？", "仅在此页面监听 2 分钟。\n桌面：$peer\n本机端口：$port\n配对 ID：$local")
                .setNegativeButton("取消") { _, _ -> close() }
                .setPositiveButton("开始接收") { _, _ -> listen() }.show()
        }

        private fun listen() {
            dialog = builder("等待桌面邀请", "请在桌面登记此设备并邀请共享。\n配对 ID：$local\n端口：$port")
                .setNegativeButton("停止接收") { _, _ -> close() }.show()
            Thread {
                val result = runCatching {
                    check(valid())
                    InvitationReceiver(root, client, local, port, current = ::valid).use {
                        receiver = it
                        it.await()
                    }
                }
                activity.runOnUiThread {
                    if (active.get() !== this) return@runOnUiThread
                    dialog?.dismiss()
                    when {
                        result.isFailure -> end("无法接收邀请，请核对端口和同步设置。")
                        result.getOrNull() == null -> end("接收已结束。")
                        else -> startAfterReceipt()
                    }
                }
            }.start()
        }

        private fun startAfterReceipt() {
            val row = runCatching { invites.waiting(local, peer) }.getOrNull()
            if (row != null) confirm(row) else end("共享状态已更新。")
        }

        private fun confirm(row: JSONObject) {
            val queued = row.getBoolean("queued")
            val decision = if (queued) row.getString("status") else "accepted"
            val label = when (decision) { "accepted" -> "接受"; "rejected" -> "拒绝"; else -> "撤销" }
            val title = if (queued) "重发“$label”决定？" else "接受资料库共享？"
            val body = "资料库：${row.getString("name")}\n桌面：$peer\n设备 ID：${row.getString("targetId")}\n\n请核对桌面设备。接受后仍须单独确认整库回溯。"
            val prompt = builder(title, body).setNegativeButton("稍后") { _, _ -> close() }
                .setPositiveButton(if (queued) "重发" else "接受") { _, _ -> send(row, decision) }
            if (!queued) prompt.setNeutralButton("拒绝") { _, _ -> send(row, "rejected") }
            dialog = prompt.show()
        }

        private fun send(row: JSONObject, decision: String) {
            dialog = builder("正在通知桌面", peer).setCancelable(false).show()
            Thread {
                val result = runCatching {
                    check(valid())
                    if (!row.getBoolean("queued")) invites.decide(row, peer, decision)
                    invites.deliver(client, row, ::valid)
                }
                activity.runOnUiThread {
                    end(if (result.isSuccess) "桌面已回执，请核对共享状态。" else "决定未确认，请重新打开接收入口核对。")
                }
            }.start()
        }
    }
}
