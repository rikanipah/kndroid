package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 排程冲突按需读取对端当前学习历史（对齐桌面 `peer-card-history.ts` 与 `card-history-transport.ts`）。
 * 只接受单卡编号、复习/待办分类与非负分页偏移，不接收地址、口令或卡号列表；
 * 请求前、请求中与返回前都复核同步开关、配对暂停、共享授权、地址与口令快照一致；
 * 仅返回校验后的 `{history,total}`，不写库、不缓存。
 */
internal const val MAX_SAFE_INTEGER = 9007199254740991L

internal object MountedConflictPeerHistory {
    private val FIELDS = setOf("peerDeviceId", "nodeId", "category", "offset")

    /** 单卡编号、复习/待办分类与非负安全整数偏移校验（SyncClient 请求前与宿主入口共用）。 */
    fun validRequest(nodeId: String, category: String, offset: Long): Boolean =
        nodeId.isNotEmpty() && nodeId.length <= 200 && (category == "review" || category == "todo") &&
            offset in 0..MAX_SAFE_INTEGER

    /** 严格校验对端返回分页：history 为对象数组且不超过 1000 条，total 为非负安全整数。 */
    fun page(reply: JSONObject): JSONObject {
        val history = reply.opt("history") as? JSONArray
        check(history != null && history.length() <= 1000) { "对端返回的学习历史数据无效。" }
        val total = reply.opt("total")
        check(total is Int || total is Long) { "对端返回的学习历史数据无效。" }
        val count = (total as Number).toLong()
        check(count in 0..MAX_SAFE_INTEGER) { "对端返回的学习历史数据无效。" }
        for (i in 0 until history.length()) {
            val row = history.opt(i) as? JSONObject ?: error("对端返回的学习历史数据无效。")
            val id = row.opt("id") as? String
            val at = row.opt("at") as? Number
            check(!id.isNullOrEmpty() && at != null && at.toDouble().isFinite()) { "对端返回的学习历史数据无效。" }
        }
        return JSONObject().put("history", JSONArray(history.toString())).put("total", count)
    }

    private data class Request(
        val peerDeviceId: String,
        val nodeId: String,
        val category: String,
        val offset: Long,
    )

    private data class Grant(
        val address: String,
        val passphrase: String,
        val localId: String,
        val binding: JSONObject?,
        val route: JSONObject,
    ) {
        val key: String = listOf(address, passphrase, localId, binding?.toString().orEmpty(), route.toString())
            .joinToString("\u0000")
    }

    internal class Deps(
        val version: String,
        val readConfig: () -> JSONObject,
        val readBinding: () -> JSONObject?,
        val readSharedId: () -> String,
        val invites: ShareInvites,
        val client: (address: String, passphrase: String, localId: String, binding: JSONObject?, route: JSONObject?) -> SyncClient =
            { address, passphrase, localId, binding, route ->
                SyncClient(
                    address, passphrase, version, localId, SyncProtocol.ASCENDING,
                    binding = binding, invites = invites, sharedRoute = if (binding == null) route else null,
                )
            },
    )

    private fun safeOffset(value: Any?): Long? {
        val number: Long = when (value) {
            is Int -> value.toLong()
            is Long -> value
            is Double -> if (value.isFinite() && Math.floor(value) == value && Math.abs(value) <= MAX_SAFE_INTEGER) {
                value.toLong()
            } else return null
            else -> return null
        }
        return number.takeIf { it in 0..MAX_SAFE_INTEGER }
    }

    private fun parse(json: String): Request {
        val body = runCatching { JSONObject(json) }.getOrElse { error("无效请求。") }
        val keys = body.keys()
        while (keys.hasNext()) check(keys.next() in FIELDS) { "无效请求。" }
        val rawPeer = body.opt("peerDeviceId") as? String ?: error("无效请求。")
        val peerDeviceId = rawPeer.trim().lowercase()
        check(runCatching { UUID.fromString(peerDeviceId).toString() == peerDeviceId }.getOrDefault(false)) { "无效请求。" }
        val nodeId = body.opt("nodeId") as? String ?: error("无效请求。")
        val category = body.opt("category") as? String ?: error("无效请求。")
        val offset = safeOffset(body.opt("offset")) ?: error("无效请求。")
        check(validRequest(nodeId, category, offset)) { "无效请求。" }
        return Request(peerDeviceId, nodeId, category, offset)
    }

