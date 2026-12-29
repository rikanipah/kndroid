package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger

/**
 * 挂载库内容通道响应端：对齐桌面 `src/sync/auth-transport/server.ts` 与
 * `content-transport.ts`、`point-transport.ts` 的 `/sync/content/ids|read|asset|ack|delete|points|points/push` 请求契约。
 *
 * 外层已验签、核对活动共享、恢复代次与会话，本对象不读取、不校验请求中的 `session` 或 `share`；
 * `sender` 是已验证的共享路由设备标识，仅用于 `ack` 的接收方匹配与 `delete` 的转发。
 * 版本分页、读取、附件分片、回执与删除落地均调用已有 Rust `mobileContent*`，不在此实现业务规则。
 */
internal object MountedContentRoutes {
    private const val IDS_PATH = "/sync/content/ids"
    private const val READ_PATH = "/sync/content/read"
    private const val ASSET_PATH = "/sync/content/asset"
    private const val ACK_PATH = "/sync/content/ack"
    private const val DELETE_PATH = "/sync/content/delete"
    private const val POINTS_PATH = "/sync/content/points"
    private const val POINTS_PUSH_PATH = "/sync/content/points/push"
    private const val CARD_HISTORY_PATH = "/sync/content/card-history"

    private const val OP_LIST = "mobileContentList"
    private const val OP_READ = "mobileContentRead"
    private const val OP_ASSET_READ = "mobileContentAssetRead"
    private const val OP_ACK = "mobileContentAck"
    private const val OP_DELETE_RECEIVE = "mobileContentDeleteReceive"
    private const val OP_ENQUEUE = "mobileContentEnqueue"
    private const val OP_CAPTURE_DIRTY = "mobileContentCaptureDirty"
    private const val OP_POINTS_EXPORT = "mobileContentPointsExport"
    private const val OP_POINTS_RECEIVE = "mobileContentPointsReceive"
    private const val OP_CARD_HISTORY = "mobileCardHistory"

    private const val BATCH_SIZE = 200
    private const val CAPTURE_LIMIT = 200
    private const val MAX_SAFE_INTEGER = 9007199254740991L
    private const val MAX_CURSOR_ID = 200
    private const val ORIGIN_NAME_LIMIT = 80
    private val VERSION_ID = Regex("^[a-f0-9]{64}$")
    private val CURSOR_ID = Regex("^[A-Za-z0-9:._-]{1,$MAX_CURSOR_ID}$")
    private val POINT_CURSOR = Regex("^[A-Za-z0-9:._-]{1,128}$")
    private const val POINTS_LIMIT = 64
    private const val POINTS_EVENTS_LIMIT = 2048
    private const val POINTS_PAGE_BYTES = 1280 * 1024
    private const val CARD_ID_LIMIT = 200
    private const val CARD_HISTORY_LIMIT = 100

    fun handles(path: String): Boolean = when (path) {
        IDS_PATH, READ_PATH, ASSET_PATH, ACK_PATH, DELETE_PATH, POINTS_PATH, POINTS_PUSH_PATH, CARD_HISTORY_PATH -> true
        else -> false
    }

    fun respond(
        path: String,
        body: JSONObject,
        sender: String,
        storage: (String, JSONObject) -> Any,
    ): JSONObject = when (path) {
        IDS_PATH -> list(body, storage)
        READ_PATH -> read(body, storage)
        ASSET_PATH -> asset(body, storage)
        ACK_PATH -> ack(body, sender, storage)
        DELETE_PATH -> delete(body, storage)
        POINTS_PATH -> points(body, storage)
        POINTS_PUSH_PATH -> pointsPush(body, storage)
        CARD_HISTORY_PATH -> cardHistory(body, storage)
        else -> throw IllegalArgumentException("不支持的内容路由：$path")
    }

