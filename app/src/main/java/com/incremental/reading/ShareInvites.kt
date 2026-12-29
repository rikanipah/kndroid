package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** 设备授权独立于资料库快照。支持双向发起与接收共享邀请，只有已核对配对设备的原生宿主可以交付邀请。 */
internal class ShareInvites(private val root: File) {
    private val file = File(root, "share-invites.json")
    private val keys = listOf("inviteId", "sharedId", "deviceId", "targetId")
    private val terminal = setOf("revoked", "rejected")

    private fun validate(route: JSONObject) {
        for (key in keys) {
            val id = route.get(key) as String
            check(UUID.fromString(id).toString() == id)
        }
        check(route.get("deviceId") != route.get("targetId"))
    }

    private fun load(): JSONObject {
        if (Files.notExists(file.toPath())) return JSONObject()
        check(file.isFile && !Files.isSymbolicLink(file.toPath()))
        val data = JSONObject(file.readText())
        check(data.get("schema") == 1)
        val rows = data.getJSONObject("invites")
        for (id in rows.keys()) {
            val row = rows.getJSONObject(id as String)
            validate(row)
            val dir = row.optString("direction", "in")
            check(
                row.get("inviteId") == id &&
                    row.get("name") is String &&
                    row.get("address") is String &&
                    row.get("queued") is Boolean &&
                    dir in setOf("in", "out") &&
                    row.get("status") in setOf("pending", "accepted", "rejected", "revoked"),
            )
            if (!row.has("direction")) row.put("direction", "in")
        }
        return rows
    }