    private fun peerAddresses(peer: JSONObject): List<String> {
        val out = LinkedHashSet<String>()
        val last = peer.optString("lastAddress", "").trim()
        if (last.isNotEmpty()) out.add(last)
        val arr = peer.optJSONArray("addresses")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val value = arr.optString(i, "").trim()
                if (value.isNotEmpty()) out.add(value)
            }
        }
        val single = peer.optString("address", "").trim()
        if (single.isNotEmpty()) out.add(single)
        return out.toList()
    }

    private fun authorize(request: Request, deps: Deps): Grant {
        val cfg = deps.readConfig()
        check(cfg.optBoolean("enabled", false)) { "请先开启「启用同步」。" }
        check(!cfg.optBoolean("libraryPaused", false)) { "资料库同步已暂停。" }
        check(cfg.optBoolean("librarySyncEnabled", true)) { "当前资料库已移出同步。" }
        check(cfg.optString("restoreBlockedAddress", "").isBlank()) { "普通同步已暂停，请先核对整库恢复。" }
        val localId = runCatching { cfg.pairingId() }.getOrElse { error("本机设备标识无效。") }.trim().lowercase()
        check(localId.isNotEmpty() && request.peerDeviceId != localId) {
            "无法确定对端设备，不能按需获取对端当前学习历史。"
        }
        val peers = cfg.optJSONArray("peers") ?: JSONArray()
        val peer = (0 until peers.length()).mapNotNull { peers.optJSONObject(it) }
            .firstOrNull { it.optString("deviceId", "").trim().lowercase() == request.peerDeviceId }
            ?: error("对端设备未配对或已移除。")
        check(!peer.optBoolean("paused", false)) { "对端设备已暂停。" }
        val passphrase = cfg.optString("passphrase", "")
        val binding = deps.readBinding()
        if (binding != null) {
            val address = binding.optString("address", "").trim()
            val route = binding.optJSONObject("route") ?: error("整库恢复记录缺少共享路线。")
            check(address.isNotEmpty()) { "对端设备缺少有效地址。" }
            check(route.optString("targetId").trim().lowercase() == request.peerDeviceId) {
                "设备与整库恢复记录不一致，请核对共享设备。"
            }
            check(route.optString("deviceId").trim().lowercase() == localId) { "本机设备标识无效。" }
            deps.invites.approved(localId, address, route)
            return Grant(address, passphrase, localId, JSONObject(binding.toString()), JSONObject(route.toString()))
        }
        val sharedId = deps.readSharedId()
        check(sharedId.isNotBlank()) { "当前资料库缺少共享标识。" }
        val grant = deps.invites.isLibrarySharedWith(localId, sharedId, request.peerDeviceId)
            ?: error("本库未与对端共享或同步已暂停，不能获取对端当前学习历史。")
        val route = JSONObject()
            .put("inviteId", grant.getString("inviteId"))
            .put("sharedId", grant.getString("sharedId"))
            .put("deviceId", grant.getString("deviceId"))
            .put("targetId", grant.getString("targetId"))
        deps.invites.requireActive(route)
        val address = peerAddresses(peer).firstOrNull() ?: grant.optString("address", "").trim()
        check(address.isNotEmpty()) { "对端设备缺少有效地址。" }
        return Grant(address, passphrase, localId, null, route)
    }

    private fun unchanged(request: Request, before: Grant, deps: Deps) {
        val current = authorize(request, deps)
        check(current.key == before.key) { "共享状态已改变，请刷新。" }
    }

    /** 宿主入口：异常转为 `{error}`，不写库、不缓存。 */
    fun handle(
        json: String,
        version: String,
        readConfig: () -> JSONObject,
        readBinding: () -> JSONObject?,
        readSharedId: () -> String,
        invites: ShareInvites,
    ): String = try {
        read(json, Deps(version, readConfig, readBinding, readSharedId, invites)).toString()
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "读取对端当前学习历史失败。").toString()
    }

    /** 读取对端当前学习历史的一页；任何授权、配对、暂停或地址口令变化都会在发请求前拒绝。 */
    fun read(json: String, deps: Deps): JSONObject {
        val request = parse(json)
        val before = authorize(request, deps)
        val client = deps.client(before.address, before.passphrase, before.localId, before.binding, before.route)
        client.assertClockAligned()
        check(client.peerDeviceId == request.peerDeviceId) { "设备标识与对端不匹配，已拒绝连接。" }
        check(client.peerSupportsCardHistory) { "对端版本不支持按需获取当前学习历史。" }
        unchanged(request, before, deps)
        val page = client.fetchCardHistory(request.nodeId, request.category, request.offset)
        unchanged(request, before, deps)
        return page
    }
}