    /** 对齐桌面 `syncContentList` / `contentListRequest`：先入队未跟踪并循环捕获脏节点，再按序号或版本号分页。 */
    private fun list(body: JSONObject, storage: (String, JSONObject) -> Any): JSONObject {
        val since = body.opt("since")
        val request = if (since != null) {
            val value = safeInteger(since)?.takeIf { it in 0..MAX_SAFE_INTEGER }
                ?: throw IllegalArgumentException(PAGE_INVALID)
            JSONObject().put("since", value).put("limit", BATCH_SIZE)
        } else {
            val after = body.opt("after")
            if (after != null && after != JSONObject.NULL && (after !is String || !VERSION_ID.matches(after))) {
                throw IllegalArgumentException(PAGE_INVALID)
            }
            JSONObject().put("after", after ?: JSONObject.NULL).put("limit", BATCH_SIZE)
        }
        if (request.optLong("since", -1) == 0L || (since == null && request.isNull("after"))) {
            storage(OP_ENQUEUE, JSONObject())
        }
        var guard = 0
        while (true) {
            val capture = asObject(storage(OP_CAPTURE_DIRTY, JSONObject().put("summaryOnly", true).put("limit", CAPTURE_LIMIT)))
            val captured = safeInteger(capture.opt("captured")) ?: throw IllegalArgumentException(PAGE_INVALID)
            val hasMore = capture.opt("hasMore") as? Boolean ?: throw IllegalArgumentException(PAGE_INVALID)
            if (captured < 0 || captured > CAPTURE_LIMIT) throw IllegalArgumentException(PAGE_INVALID)
            if (!hasMore) break
            if (++guard > CAPTURE_GUARD) throw IllegalStateException(DIRTY_CAPTURE_LIMIT)
        }
        val page = asObject(storage(OP_LIST, request))
        if (since != null) {
            return JSONObject().put("entries", page.opt("entries") as? JSONArray ?: throw IllegalArgumentException(PAGE_INVALID))
                .put("more", page.opt("more") as? Boolean ?: throw IllegalArgumentException(PAGE_INVALID))
                .put("lastSeq", page.opt("lastSeq") ?: throw IllegalArgumentException(PAGE_INVALID))
                .put("indexId", page.opt("indexId") as? String ?: throw IllegalArgumentException(PAGE_INVALID))
        }
        return JSONObject()
            .put("ids", page.opt("ids") as? JSONArray ?: throw IllegalArgumentException(PAGE_INVALID))
            .put("nextAfter", if (page.has("nextAfter")) page.get("nextAfter") else throw IllegalArgumentException(PAGE_INVALID))
    }

    /** 对齐桌面 `readContentRequest` 的 `/sync/content/read`：按请求顺序返回版本，来源名按声明裁剪。 */
    private fun read(body: JSONObject, storage: (String, JSONObject) -> Any): JSONObject {
        val ids = body.opt("ids") as? JSONArray ?: throw IllegalArgumentException(BATCH_INVALID)
        if (ids.length() > BATCH_SIZE) throw IllegalArgumentException(BATCH_INVALID)
        val sent = ArrayList<String>(ids.length())
        for (i in 0 until ids.length()) {
            val id = ids.opt(i) as? String ?: throw IllegalArgumentException(BATCH_INVALID)
            if (!VERSION_ID.matches(id)) throw IllegalArgumentException(BATCH_INVALID)
            sent.add(id)
        }
        val raw = storage(OP_READ, JSONObject().put("ids", JSONArray(sent)))
        val versions = raw as? JSONArray ?: throw IllegalArgumentException(BATCH_INVALID)
        if (versions.length() > sent.size) throw IllegalArgumentException(BATCH_INVALID)
        val result = JSONArray()
        val includeOrigin = body.opt("includeOrigin") == true
        for (i in 0 until versions.length()) {
            val version = asObject(versions.opt(i))
            val normalized = normalizeOriginDeviceName(version.opt("originDeviceName"))
            val clean = if (includeOrigin) {
                if (normalized != null) {
                    JSONObject(version.toString()).put("originDeviceName", normalized)
                } else {
                    JSONObject(version.toString()).apply { remove("originDeviceName") }
                }
            } else {
                JSONObject(version.toString()).apply { remove("originDeviceName") }
            }
            result.put(clean)
        }
        return JSONObject().put("versions", result)
    }

