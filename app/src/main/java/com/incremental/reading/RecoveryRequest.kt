package com.incremental.reading

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

internal fun JSONObject.singleDesktop(): String {
    val groups = getJSONArray("peers")
    check(groups.length() == 1) { "当前仅支持一个桌面设备。" }
    val addresses = groups.getJSONObject(0).getJSONArray("addresses")
    check(addresses.length() == 1 && addresses.getString(0).isNotBlank()) { "当前仅支持一个桌面地址。" }
    return addresses.getString(0)
}

/** 同一进程里，换库后旧 WebView 持有的快照不得再写回。 */
internal class LibraryPage : AutoCloseable {
    private val opened = generation
    @Volatile private var closed = false
    init { pages.incrementAndGet() }

    fun current() = !closed && opened === generation
    fun alone() = current() && pages.get() == 1

    fun <T> access(action: () -> T): T = synchronized(LibraryAccess) {
        check(current()) { "资料库已更换，请重新打开页面。" }
        action()
    }

    @Synchronized override fun close() {
        if (!closed) {
            closed = true
            pages.decrementAndGet()
        }
    }

    companion object {
        private val pages = AtomicInteger()
        @Volatile private var generation = Any()
        fun replaced() { generation = Any() }
    }
}

/** 原生确认框绑定当时的库、连接、邀请和待发内容。网页不传路径、地址或口令。 */
internal class RecoveryRequest private constructor(
    private val db: Db, private val dir: File, private val page: LibraryPage,
    private val config: String, private val binding: String?, private val snapshot: String,
    private val pending: Map<String, String>, private val grant: JSONObject
) {
    val name = grant.getString("name")
    val address = grant.getString("address")
    val count = pending.size

    fun install(version: String, ready: () -> Boolean): String = page.access {
        check(page.alone() && ready() && db.getKv("sync_config") == config &&
            db.getKv("desktop_restore") == binding && db.getKv("library_snapshot") == snapshot &&
            queue(db) == pending) { "资料库或编辑状态已变化，请重新确认。" }
        val cfg = JSONObject(config)
        val invites = ShareInvites(dir)
        val local = cfg.pairingId()
        val prior = binding?.let { JSONObject(it) }
        val client = SyncClient(address, cfg.getString("passphrase"), version, local, db.syncPriorityScale())
        val transfer = RestoreTransfer(client, grant.getString("sharedId"), local, grant.getString("targetId"),
            grant.getString("inviteId"), prior?.getString("generation")) {
            check(page.alone() && ready()) { "页面已变化，已停止回溯。" }
            invites.requireActive(grant, address)
        }
        checkNotNull(transfer.install(db, dir) { page.alone() && ready() }) { "桌面没有可应用的回溯快照。" }
    }

    companion object {
        private fun queue(db: Db) = db.pendingOps().associate { it.first to it.second.toString() }

        fun prepare(db: Db, dir: File, page: LibraryPage): RecoveryRequest = page.access {
            check(page.alone() && db.getKv("local_recovery_hold") == null) { "请先核对其他页面和本机恢复记录。" }
            RecoveryStore(dir).checkDrafts()
            val config = checkNotNull(db.getKv("sync_config"))
            val cfg = JSONObject(config)
            val peer = cfg.singleDesktop()
            val prior = db.getKv("desktop_restore")
            val blocked = cfg.optString("restoreBlockedAddress", "")
            check((blocked == peer || (prior == null && blocked.isEmpty())) &&
                cfg.get("enabled") == true && cfg.getString("passphrase").isNotBlank()) {
                "请先核对同步设置与桌面回溯状态。"
            }
            val bound = prior?.let { JSONObject(it) }
            check(bound == null || bound.get("address") == peer)
            val grant = ShareInvites(dir).approved(cfg.pairingId(), peer, bound?.getJSONObject("route"))
            RecoveryRequest(db, dir, page, config, prior, checkNotNull(db.getKv("library_snapshot")), queue(db), grant)
        }
    }
}