    private fun save(rows: JSONObject) {
        val temp = File.createTempFile("share-", ".tmp", root)
        try {
            FileOutputStream(temp).use {
                it.write(JSONObject().put("schema", 1).put("invites", rows).toString().toByteArray())
                it.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun same(row: JSONObject, route: JSONObject, address: String? = null) =
        (address == null || row.get("address") == address) && keys.all { row.get(it) == route.get(it) }

    fun list(local: String): JSONArray = synchronized(lock) {
        val rows = load()
        val out = JSONArray()
        for (key in rows.keys()) {
            val row = rows.getJSONObject(key as String)
            if (row.optString("deviceId").equals(local, ignoreCase = true)) {
                out.put(JSONObject(row.toString()))
            }
        }
        out
    }

    fun find(inviteId: String): JSONObject? = synchronized(lock) {
        load().optJSONObject(inviteId)?.let { JSONObject(it.toString()) }
    }

    fun clearPendingIncoming() = synchronized(lock) {
        if (Files.notExists(file.toPath())) return@synchronized
        val rows = load()
        val remove = mutableListOf<String>()
        for (key in rows.keys()) {
            val row = rows.getJSONObject(key as String)
            if (row.optString("direction", "in") == "in" && row.optString("status") == "pending") {
                remove.add(key)
            }
        }
        if (remove.isNotEmpty()) {
            remove.forEach { rows.remove(it) }
            save(rows)
        }
    }

    fun removeDevice(local: String, targetId: String) = synchronized(lock) {
        if (Files.notExists(file.toPath())) return@synchronized
        val rows = load()
        var mutated = false
        for (key in rows.keys()) {
            val row = rows.getJSONObject(key as String)
            if (row.optString("deviceId").equals(local, ignoreCase = true) &&
                row.optString("targetId").equals(targetId, ignoreCase = true) &&
                row.optString("status") in setOf("accepted", "pending")
            ) {
                row.put("status", "revoked").put("queued", true)
                mutated = true
            }
        }
        if (mutated) save(rows)
    }

    fun activeForLibrary(local: String, sharedId: String): List<JSONObject> = synchronized(lock) {
        val rows = load()
        rows.keys().asSequence().map { rows.getJSONObject(it as String) }
            .filter {
                it.optString("deviceId").equals(local, ignoreCase = true) &&
                    it.optString("sharedId") == sharedId &&
                    it.optString("status") == "accepted" &&
                    it.optBoolean("queued") == false
            }
            .map { JSONObject(it.toString()) }
            .toList()
    }

    fun isLibrarySharedWith(local: String, sharedId: String, targetId: String): JSONObject? = synchronized(lock) {
        val rows = load()
        rows.keys().asSequence().map { rows.getJSONObject(it as String) }.firstOrNull {
            it.optString("deviceId").equals(local, ignoreCase = true) &&
                it.optString("sharedId") == sharedId &&
                it.optString("targetId").equals(targetId, ignoreCase = true) &&
                it.optString("status") == "accepted" &&
                it.optBoolean("queued") == false
        }?.let { JSONObject(it.toString()) }
    }

    /** 主动向已配对设备发起资料库共享邀请。 */
    fun invite(local: String, targetId: String, address: String, sharedId: String, name: String): JSONObject = synchronized(lock) {
        val cleanName = name.trim()
        check(cleanName.isNotEmpty() && cleanName.length <= 160 && address.isNotBlank())
        val rows = load()
        for (key in rows.keys()) {
            val other = rows.getJSONObject(key as String)
            if (other.optString("status") !in terminal &&
                other.optString("deviceId").equals(local, ignoreCase = true) &&
                other.optString("sharedId") == sharedId &&
                other.optString("targetId").equals(targetId, ignoreCase = true)
            ) {
                return@synchronized JSONObject(other.toString())
            }
        }
        val id = UUID.randomUUID().toString()
        val row = JSONObject()
            .put("deviceId", local)
            .put("targetId", targetId)
            .put("inviteId", id)
            .put("sharedId", sharedId)
            .put("address", address)
            .put("name", cleanName)
            .put("status", "pending")
            .put("direction", "out")
            .put("queued", true)
        validate(row)
        save(rows.put(id, row))
        JSONObject(row.toString())
    }

    // 消息中发送方在前。本机保存的传输路由则是本机在前。
    fun receiveVerified(local: String, paired: String, address: String, message: JSONObject): String = synchronized(lock) {
        validate(message)
        val status = message.get("status") as String
        val name = message.get("name") as String
        check(
            message.get("targetId") == local &&
                message.get("deviceId") == paired &&
                address.isNotBlank() &&
                name.isNotBlank() &&
                name.length <= 160 &&
                status in setOf("pending", "accepted", "rejected", "revoked"),
        )
        val id = message.getString("inviteId")
        val shared = message.getString("sharedId")
        val rows = load()
        val old = rows.optJSONObject(id)
        if (old != null) {
            check(
                old.get("sharedId") == shared &&
                    old.get("deviceId") == local &&
                    old.get("targetId") == paired,
            )
            val prior = old.getString("status")
            val dir = old.optString("direction", "in")
            if (prior in terminal) return@synchronized prior
            if (status == "revoked") {
                old.put("status", "revoked").put("queued", false).put("address", address)
                save(rows)
                return@synchronized "revoked"
            }
            if (status == "pending" && dir == "in") return@synchronized prior
            check(dir == "out" && status != "pending" && (prior != "accepted" || status == "accepted")) {
                "共享状态已改变，请刷新。"
            }
            old.put("status", status).put("queued", false).put("address", address)
            save(rows)
            return@synchronized status
        }
        check(status in setOf("pending", "revoked")) { "共享邀请状态无效。" }
        if (status == "pending") {
            for (key in rows.keys()) {
                val other = rows.getJSONObject(key as String)
                check(other.get("status") in terminal || other.get("sharedId") != shared ||
                    other.get("targetId") != paired || !other.optString("deviceId").equals(local, ignoreCase = true))
            }
        }
        val row = JSONObject()
            .put("deviceId", local)
            .put("targetId", paired)
            .put("inviteId", id)
            .put("sharedId", shared)
            .put("address", address)
            .put("name", name)
            .put("status", status)
            .put("direction", "in")
            .put("queued", false)
        save(rows.put(id, row))
        status
    }

    /** 由宿主在用户明确选择后调用。投递回执本身永远不能把待确认改为接受。 */
    fun decide(route: JSONObject, address: String, decision: String) = synchronized(lock) {
        val rows = load()
        val row = rows.getJSONObject(route.getString("inviteId"))
        check(same(row, route, address))
        val prior = row.getString("status")
        val dir = row.optString("direction", "in")
        check(
            (dir == "in" && prior == "pending" && decision in setOf("accepted", "rejected")) ||
                (prior in setOf("pending", "accepted") && decision == "revoked"),
        ) { "共享状态已改变，请刷新。" }
        row.put("status", decision).put("queued", true).put("address", address)
        save(rows)
    }

    fun deliver(client: SyncClient, route: JSONObject, currentSession: () -> Boolean = { true }) {
        val id = route.getString("inviteId")
        fun current(): JSONObject {
            val row = load().getJSONObject(id)
            check(same(row, route) && row.get("queued") == true)
            return row
        }
        val before = synchronized(lock) { current() }
        check(currentSession())
        client.verifyDesktop(route.getString("targetId"))
        val message = JSONObject()
        for (key in keys + listOf("name", "status")) message.put(key, before.get(key))
        synchronized(lock) { check(current().get("status") == before.get("status")) }
        check(currentSession())
        val ack = client.shareDecision(message)
        synchronized(lock) {
            val rows = load()
            val row = rows.getJSONObject(id)
            check(same(row, route) && row.get("queued") == true && row.get("status") == before.get("status"))
            val status = ack.get("status") as String
            check(ack.get("inviteId") == id)
            // 仅处理投递回执：远端同意必须经独立的签名请求到达，不能从普通响应提权
            val nextStatus = when {
                status in terminal -> status
                status == before.get("status") || before.get("status") == "pending" -> before.getString("status")
                else -> error("共享回执状态不匹配。")
            }
            row.put("status", nextStatus).put("queued", false).put("address", client.peer)
            save(rows)
        }
    }

    // 已登记过共享的地址不能在授权待定或撤销后改走普通同步。
    fun requireUnmanaged(address: String) = synchronized(lock) {
        val rows = load()
        for (key in rows.keys()) {
            check(rows.getJSONObject(key as String).get("address") != address) { "此地址须先核对共享资料库。" }
        }
    }

    fun waiting(local: String, address: String): JSONObject? = synchronized(lock) {
        val rows = load()
        rows.keys().asSequence().map { rows.getJSONObject(it as String) }.firstOrNull {
            it.get("deviceId") == local && it.get("address") == address &&
                (it.get("queued") == true || (it.optString("direction", "in") == "in" && it.get("status") == "pending"))
        }
    }

    fun approved(local: String, address: String, bound: JSONObject?): JSONObject = synchronized(lock) {
        val rows = load()
        val matches = rows.keys().asSequence().map { rows.getJSONObject(it as String) }.filter {
            it.get("deviceId") == local &&
                (it.get("address") == address || bound != null && same(it, bound)) &&
                it.get("status") == "accepted" &&
                it.get("queued") == false &&
                (bound == null || same(it, bound))
        }
        checkNotNull(matches.singleOrNull()) { "请先确认唯一的资料库共享邀请。" }
    }

    fun requireActive(route: JSONObject, address: String? = null) = synchronized(lock) {
        val row = load().optJSONObject(route.getString("inviteId"))
        // 共享授权按加密配对的 deviceId/targetId/sharedId/inviteId 绑定，允许同一已验证设备在多地址/新局域网 IP 间动态切换。
        check(
            row != null &&
                same(row, route, null) &&
                row.get("status") == "accepted" &&
                row.get("queued") == false,
        ) {
            "共享邀请尚未确认或已撤销。"
        }
    }

    /** 经身份核验连接成功后刷新共享记录最近可达地址，便于后续优先路由。 */
    fun updateAddress(inviteId: String, address: String) = synchronized(lock) {
        val clean = address.trim()
        if (clean.isEmpty() || Files.notExists(file.toPath())) return@synchronized
        val rows = load()
        val row = rows.optJSONObject(inviteId) ?: return@synchronized
        if (row.optString("status") == "accepted" && row.optString("address") != clean) {
            row.put("address", clean)
            save(rows)
        }
    }

    /** 校验来自对端的路由（对端消息里 deviceId=对端，targetId=本机）。 */
    fun requireActiveInbound(inboundRoute: JSONObject) = synchronized(lock) {
        val localRoute = JSONObject()
            .put("inviteId", inboundRoute.getString("inviteId"))
            .put("sharedId", inboundRoute.getString("sharedId"))
            .put("deviceId", inboundRoute.getString("targetId"))
            .put("targetId", inboundRoute.getString("deviceId"))
        requireActive(localRoute, null)
    }

    companion object {
        private val lock = Any()
    }
}
