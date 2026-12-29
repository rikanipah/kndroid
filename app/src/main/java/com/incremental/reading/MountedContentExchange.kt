package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** 挂载库内容版本/附件拉取：对齐桌面 content-transport，只做协议编排与形状校验，业务经共享 Rust。 */
internal class MountedContentExchange(
    private val post: (String, JSONObject) -> JSONObject,
    private val storage: (String, JSONObject) -> Any,
    private val gapSink: ((ContentGapFields) -> Unit)? = null,
) {
    /** 真实内容版本对象 id 证据；缺字段时保持 null，不伪造零。 */
    data class ContentGapFields(val peerIndexId: String? = null, val peerIds: List<String>? = null,
        val receivedIds: List<String>? = null, val appliedIds: List<String>? = null)
    data class Summary(
        val received: Int = 0,
        val applied: Int = 0,
        val merged: Int = 0,
        val conflicts: Int = 0,
        val structureConflicts: Int = 0,
        val pending: Int = 0,
        val attachments: Int = 0,
        val pointsPushed: Int = 0,
        val pointsApplied: Int = 0,
        val pointsDeferred: Int = 0,
        val pointsConflicts: Int = 0,
    )

    private data class PointTotals(val applied: Int, val deferred: Int, val conflicts: Int)

    private data class ApplyReport(
        val applied: Int,
        val merged: Int,
        val conflicts: Int,
        val structureConflicts: Int,
        val pending: Int,
        val missingAssets: List<String>,
    )

    private data class Accepted(val nextOffset: Long, val done: Boolean)

    /**
     * 拉取并应用对端内容版本。
     *
     * @param supportsAssets 对端是否声明 `contentAssets === 1`（仅此时下载缺失附件）。
     * @param seqDeviceId 对端声明 `contentSeq === 1` 时的对端设备标识；为空时走版本号游标分页。
     * @param acknowledgeAsDeviceId 对端声明 `contentAck === 1` 时回传回执使用的本机设备标识。
     * @param supportsReadingPoints 对端声明 `readingPoints === 1` 时交换阅读点。
     */
    fun pull(
        supportsAssets: Boolean,
        seqDeviceId: String?,
        acknowledgeAsDeviceId: String?,
        supportsReadingPoints: Boolean = false,
    ): Summary {
        val peerIds = ArrayList<String>()
        val receivedIds = ArrayList<String>()
        var indexId = ""
        var since = 0L
        var received = 0
        if (!seqDeviceId.isNullOrEmpty()) {
            val probe = post(IDS_PATH, JSONObject().put("since", MAX_SAFE_INTEGER))
            indexId = probe.opt("indexId") as? String ?: ""
            if (indexId.isNotEmpty()) {
                val stored = storage(OP_PEER_SEQ, JSONObject().put("deviceId", seqDeviceId).put("indexId", indexId))
                since = MountedSyncTransport.safeInteger(stored)?.takeIf { it >= 0 }
                    ?: throw IllegalStateException(INVALID)
            }
        }
        if (indexId.isNotEmpty()) {
            while (true) {
                val page = post(IDS_PATH, JSONObject().put("since", since))
                if (page.opt("indexId") != indexId) throw IllegalStateException(INDEX_REBUILT)
                val rawEntries = page.opt("entries") as? JSONArray ?: throw IllegalStateException(PAGE_INVALID)
                if (rawEntries.length() > CONTENT_BATCH_SIZE) throw IllegalStateException(PAGE_INVALID)
                val ids = ArrayList<String>(rawEntries.length())
                var previous = since
                for (i in 0 until rawEntries.length()) {
                    val entry = rawEntries.opt(i) as? JSONObject ?: throw IllegalStateException(PAGE_INVALID)
                    val id = entry.opt("id") as? String ?: throw IllegalStateException(PAGE_INVALID)
                    val seq = MountedSyncTransport.safeInteger(entry.opt("seq"))
                        ?: throw IllegalStateException(PAGE_INVALID)
                    if (!isVersionId(id) || seq <= previous) throw IllegalStateException(PAGE_INVALID)
                    previous = seq
                    ids.add(id)
                    peerIds.add(id)
                }
                val more = page.opt("more") as? Boolean ?: throw IllegalStateException(PAGE_INVALID)
                if (ids.isEmpty() && more) throw IllegalStateException(PAGE_INVALID)
                val lastSeq = MountedSyncTransport.safeInteger(page.opt("lastSeq"))
                    ?: throw IllegalStateException(PAGE_INVALID)
                if (lastSeq != (if (ids.isEmpty()) since else previous)) throw IllegalStateException(PAGE_INVALID)
                if (ids.isEmpty()) break
                received += pullVersions(ids, receivedIds)
                since = previous
                storage(
                    OP_PEER_SEQ_SAVE,
                    JSONObject().put("deviceId", seqDeviceId).put("indexId", indexId).put("seq", since),
                )
                if (!more) break
            }
        } else {
            var after: String? = null
            do {
                val page = post(IDS_PATH, JSONObject().put("after", after ?: JSONObject.NULL))
                val rawIds = page.opt("ids") as? JSONArray ?: throw IllegalStateException(PAGE_INVALID)
                if (rawIds.length() > CONTENT_BATCH_SIZE) throw IllegalStateException(PAGE_INVALID)
                val ids = ArrayList<String>(rawIds.length())
                var previous = after ?: ""
                for (i in 0 until rawIds.length()) {
                    val id = rawIds.opt(i) as? String ?: throw IllegalStateException(PAGE_INVALID)
                    if (!isVersionId(id) || id <= previous) throw IllegalStateException(PAGE_INVALID)
                    previous = id
                    ids.add(id)
                    peerIds.add(id)
                }
                if (!page.has("nextAfter")) throw IllegalStateException(PAGE_INVALID)
                val rawNext = page.get("nextAfter")
                val nextAfter: String? = when {
                    rawNext == JSONObject.NULL -> null
                    rawNext is String -> rawNext
                    else -> throw IllegalStateException(PAGE_INVALID)
                }
                if (nextAfter != null && (ids.isEmpty() || nextAfter != ids.last())) {
                    throw IllegalStateException(PAGE_INVALID)
                }
                received += pullVersions(ids, receivedIds)
                after = nextAfter
            } while (after != null)
        }
        var report = readReport(storage(OP_APPLY_PENDING, JSONObject()))
        var applied = report.applied
        var merged = report.merged
        var attachments = 0
        val attempted = HashSet<String>()
        while (supportsAssets) {
            val needed = report.missingAssets.filter { attempted.add(it) }
            if (needed.isEmpty()) break
            var downloaded = 0
            for (id in needed) {
                if (pullAsset(id)) downloaded++
            }
            if (downloaded == 0) break
            attachments += downloaded
            report = readReport(storage(OP_APPLY_PENDING, JSONObject()))
            applied += report.applied
            merged += report.merged
        }
        var points = PointTotals(0, 0, 0)
        var pointsPushed = 0
        if (supportsReadingPoints) {
            pointsPushed = pushPoints()
            points = pullPoints()
            // 对齐桌面 syncReadingPoints：阅读点暂缓且内容仍有待处理/冲突时，再应用一次待处理内容。
            if (points.deferred > 0 && (report.pending > 0 || report.conflicts > 0)) {
                val retry = readReport(storage(OP_APPLY_PENDING, JSONObject()))
                applied += retry.applied
                merged += retry.merged
                report = retry
            }
        }
        // 对齐桌面 content-transport：仅内容冲突阻止回执，待处理或结构冲突不永久阻塞水位确认。
        if (indexId.isNotEmpty() && !acknowledgeAsDeviceId.isNullOrEmpty() && report.conflicts == 0) {
            val receipt = post(
                ACK_PATH,
                JSONObject().put("deviceId", acknowledgeAsDeviceId).put("indexId", indexId).put("seq", since),
            )
            if (receipt.opt("ok") != true) throw IllegalStateException(ACK_REJECTED)
        }
        if (gapSink != null && indexId.isNotEmpty()) runCatching {
            gapSink(ContentGapFields(indexId, peerIds, receivedIds,
                if (report.conflicts == 0 && report.pending == 0 && report.structureConflicts == 0) receivedIds else emptyList()))
        }
        return Summary(
            received, applied, merged, report.conflicts,
            report.structureConflicts, report.pending, attachments,
            pointsPushed, points.applied, points.deferred, points.conflicts,
        )
    }

    /** 对齐桌面 `pointPushPage`：本机导出分页后经 `POST /sync/content/points/push` 推送并核对回执。 */
    private fun pushPoints(): Int {
        var after: String? = null
        var accepted = 0
        do {
            val args = JSONObject().put("after", after ?: JSONObject.NULL).put("limit", POINTS_BATCH_SIZE)
            val page = storage(OP_POINTS_EXPORT, args) as? JSONObject ?: throw IllegalStateException(POINTS_INVALID)
            val rawItems = page.opt("items") as? JSONArray ?: throw IllegalStateException(POINTS_INVALID)
            if (rawItems.length() > POINTS_BATCH_SIZE) throw IllegalStateException(POINTS_INVALID)
            val items = JSONArray()
            val ids = ArrayList<String>(rawItems.length())
            var previous = after
            for (i in 0 until rawItems.length()) {
                val item = rawItems.opt(i) as? JSONObject ?: throw IllegalStateException(POINTS_INVALID)
                val id = item.opt("id") as? String ?: throw IllegalStateException(POINTS_INVALID)
                val events = item.opt("events") as? JSONArray ?: throw IllegalStateException(POINTS_INVALID)
                if (!isPointCursor(id) || (previous != null && id <= previous) ||
                    events.length() > POINTS_EVENTS_LIMIT
                ) throw IllegalStateException(POINTS_INVALID)
                previous = id
                if (events.length() > 0) {
                    items.put(item)
                    ids.add(id)
                }
            }
            val next = pointNext(page, rawItems.length(), previous)
            if (items.length() > 0) {
                val body = JSONObject().put("items", items)
                if (byteSize(body) > POINTS_PAGE_BYTES) throw IllegalStateException(POINTS_INVALID)
                accepted += readPointReceipt(post(POINTS_PUSH_PATH, body), ids).applied
            }
            after = next
        } while (after != null)
        return accepted
    }

    /** 对齐桌面 `pullReadingPoints`：逐页校验、接收并累计本机回执，任一步无效即抛错。 */
    private fun pullPoints(): PointTotals {
        var after: String? = null
        var applied = 0
        var deferred = 0
        var conflicts = 0
        do {
            val page = post(POINTS_PATH, JSONObject().put("after", after ?: JSONObject.NULL))
            if (byteSize(page) > POINTS_PAGE_BYTES) throw IllegalStateException(POINTS_INVALID)
            val items = page.opt("items") as? JSONArray ?: throw IllegalStateException(POINTS_INVALID)
            if (items.length() > POINTS_BATCH_SIZE) throw IllegalStateException(POINTS_INVALID)
            var previous = after
            val ids = ArrayList<String>(items.length())
            val deliverable = JSONArray() // 桌面允许空事件卡，Rust 落库要求每张卡至少 1 条事件
            for (i in 0 until items.length()) {
                val item = items.opt(i) as? JSONObject ?: throw IllegalStateException(POINTS_INVALID)
                val id = item.opt("id") as? String ?: throw IllegalStateException(POINTS_INVALID)
                val events = item.opt("events") as? JSONArray ?: throw IllegalStateException(POINTS_INVALID)
                if (!isPointCursor(id) || events.length() > POINTS_EVENTS_LIMIT) throw IllegalStateException(POINTS_INVALID)
                if (previous != null && id <= previous) throw IllegalStateException(POINTS_INVALID)
                previous = id
                if (events.length() > 0) {
                    deliverable.put(item)
                    ids.add(id)
                }
            }
            val next = pointNext(page, items.length(), previous)
            if (deliverable.length() > 0) {
                val receipt = readPointReceipt(storage(OP_POINTS_RECEIVE, JSONObject().put("items", deliverable)), ids)
                applied += receipt.applied
                deferred += receipt.deferred
                conflicts += receipt.conflicts
            }
            after = next
        } while (after != null)
        return PointTotals(applied, deferred, conflicts)
    }

    /** 对齐桌面分页游标校验：`next` 必填，非空时须等于本页最后一个卡号且本页非空。 */
    private fun pointNext(page: JSONObject, count: Int, previous: String?): String? {
        if (!page.has("next")) throw IllegalStateException(POINTS_INVALID)
        return when (val raw = page.get("next")) {
            JSONObject.NULL -> null
            is String -> if (count > 0 && raw == previous) raw else throw IllegalStateException(POINTS_INVALID)
            else -> throw IllegalStateException(POINTS_INVALID)
        }
    }

    /** 校验回执：计数非负，变更卡号是实际所发卡号的子集且与写入数一致。 */
    private fun readPointReceipt(value: Any?, sentIds: List<String>): PointTotals {
        val receipt = value as? JSONObject ?: throw IllegalStateException(POINTS_INVALID)
        val applied = pointCount(receipt, "applied")
        val deferred = pointCount(receipt, "deferred")
        val conflicts = pointCount(receipt, "conflicts")
        val changed = receipt.opt("changedIds") as? JSONArray ?: throw IllegalStateException(POINTS_INVALID)
        val remaining = sentIds.toMutableSet()
        for (i in 0 until changed.length()) {
            val id = changed.opt(i) as? String ?: throw IllegalStateException(POINTS_INVALID)
            if (!remaining.remove(id)) throw IllegalStateException(POINTS_INVALID)
        }
        if ((applied == 0) != (changed.length() == 0) || changed.length() > applied) throw IllegalStateException(POINTS_INVALID)
        return PointTotals(applied, deferred, conflicts)
    }

    private fun pointCount(receipt: JSONObject, key: String): Int =
        MountedSyncTransport.safeInteger(receipt.opt(key))?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
            ?: throw IllegalStateException(POINTS_INVALID)

    private fun byteSize(value: Any): Int = value.toString().toByteArray(Charsets.UTF_8).size

    private fun isPointCursor(value: String): Boolean = POINT_CURSOR.matches(value)

    private fun pullVersions(ids: List<String>, receivedIds: MutableList<String>): Int {
        if (ids.isEmpty()) return 0
        val rawMissing = storage(OP_MISSING, JSONObject().put("ids", JSONArray(ids))) as? JSONArray
            ?: throw IllegalStateException(INVALID)
        val missing = ArrayList<String>(rawMissing.length())
        for (i in 0 until rawMissing.length()) {
            missing.add(rawMissing.opt(i) as? String ?: throw IllegalStateException(INVALID))
        }
        if (missing.isEmpty()) return 0
        val response = post(
            READ_PATH,
            JSONObject().put("ids", JSONArray(missing)).put("includeOrigin", true),
        )
        val rawVersions = response.opt("versions") as? JSONArray ?: throw IllegalStateException(VERSIONS_MISSING)
        if (rawVersions.length() != missing.size) throw IllegalStateException(VERSIONS_MISSING)
        val versions = JSONArray()
        for (i in missing.indices) {
            val version = rawVersions.opt(i) as? JSONObject ?: throw IllegalStateException(VERSIONS_MISSING)
            if (version.opt("id") != missing[i]) throw IllegalStateException(VERSIONS_MISSING)
            versions.put(withOriginDeviceName(version))
        }
        storage(OP_RECEIVE, JSONObject().put("versions", versions))
        for (id in missing) receivedIds.add(id)
        return missing.size
    }

    private fun readReport(value: Any?): ApplyReport {
        val report = value as? JSONObject ?: throw IllegalStateException(INVALID)
        val rawMissing = report.opt("missingAssets") as? JSONArray ?: throw IllegalStateException(INVALID)
        val missing = ArrayList<String>(rawMissing.length())
        for (i in 0 until rawMissing.length()) {
            missing.add(rawMissing.opt(i) as? String ?: throw IllegalStateException(INVALID))
        }
        return ApplyReport(
            count(report, "applied"),
            count(report, "merged"),
            detailCount(report, "conflicts"),
            detailCount(report, "structureConflicts"),
            detailCount(report, "pending"),
            missing,
        )
    }

    // Rust 返回每张卡的冲突/待决明细，不是阅读点回执中的数字计数。
    private fun detailCount(report: JSONObject, key: String): Int =
        report.optJSONArray(key)?.length() ?: throw IllegalStateException(INVALID)

    private fun count(report: JSONObject, key: String): Int =
        MountedSyncTransport.safeInteger(report.opt(key))?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
            ?: throw IllegalStateException(INVALID)

    private fun pullAsset(id: String): Boolean {
        var offset = 0L
        try {
            val resumed = storage(OP_ASSET_RESUME, JSONObject().put("id", id))
            offset = MountedSyncTransport.safeInteger((resumed as? JSONObject)?.opt("offset"))
                ?.takeIf { it >= 0 } ?: 0L
        } catch (_: Exception) {
            offset = 0L
        }
        val pool = Executors.newFixedThreadPool(ASSET_PARALLEL_CHUNKS) { runnable ->
            Thread(runnable, "kn-content-asset").apply { isDaemon = true }
        }
        try {
            val first = post(ASSET_PATH, JSONObject().put("id", id).put("offset", offset))
            if (!first.has("chunk") || first.isNull("chunk")) return false
            val firstChunk = chunk(first.opt("chunk"))
            val size = MountedSyncTransport.safeInteger(firstChunk.opt("size"))?.takeIf { it >= 0 }
                ?: throw IllegalStateException(INVALID)
            val accepted = receiveChunk(id, firstChunk)
            if (accepted.done) return true
            val offsets = ArrayList<Long>()
            var at = accepted.nextOffset
            while (at < size) {
                offsets.add(at)
                at += ASSET_CHUNK
            }
            val inflight = HashMap<Long, Future<JSONObject?>>()
            var next = 0
            fun prefetch() {
                while (inflight.size < ASSET_PARALLEL_CHUNKS && next < offsets.size) {
                    val position = offsets[next++]
                    inflight[position] = pool.submit(Callable<JSONObject?> {
                        val response = post(ASSET_PATH, JSONObject().put("id", id).put("offset", position))
                        if (!response.has("chunk") || response.isNull("chunk")) null else chunk(response.opt("chunk"))
                    })
                }
            }
            for (position in offsets) {
                prefetch()
                val future = inflight.remove(position) ?: throw IllegalStateException(INVALID)
                val nextChunk = try {
                    future.get()
                } catch (error: ExecutionException) {
                    val cause = error.cause
                    if (cause is RuntimeException) throw cause
                    throw IllegalStateException(cause?.message ?: INVALID, cause)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IllegalStateException(INVALID, error)
                }
                if (nextChunk == null) return false
                if (receiveChunk(id, nextChunk).done) return true
            }
            return false
        } finally {
            pool.shutdownNow()
            storage(OP_ASSET_ABORT, JSONObject().put("id", id))
        }
    }

    private fun chunk(value: Any?): JSONObject {
        val chunk = value as? JSONObject ?: throw IllegalStateException(INVALID)
        val filename = chunk.opt("filename")
        val mime = chunk.opt("mime")
        val data = chunk.opt("data")
        val size = MountedSyncTransport.safeInteger(chunk.opt("size"))?.takeIf { it >= 0 }
        val offset = MountedSyncTransport.safeInteger(chunk.opt("offset"))?.takeIf { it >= 0 }
        if (filename !is String || mime !is String || data !is String || size == null || offset == null) {
            throw IllegalStateException(INVALID)
        }
        return chunk
    }

    private fun receiveChunk(id: String, chunk: JSONObject): Accepted {
        val result = storage(OP_ASSET_RECEIVE, JSONObject().put("id", id).put("chunk", chunk)) as? JSONObject
            ?: throw IllegalStateException(INVALID)
        val nextOffset = MountedSyncTransport.safeInteger(result.opt("nextOffset"))?.takeIf { it >= 0 }
            ?: throw IllegalStateException(INVALID)
        val done = result.opt("done") as? Boolean ?: throw IllegalStateException(INVALID)
        return Accepted(nextOffset, done)
    }

    /** 对齐桌面 `withOriginDeviceName`：来源名只保留规范化显示名，缺失或无效时保持未知。 */
    private fun withOriginDeviceName(version: JSONObject): JSONObject {
        val raw = version.opt("originDeviceName")
        val normalized = normalizeOriginDeviceName(raw)
        if (normalized != null) {
            if (raw == normalized) return version
            return JSONObject(version.toString()).put("originDeviceName", normalized)
        }
        if (!version.has("originDeviceName")) return version
        return JSONObject(version.toString()).apply { remove("originDeviceName") }
    }

    private fun normalizeOriginDeviceName(value: Any?): String? {
        if (value !is String) return null
        val cleaned = buildString {
            for (ch in value) if (ch.code > 0x1f && ch.code != 0x7f) append(ch)
        }
        val name = jsTrim(cleaned).take(ORIGIN_NAME_LIMIT)
        if (name.isEmpty() || name.contains('/') || name.contains('\\')) return null
        return name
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

    companion object {
        const val CONTENT_BATCH_SIZE = 200
        const val ASSET_PARALLEL_CHUNKS = 3
        const val ASSET_CHUNK = 256L * 1024L
        private const val IDS_PATH = "/sync/content/ids"
        private const val READ_PATH = "/sync/content/read"
        private const val ASSET_PATH = "/sync/content/asset"
        private const val ACK_PATH = "/sync/content/ack"
        private const val POINTS_PATH = "/sync/content/points"
        private const val POINTS_PUSH_PATH = "/sync/content/points/push"
        private const val OP_MISSING = "mobileContentMissing"
        private const val OP_RECEIVE = "mobileContentReceive"
        private const val OP_PEER_SEQ = "mobileContentPeerSeq"
        private const val OP_PEER_SEQ_SAVE = "mobileContentPeerSeqSave"
        private const val OP_APPLY_PENDING = "mobileContentApplyPending"
        private const val OP_ASSET_RESUME = "mobileContentAssetResume"
        private const val OP_ASSET_RECEIVE = "mobileContentAssetReceive"
        private const val OP_ASSET_ABORT = "mobileContentAssetAbort"
        private const val OP_POINTS_EXPORT = "mobileContentPointsExport"
        private const val OP_POINTS_RECEIVE = "mobileContentPointsReceive"
        const val POINTS_BATCH_SIZE = 64
        const val POINTS_PAGE_BYTES = 1280 * 1024
        private const val POINTS_EVENTS_LIMIT = 2048
        private const val ORIGIN_NAME_LIMIT = 80
        private const val MAX_SAFE_INTEGER = 9007199254740991L
        private const val INVALID = "同步数据无效。"
        private const val PAGE_INVALID = "对端返回的卡片版本分页无效。"
        private const val INDEX_REBUILT = "对端的卡片版本索引已重建，请再同步一次。"
        private const val VERSIONS_MISSING = "对端未返回所请求的卡片版本。"
        private const val ACK_REJECTED = "内容版本接收回执未被接受。"
        private const val POINTS_INVALID = "阅读点数据或版本无效，已保留原值。"
        private val VERSION_ID = Regex("^[a-f0-9]{64}$")
        private val POINT_CURSOR = Regex("^[A-Za-z0-9:._-]{1,128}$")

        fun isVersionId(value: String): Boolean = VERSION_ID.matches(value)
    }
}