    /** 对齐桌面 `syncContentAssetRead`：只透传合法版本号与非负安全整数偏移。 */
    private fun asset(body: JSONObject, storage: (String, JSONObject) -> Any): JSONObject {
        if (body.has("ids")) throw IllegalArgumentException(PAGE_INVALID)
        val id = body.opt("id") as? String ?: throw IllegalArgumentException(PAGE_INVALID)
        val offset = safeInteger(body.opt("offset"))?.takeIf { it >= 0 }
            ?: throw IllegalArgumentException(PAGE_INVALID)
        if (!VERSION_ID.matches(id)) throw IllegalArgumentException(PAGE_INVALID)
        val chunk = storage(OP_ASSET_READ, JSONObject().put("id", id).put("offset", offset))
        return JSONObject().put("chunk", chunk)
    }

    /** 对齐桌面 `/sync/content/ack`：仅接受已验签的共享路由设备标识，代次与序号由 Rust 核对。 */
    private fun ack(body: JSONObject, sender: String, storage: (String, JSONObject) -> Any): JSONObject {
        val deviceId = body.opt("deviceId") as? String ?: throw IllegalArgumentException(CURSOR_INVALID)
        val indexId = body.opt("indexId") as? String ?: throw IllegalArgumentException(CURSOR_INVALID)
        val seq = safeInteger(body.opt("seq"))?.takeIf { it >= 0 } ?: throw IllegalArgumentException(CURSOR_INVALID)
        if (deviceId != sender || !CURSOR_ID.matches(indexId)) throw IllegalArgumentException(CURSOR_INVALID)
        val ok = asObject(storage(OP_ACK, JSONObject().put("deviceId", deviceId).put("indexId", indexId).put("seq", seq)))
            .opt("ok") == true
        return JSONObject().put("ok", ok)
    }

    /** 对齐桌面 `readContentDeletion` / `deletionReply`：只透传删除白名单参数，不读取请求中的会话与凭据。 */
    private fun delete(body: JSONObject, storage: (String, JSONObject) -> Any): JSONObject {
        val deletion = body.opt("deletion")
        val restore = body.opt("restore")
        val historyDigest = body.opt("historyDigest")
        val protectedIds = body.opt("protectedIds")
        val args = JSONObject().put("deletion", deletion)
        if (restore != null && restore != JSONObject.NULL) args.put("restore", restore)
        if (historyDigest != null && historyDigest != JSONObject.NULL) args.put("historyDigest", historyDigest)
        if (protectedIds != null && protectedIds != JSONObject.NULL) {
            val list = protectedIds as? JSONArray ?: throw IllegalArgumentException(DELETE_INVALID)
            for (i in 0 until list.length()) {
                if (list.opt(i) !is String) throw IllegalArgumentException(DELETE_INVALID)
            }
            args.put("protectedIds", list)
        }
        val report = asObject(storage(OP_DELETE_RECEIVE, args))
        val receipt = asObject(report.opt("receipt"))
        val nodeId = receipt.opt("nodeId") as? String ?: throw IllegalArgumentException(DELETE_INVALID)
        val deletionId = receipt.opt("deletionId") as? String ?: throw IllegalArgumentException(DELETE_INVALID)
        val status = receipt.opt("status") as? String ?: throw IllegalArgumentException(DELETE_INVALID)
        if (status !in setOf("applied", "pending", "conflict")) throw IllegalArgumentException(DELETE_INVALID)
        val headId = when (val raw = receipt.opt("headId")) {
            JSONObject.NULL, null -> null
            is String -> raw
            else -> throw IllegalArgumentException(DELETE_INVALID)
        }
        val reply = JSONObject().put("nodeId", nodeId).put("deletionId", deletionId)
            .put("status", status)
        if (headId != null) reply.put("headId", headId)
        if (receipt.has("moved")) reply.put("moved", receipt.get("moved"))
        if (report.opt("historyDigest") is String) reply.put("historyDigest", report.optString("historyDigest"))
        val reason = report.opt("reason")
        if (body.opt("includeReason") == true && reason is String) reply.put("reason", reason)
        if (body.opt("checkEditMirror") == true && status == "conflict" && headId == null) {
            val mirror = report.opt("editMirrorId") as? String
            if (mirror != null && VERSION_ID.matches(mirror)) reply.put("editMirrorId", mirror)
        }
        return reply
    }

