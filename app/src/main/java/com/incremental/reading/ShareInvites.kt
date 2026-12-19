package com.incremental.reading

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** 设备授权独立于资料库快照。只有已核对配对设备的原生宿主可以交付邀请。 */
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
            check(row.get("inviteId") == id && row.get("name") is String && row.get("address") is String &&
                row.get("queued") is Boolean && row.get("status") in setOf("pending", "accepted", "rejected", "revoked"))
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

    private fun same(row: JSONObject, route: JSONObject, address: String) =
        row.get("address") == address && keys.all { row.get(it) == route.get(it) }

    // 消息中发送方在前。本机保存的传输路由则是本机在前。
    fun receiveVerified(local: String, paired: String, address: String, message: JSONObject): String = synchronized(lock) {
        validate(message)
        val status = message.get("status") as String
        val name = message.get("name") as String
        check(message.get("targetId") == local && message.get("deviceId") == paired && address.isNotBlank() &&
            name.isNotBlank() && name.length <= 160 && status in setOf("pending", "revoked"))
        val id = message.getString("inviteId")
        val shared = message.getString("sharedId")
        val row = JSONObject().put("deviceId", local).put("targetId", paired).put("inviteId", id)
            .put("sharedId", shared).put("address", address).put("name", name).put("status", status).put("queued", false)
        val rows = load()
        val old = rows.optJSONObject(id)
        if (old != null) {
            check(same(old, row, address))
            val prior = old.getString("status")
            if (prior in terminal || status == "pending") return@synchronized prior
        } else if (status == "pending") {
            for (key in rows.keys()) {
                val other = rows.getJSONObject(key as String)
                check(other.get("status") in terminal || other.get("sharedId") != shared || other.get("targetId") != paired)
            }
        }
        save(rows.put(id, row))
        status
    }

    /** 由宿主在用户明确选择后调用。投递回执本身永远不能把待确认改为接受。 */
    fun decide(route: JSONObject, address: String, decision: String) = synchronized(lock) {
        val rows = load()
        val row = rows.getJSONObject(route.getString("inviteId"))
        check(same(row, route, address))
        val prior = row.get("status")
        check(prior == "pending" && decision in setOf("accepted", "rejected") ||
            prior == "accepted" && decision == "revoked")
        row.put("status", decision).put("queued", true)
        save(rows)
    }

    fun deliver(client: SyncClient, route: JSONObject, currentSession: () -> Boolean = { true }) {
        val id = route.getString("inviteId")
        fun current(): JSONObject {
            val row = load().getJSONObject(id)
            check(same(row, route, client.peer) && row.get("queued") == true && row.get("status") != "pending")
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
            check(same(row, route, client.peer) && row.get("queued") == true && row.get("status") == before.get("status"))
            val status = ack.get("status") as String
            check(ack.get("inviteId") == id && (status == before.get("status") || status in terminal))
            row.put("status", status).put("queued", false)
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
                (it.get("queued") == true || it.get("status") == "pending")
        }
    }

    fun approved(local: String, address: String, bound: JSONObject?): JSONObject = synchronized(lock) {
        val rows = load()
        val matches = rows.keys().asSequence().map { rows.getJSONObject(it as String) }.filter {
            it.get("deviceId") == local && it.get("address") == address && it.get("status") == "accepted" &&
                it.get("queued") == false && (bound == null || same(it, bound, address))
        }
        checkNotNull(matches.singleOrNull()) { "请先确认唯一的资料库共享邀请。" }
    }

    fun requireActive(route: JSONObject, address: String) = synchronized(lock) {
        val row = load().optJSONObject(route.getString("inviteId"))
        check(row != null && same(row, route, address) && row.get("status") == "accepted" && row.get("queued") == false) {
            "共享邀请尚未确认或已撤销。"
        }
    }

    companion object { private val lock = Any() }
}