    /** 对齐桌面 `pointRequest` 的 `/sync/content/points`：`after` 为 null 或合法游标时按页导出，透传 `{items, next}`。 */
    private fun points(body: JSONObject, storage: (String, JSONObject) -> Any): JSONObject {
        val after = body.opt("after")
        if (after != JSONObject.NULL && (after !is String || !POINT_CURSOR.matches(after))) {
            throw IllegalArgumentException(POINTS_INVALID)
        }
        val page = asObject(storage(OP_POINTS_EXPORT, JSONObject().put("after", after).put("limit", POINTS_LIMIT)))
        return JSONObject()
            .put("items", page.opt("items") as? JSONArray ?: throw IllegalArgumentException(POINTS_INVALID))
            .put("next", if (page.has("next")) page.get("next") else throw IllegalArgumentException(POINTS_INVALID))
    }

    /** 对齐桌面 `pointPushPage` 的 `/sync/content/points/push`：校验非空递增游标与页字节上限后透传回执。 */
    private fun pointsPush(body: JSONObject, storage: (String, JSONObject) -> Any): JSONObject {
        val items = body.opt("items") as? JSONArray ?: throw IllegalArgumentException(POINTS_INVALID)
        if (items.length() !in 1..POINTS_LIMIT) throw IllegalArgumentException(POINTS_INVALID)
        var last: String? = null
        for (i in 0 until items.length()) {
            val item = items.opt(i) as? JSONObject ?: throw IllegalArgumentException(POINTS_INVALID)
            val id = item.opt("id") as? String ?: throw IllegalArgumentException(POINTS_INVALID)
            val events = item.opt("events") as? JSONArray ?: throw IllegalArgumentException(POINTS_INVALID)
            if (!POINT_CURSOR.matches(id) || (last != null && id <= last) ||
                events.length() !in 1..POINTS_EVENTS_LIMIT
            ) {
                throw IllegalArgumentException(POINTS_INVALID)
            }
            last = id
        }
        val payload = JSONObject().put("items", items)
        if (payload.toString().toByteArray(Charsets.UTF_8).size > POINTS_PAGE_BYTES) {
            throw IllegalArgumentException(POINTS_INVALID)
        }
        val receipt = asObject(storage(OP_POINTS_RECEIVE, payload))
        val reply = JSONObject()
        for (key in RECEIPT_KEYS) {
            if (!receipt.has(key)) throw IllegalArgumentException(POINTS_INVALID)
            reply.put(key, receipt.get(key))
        }
        return reply
    }

    /** 对齐桌面 `cardHistoryRequest` / `projectCardHistoryPage`：校验单卡编号、分类与非负偏移，只返回 `{history, total}`。 */
    private fun cardHistory(body: JSONObject, storage: (String, JSONObject) -> Any): JSONObject {
        val id = body.opt("id") as? String
        if (id == null || id.isEmpty() || id.length > CARD_ID_LIMIT) throw IllegalArgumentException(CARD_HISTORY_INVALID)
        val category = body.opt("category") as? String
        if (category != "review" && category != "todo") throw IllegalArgumentException(CARD_HISTORY_INVALID)
        val offset = safeInteger(body.opt("offset"))?.takeIf { it >= 0 }
            ?: throw IllegalArgumentException(CARD_HISTORY_INVALID)
        val rawLimit = body.opt("limit")
        val limit = if (rawLimit == null || rawLimit == JSONObject.NULL) {
            CARD_HISTORY_LIMIT
        } else {
            safeInteger(rawLimit)?.takeIf { it >= 0 } ?: throw IllegalArgumentException(CARD_HISTORY_INVALID)
        }
        val page = asObject(
            storage(
                OP_CARD_HISTORY,
                JSONObject().put("id", id).put("category", category).put("offset", offset).put("limit", limit),
            ),
        )
        val history = page.opt("history") as? JSONArray ?: throw IllegalArgumentException(CARD_HISTORY_INVALID)
        val total = safeInteger(page.opt("total"))?.takeIf { it >= 0 }
            ?: throw IllegalArgumentException(CARD_HISTORY_INVALID)
        return JSONObject().put("history", history).put("total", total)
    }

    /** 对齐桌面 `withOriginDeviceName`：来源设备名只保留规范化显示名，缺失或无效时保持未知。 */
    private fun normalizeOriginDeviceName(value: Any?): String? {
        if (value !is String) return null
        val cleaned = buildString {
            for (ch in value) if (ch.code > 0x1f && ch.code != 0x7f) append(ch)
        }
        val name = jsTrim(cleaned).take(ORIGIN_NAME_LIMIT)
        return name.takeIf { it.isNotEmpty() && !it.contains('/') && !it.contains('\\') }
    }

    private fun jsTrim(text: String): String {
        var start = 0
        var end = text.length
        while (start < end && isJsWhitespace(text[start])) start++
        while (end > start && isJsWhitespace(text[end - 1])) end--
        return text.substring(start, end)
    }

    private fun isJsWhitespace(ch: Char): Boolean = when (ch.code) {
        0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20, 0xA0, 0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000, 0xFEFF -> true
        else -> ch.code in 0x2000..0x200A
    }

    private fun asObject(value: Any?): JSONObject =
        value as? JSONObject ?: throw IllegalArgumentException(INVALID)

    /** 与 JS `Number.isSafeInteger` 同口径，不把布尔或字符串数字当成安全整数。 */
    private fun safeInteger(value: Any?): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value.takeIf { it in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER }
        is Short -> value.toLong()
        is Byte -> value.toLong()
        is Double -> if (value.isFinite() && value == Math.floor(value) && Math.abs(value) < (MAX_SAFE_INTEGER + 1.0)) {
            value.toLong()
        } else null
        is Float -> safeInteger(value.toDouble())
        is BigInteger -> value.toLong().takeIf { value.bitLength() <= 53 && it != -9007199254740992L }
        is BigDecimal -> if (value.stripTrailingZeros().scale() <= 0) {
            val integer = value.toBigIntegerExact()
            integer.toLong().takeIf { integer.bitLength() <= 53 && it != -9007199254740992L }
        } else null
        else -> null
    }

    private const val CAPTURE_GUARD = 10000
    private const val INVALID = "同步数据无效。"
    private const val PAGE_INVALID = "卡片版本分页参数无效。"
    private const val BATCH_INVALID = "卡片版本编号批次无效。"
    private const val CURSOR_INVALID = "卡片版本游标参数无效。"
    private const val DELETE_INVALID = "收到无效的卡片版本。"
    private const val DIRTY_CAPTURE_LIMIT = "脏节点捕获超出上限。"
    private const val POINTS_INVALID = "阅读点数据或版本无效，已保留原值。"
    private const val CARD_HISTORY_INVALID = "卡片历史数据无效。"
    private val RECEIPT_KEYS = listOf("applied", "deferred", "conflicts", "changedIds")
}
