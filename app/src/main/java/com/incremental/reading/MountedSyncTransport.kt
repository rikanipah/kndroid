package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger

/**
 * 挂载库普通同步事件回合适配器。
 *
 * 对齐桌面 `src/sync/runtime/event-transfer.ts` 的 `streamSync` / `pushEvents`，并调用共享 Rust
 * `mobileSyncIndex` / `mobileSyncExportOps` / `mobileSyncApplyPage` / `mobileSyncCursor` 四个入口；
 * 对端声明 `settingsSync === 1` 时，再按桌面 `src/sync/runtime/deck-settings.ts` 的全局设置顺序调用
 * `mobileSettingsSyncExport` / `mobileSettingsSyncReceive` 交换设置。单轮 [round] 顺序固定：
 * 1. 身份与配对预检（[verifyPeer]，须执行 `SyncClient.assertClockAligned()` 等已配对设备核对）；
 * 2. 读取本机事件索引（`mobileSyncIndex`）；
 * 3. `POST /sync/ping` 并核对期望设备、恢复代次、版本、优先度刻度、能力与时钟（[SyncProtocol.checkPeer]）；
 * 4. 内容拉取（仅 ping 同时声明 `contentVersions === 1` 且 `contentAnchorRanges === 1`，在归零收据之前）：
 *    经 [MountedContentExchange] 对齐桌面 `pullContentVersions` / `pullAsset`，按需走序号增量或版本号游标分页、
 *    下载缺失附件并回传接收回执；对端声明 `readingPoints === 1` 时再在版本拉取与应用之后、接收回执之前交换阅读点；失败中止本轮。
 * 5. 归零收据 markers 交换（仅对端声明 `clearHistory === 1`，对齐桌面在事件流之前）：分页快照本机/对端 →
 *    按批经 `mobileClearMarkersApply` 与 `POST /sync/clear-history` 互相补齐；失败时停止本轮，避免跳过归零凭据继续推进事件游标。
 * 6. 从本机记录的对端游标起拉取 `/sync/ops/stream`，经 `mobileSyncApplyPage` 同事务应用安全页并提交游标；
 * 7. 从对端回报的游标起经 `mobileSyncExportOps` 导出本机事件，分批 `POST /sync/push` 并校验回执；
 * 8. 归零收据 decisions 交换（仅对端声明 `clearHistory === 1`，对齐桌面在事件流之后、设置之前）：
 *    经 `mobileClearDecisionsCollect` / `mobileClearDecisionsApply` 与 `POST /sync/clear-history` 交换，失败同上。
 * 9. 设置交换（仅对端声明 `settingsSync === 1`）：本机导出 → `POST /sync/settings` → 本机接收；与桌面一致，
 *    设置交换失败只放弃设置部分，不回滚也不中止已完成的事件回合，并保留原 ops 行为与失败处理。
 * 10. 牌组设置交换（仅对端同时声明 `deckSettings === 1`，在全局设置之后，对齐桌面 `exchangeDeckSettings`）：
 *    本机导出（`mobileDeckSyncExport`）→ 按 24KiB/256 条分批 `pushOnly` 推送 → 拉取空 snapshots 的
 *    `POST /sync/settings` → 按同上限分批 `mobileDeckSyncReceive`；任一步失败只放弃牌组部分并回退牌组摘要，
 *    保留已完成的全局设置摘要。
 * 11. 普通排程裁决（仅 ping 同时声明 `scheduleChoices === 2` 且 `studyChanges === 1`）：对齐桌面
 *    `src/sync/runtime/peer-protocol.ts` 第 358 段，先读双方快照再互推、校验整数回执；失败中止本轮。
 *
 * 无 `scheduleChoices === 2` 或无 `studyChanges === 1` 的对端不调用普通排程裁决，避免把无能力/旧口径对端
 * 当成已声明 `scheduleChoices=2,studyChanges=1` 而误推裁决。
 * 仅做协议编排与回执校验，不实现业务规则；由 `MountedSyncHost` / `MountedSyncRunner` 接入 `syncRun`、配对与真实网络，不处理旧库。
 * 任何尚未支持或未安全持久化的事件（应用回执 `skipped`/`deferred` 非零，或事件既未应用也未记为冲突）
 * 都会中止本轮并保留原游标；事件流 `reset` 或 `indexId` 变化、`nextSeq` 回退或非整数、有事件却无游标进展、
 * 空转 `more` 一律明确抛错，不写游标、不推送，也不当作完成。
 *
 * @param post 已鉴权 POST：`{ path, body -> client.post(path, body) }`（[SyncClient.post] 会自行补版本、
 *   刻度、设备标识、共享路线与签名），或注入的已鉴权替身。
 * @param storage 受会话保护的存储回调：`{ op, args -> data }`，由宿主核对当前挂载库会话（切换、关闭或非挂载库时抛错）
 *   后调用对应 Rust 入口并返回 `data`（全局设置使用 complete 整套对象，牌组设置使用数组）。
 * @param identity 本机设备标识、版本与优先度刻度，以及可选的期望对端与恢复代次。
 * @param verifyPeer 身份/配对预检，必须真正核对已配对设备；适配器在其后仍会复核 ping 回执。
 */
internal class MountedSyncTransport(
    post: (path: String, body: JSONObject) -> JSONObject,
    private val storage: (op: String, args: JSONObject) -> Any,
    private val identity: Identity,
    private val verifyPeer: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val gapSink: ((MountedContentExchange.ContentGapFields) -> Unit)? = null,
) {
    // 所有数据请求（含附件、事件、设置与回执）共享同一会话的恢复代次。
    private val post: (String, JSONObject) -> JSONObject = { path, data ->
        post(path, data.put("restoreGeneration", identity.restoreGeneration))
    }

    /** 与 `SyncClient` 构造参数同源的声明；[peer] 仅用于回溯保护错误上报。 */
    data class Identity(
        val deviceId: String,
        val version: String,
        val scale: String = SyncProtocol.ASCENDING,
        val peer: String = "",
        val deviceName: String = "",
        val expectedPeerId: String? = null,
        val restoreGeneration: String? = null,
    )

    data class Outcome(
        val peerDeviceId: String,
        val pulled: Int,
        val pushed: Int,
        val settingsPulled: Int = 0,
        val settingsPushed: Int = 0,
        val settingsConflicts: Int = 0,
        val deckSettingsPulled: Int = 0,
        val deckSettingsPushed: Int = 0,
        val deckSettingsConflicts: Int = 0,
        val clearMarkersPulled: Int = 0,
        val clearMarkersPushed: Int = 0,
        val clearDecisionsPulled: Int = 0,
        val clearDecisionsPushed: Int = 0,
        val replayConflicts: Int = 0,
        val decisionsApplied: Int = 0,
        val treeApplied: Int = 0,
        val contentReceived: Int = 0,
        val contentApplied: Int = 0,
        val contentMerged: Int = 0,
        val contentConflicts: Int = 0,
        val contentStructureConflicts: Int = 0,
        val contentPending: Int = 0,
        val contentAttachments: Int = 0,
        val pointsPushed: Int = 0,
        val pointsApplied: Int = 0,
        val pointsDeferred: Int = 0,
        val pointsConflicts: Int = 0,
    )

    init {
        require(identity.deviceId.isNotBlank() && identity.version.isNotBlank() && identity.scale == SyncProtocol.ASCENDING) {
            "缺少设备标识、版本或优先度声明。"
        }
    }

    private data class Peer(
        val device: String,
        val index: String,
        val seq: Long,
        val cursor: Long,
        val study: Boolean,
        val scheduleChoices: Boolean,
        val settingsSync: Boolean,
        val settingsWhole: Boolean,
        val deckSettings: Boolean,
        val clearHistory: Boolean,
        val tree: Boolean,
        val contentVersions: Boolean,
        val contentAnchorRanges: Boolean,
        val contentAssets: Boolean,
        val contentSeq: Boolean,
        val contentAck: Boolean,
        val readingPoints: Boolean,
    )

    private data class SettingsSummary(
        val pulled: Int = 0,
        val pushed: Int = 0,
        val conflicts: Int = 0,
        val deckPulled: Int = 0,
        val deckPushed: Int = 0,
        val deckConflicts: Int = 0,
    )

    /** 执行一轮完整事件回合；可重复调用，续传位置由本机保存的对端游标决定。 */
    fun round(limit: Int = PAGE_LIMIT): Outcome {
        require(limit in 1..MAX_LIMIT) { "同步分页上限无效。" }
        verifyPeer()
        val index = storageObject(OP_INDEX, JSONObject())
        val ownIndex = index.optString("indexId", "").trim()
        val ownMaxSeq = safeInteger(index.opt("maxSeq"))
        if (ownIndex.isEmpty() || ownMaxSeq == null || ownMaxSeq < 0) throw IllegalStateException("本机同步事件索引无效。")
        val peer = ping(ownIndex)
        val content = if (peer.contentVersions && peer.contentAnchorRanges) {
            MountedContentExchange(post, storage, gapSink).pull(
                supportsAssets = peer.contentAssets,
                seqDeviceId = if (peer.contentSeq) peer.device.ifEmpty { null } else null,
                acknowledgeAsDeviceId = if (peer.contentAck) identity.deviceId else null,
                supportsReadingPoints = peer.readingPoints,
            )
        } else MountedContentExchange.Summary()
        val history = MountedSyncHistory(post, storage)
        val markers = if (peer.clearHistory) history.exchange(MountedSyncHistory.MARKERS) else MountedSyncHistory.Summary()
        // 先重放当前库已具备依赖的历史事件，不依赖原对端重发，也不替旧事件附加本轮来源。
        val replay = storageObject("mobileSyncReplayPending", JSONObject())
        val pulled = replay.getInt("applied") + pull(peer, limit)
        val pushed = push(ownIndex, ownMaxSeq, peer, limit)
        val decisions = if (peer.clearHistory) history.exchange(MountedSyncHistory.DECISIONS) else MountedSyncHistory.Summary()
        // 仅对端声明 scheduleChoices===2 且 studyChanges===1 时执行普通排程裁决；失败必须报告，不能假装裁决已同步。
        val choices = if (peer.scheduleChoices && peer.study) {
            MountedScheduleExchange(post, storage).exchange()
        } else 0
        val tree = if (peer.tree) MountedTreeExchange(post, storage).exchange(identity.deviceId) else 0
        val settings = if (peer.settingsSync) exchangeSettings(peer) else SettingsSummary()
        return Outcome(
            peer.device, pulled, pushed,
            settings.pulled, settings.pushed, settings.conflicts,
            settings.deckPulled, settings.deckPushed, settings.deckConflicts,
            markers.pulled, markers.pushed, decisions.pulled, decisions.pushed,
            replay.getInt("conflicts"), choices, tree,
            content.received, content.applied, content.merged, content.conflicts,
            content.structureConflicts, content.pending, content.attachments,
            content.pointsPushed, content.pointsApplied, content.pointsDeferred, content.pointsConflicts,
        )
    }

    private fun ping(ownIndex: String): Peer {
        val reply = post("/sync/ping", JSONObject().put("deviceId", identity.deviceId).put("opIndex", ownIndex))
        val device = reply.optString("deviceId", "").trim().lowercase()
        val expected = identity.expectedPeerId?.trim()?.lowercase()
        if (expected != null && device != expected) throw DeviceMismatch("设备标识与对端不匹配，已拒绝连接。")
        val generation = if (reply.has("restoreGeneration") && !reply.isNull("restoreGeneration")) {
            reply.optString("restoreGeneration")
        } else {
            null
        }
        if (generation != identity.restoreGeneration) throw RestoreRequired(identity.peer)
        SyncProtocol.checkPeer(reply, identity.version, identity.deviceId, identity.scale, clock())
        if (reply.opt("opStream") != 1) throw IllegalStateException("对端未提供事件流能力，请更新对端版本。")
        val index = reply.optString("opIndex", "").trim()
        if (index.isEmpty()) throw IllegalStateException("对端未提供事件流能力，请更新对端版本。")
        val seq = if (reply.has("opSeq") && !reply.isNull("opSeq")) {
            safeInteger(reply.opt("opSeq")) ?: throw IllegalStateException(CURSOR_ERROR)
        } else {
            0L
        }
        if (seq < 0) throw IllegalStateException(CURSOR_ERROR)
        val cursor = safeInteger(reply.opt("opCursor"))?.takeIf { it >= 0 } ?: 0L
        return Peer(
            device, index, seq, cursor, reply.opt("studyChanges") == 1, reply.opt("scheduleChoices") == 2,
            reply.opt("settingsSync") == 1, reply.opt("settingsWhole") == 1, reply.opt("deckSettings") == 1,
            reply.opt("clearHistory") == 1, reply.opt("treeExchange") == 1,
            reply.opt("contentVersions") == 1, reply.opt("contentAnchorRanges") == 1,
            reply.opt("contentAssets") == 1, reply.opt("contentSeq") == 1, reply.opt("contentAck") == 1,
            reply.opt("readingPoints") == 1,
        )
    }

    private fun pull(peer: Peer, limit: Int): Int {
        val stored = storageObject(OP_CURSOR, JSONObject().put("deviceId", peer.device).put("indexId", peer.index))
        var cursor = safeInteger(stored.opt("seq"))?.takeIf { it in 0..peer.seq } ?: 0L
        var pulled = 0
        while (true) {
            val request = JSONObject().put("limit", limit).put("sinceSeq", cursor).put("indexId", peer.index)
            if (peer.study) request.put("studyChanges", 1)
            val reply = post("/sync/ops/stream", request)
            val ops = readOps(reply.opt("ops"))
            val plan = checkedPage(reply, peer.index, cursor, ops.size)
            if (!plan.getBoolean("advance")) break
            val next = plan.getLong("next")
            val more = plan.getBoolean("more")
            val result = storageObject(OP_APPLY, JSONObject().put("ops", JSONArray(ops))
                .put("peerDeviceId", peer.device).put("indexId", peer.index).put("seq", next))
            val current = safeInteger(result.opt("seq"))
            if (current == null || current < next) throw IllegalStateException(CURSOR_ERROR)
            pulled += result.getInt("applied")
            cursor = next
            if (!more) break
        }
        return pulled
    }

    private fun push(ownIndex: String, ownMaxSeq: Long, peer: Peer, limit: Int): Int {
        var send = if (peer.cursor in 0..ownMaxSeq) peer.cursor else 0L
        var pushed = 0
        while (true) {
            val request = JSONObject().put("limit", limit).put("sinceSeq", send).put("clientIndexId", ownIndex)
            if (peer.study) request.put("studyChanges", 1)
            val window = storageObject(OP_EXPORT, request)
            val ops = readOps(window.opt("ops"))
            val plan = checkedPage(window, ownIndex, send, ops.size)
            if (!plan.getBoolean("advance")) break
            val next = plan.getLong("next")
            val more = plan.getBoolean("more")
            pushEvents(
                JSONObject().put("ops", JSONArray(ops)).put("deviceId", identity.deviceId)
                    .put("opIndex", ownIndex).put("opSeq", next)
            )
            pushed += ops.size
            send = next
            if (!more) break
        }
        return pushed
    }

    /** 只传页头和条数，事件正文留在适配层。 */
    private fun checkedPage(page: JSONObject, expected: String, cursor: Long, count: Int): JSONObject {
        val args = JSONObject().put("expected", expected).put("cursor", cursor).put("count", count)
        for (key in listOf("indexId", "reset", "nextSeq", "more")) args.put(key, page.opt(key))
        return CoreNative.callDomain("planSyncEventPage", args) as JSONObject
    }

    private fun pushEvents(batch: JSONObject) {
        val answer = post("/sync/push", batch)
        val ack = JSONObject().put("ok", answer.opt("ok")).put("applied", answer.opt("applied"))
            .put("error", answer.opt("error"))
        check(CoreNative.callDomain("checkSyncPushAck", ack) == true) {
            answer.optString("detail", "").ifBlank { "对端时钟与推送数据不一致。" }
        }
    }

    /**
     * 设置交换，对齐桌面 `exchangeSettings`：先全局（导出 → `POST /sync/settings` → 接收），对端同时声明
     * `deckSettings === 1` 时再按桌面 `exchangeDeckSettings` 顺序交换牌组覆盖。全局设置任一步失败
     * （含会话校验失败、网络错误或响应形状无效）只放弃设置部分，不中止事件回合；牌组交换失败时仍保留
     * 已完成的全局设置摘要，仅放弃牌组部分。
     */
    private fun exchangeSettings(peer: Peer): SettingsSummary = try {
        val meta = JSONObject().put("deviceId", identity.deviceId)
        val label = identity.deviceName.ifBlank { identity.deviceId }
        val request = JSONObject().put("peer", label)
        // 整套路径先校验本地导出 whole 形状，不合法则回退逐键 snapshots（对齐桌面 exchangeWholeSettings 返回 null）。
        var whole = false
        if (peer.settingsWhole) {
            val own = storage(OP_SETTINGS_EXPORT, JSONObject().put("deviceId", identity.deviceId).put("complete", true))
            if (isWholeSnapshot(own)) {
                request.put("whole", own)
                whole = true
            }
        }
        if (!whole) request.put("snapshots", readSnapshots(storage(OP_SETTINGS_EXPORT, meta)))
        val reply = post("/sync/settings", request)
        val input = JSONObject().put("peer", peer.device).put("deviceId", identity.deviceId)
        var receive = true
        if (whole) {
            val remoteWhole = reply.opt("whole")
            val remoteSnapshots = reply.opt("snapshots")
            if (isWholeSnapshot(remoteWhole)) {
                input.put("whole", remoteWhole)
            } else if (remoteSnapshots is JSONArray) {
                input.put("snapshots", remoteSnapshots)
            } else {
                receive = false
            }
        } else {
            val remoteSnapshots = reply.opt("snapshots")
            input.put("snapshots", if (remoteSnapshots is JSONArray) remoteSnapshots else JSONArray())
        }
        val received = if (receive) storageObject(OP_SETTINGS_RECEIVE, input) else JSONObject()
        // 对齐桌面 recordReceived：不看 rejected，已写入的全局摘要照常统计。
        val applied = received.opt("applied") as? JSONArray ?: JSONArray()
        val conflicts = received.opt("conflicts") as? JSONArray ?: JSONArray()
        val remoteApplied = ((reply.opt("received") as? JSONObject)?.opt("applied") as? JSONArray)?.length() ?: 0
        val pulled = applied.length()
        val globalConflicts = MountedSettingKeys().apply { add(conflicts) }.count()
        val deck = try {
            if (peer.deckSettings) exchangeDeckSettings(peer, label) else SettingsSummary()
        } catch (restore: RestoreRequired) {
            throw restore
        } catch (_: Exception) {
            // 对齐桌面 exchangeSettings：牌组交换失败只放弃牌组部分，保留已完成的全局设置摘要。
            SettingsSummary()
        }
        SettingsSummary(
            pulled, remoteApplied, globalConflicts,
            deck.pulled, deck.pushed, deck.conflicts,
        )
    } catch (restore: RestoreRequired) {
        throw restore
    } catch (_: Exception) {
        SettingsSummary()
    }

    /**
     * 牌组覆盖交换，对齐桌面 `exchangeDeckSettings`：本机导出 → 分批 `pushOnly` 推送 → 拉取对端快照 → 分批接收。
     * 每批上限 24KiB（按紧凑 JSON 字节 + 1 分隔符）且不超过 256 条；单条超限、`rejected` 非零或形状无效即抛错。
     */
    private fun exchangeDeckSettings(peer: Peer, label: String): SettingsSummary {
        val meta = JSONObject().put("deckSettings", 1).put("deviceId", identity.deviceId)
        val own = readSnapshots(storage(OP_DECK_EXPORT, meta))
        var pushed = 0
        for (batch in pages(snapshotItems(own))) {
            val reply = post(
                "/sync/settings",
                JSONObject().put("deckSettings", 1).put("pushOnly", true)
                    .put("snapshots", JSONArray(batch)).put("peer", label),
            )
            val received = reply.opt("received") as? JSONObject ?: throw IllegalStateException(INVALID)
            if (isRejected(received)) throw IllegalStateException(INVALID)
            val applied = received.opt("applied") as? JSONArray ?: throw IllegalStateException(INVALID)
            pushed += applied.length()
        }
        val reply = post(
            "/sync/settings",
            JSONObject().put("deckSettings", 1).put("snapshots", JSONArray()).put("peer", label),
        )
        val remote = reply.opt("snapshots") as? JSONArray ?: throw IllegalStateException(INVALID)
        var pulled = 0
        val conflicts = MountedSettingKeys()
        for (batch in pages(snapshotItems(remote))) {
            val received = storageObject(
                OP_DECK_RECEIVE,
                JSONObject().put("deckSettings", 1).put("deviceId", identity.deviceId)
                    .put("snapshots", JSONArray(batch)).put("peer", peer.device),
            )
            if (isRejected(received)) throw IllegalStateException(INVALID)
            val applied = received.opt("applied") as? JSONArray ?: throw IllegalStateException(INVALID)
            val conflictList = received.opt("conflicts") as? JSONArray ?: throw IllegalStateException(INVALID)
            pulled += applied.length()
            conflicts.add(conflictList)
        }
        return SettingsSummary(pulled, pushed, conflicts.count())
    }

    /** 对齐桌面 `if (received.rejected) throw`：缺省或 0/false 视为未拒绝，其余真值拒绝。 */
    private fun isRejected(received: JSONObject): Boolean {
        val raw = received.opt("rejected")
        return when (raw) {
            null, JSONObject.NULL -> false
            is Boolean -> raw
            else -> {
                val value = safeInteger(raw)
                value == null || value != 0L
            }
        }
    }

    private fun snapshotItems(value: Any?): List<JSONObject> {
        val array = readSnapshots(value)
        return (0 until array.length()).map { array.opt(it) as JSONObject }
    }

    /** 对齐桌面 `pages`：按 24KiB/256 条上限切批；单条超过字节上限即视为无效批次。 */
    private fun pages(items: List<JSONObject>): List<List<JSONObject>> {
        val result = mutableListOf<List<JSONObject>>()
        var chunk = mutableListOf<JSONObject>()
        var bytes = 0
        for (item in items) {
            val size = item.toString().toByteArray(Charsets.UTF_8).size + 1
            if (size > MAX_BATCH_BYTES) throw IllegalStateException(INVALID)
            if (bytes + size > MAX_BATCH_BYTES || chunk.size >= MAX_BATCH_ITEMS) {
                result.add(chunk)
                chunk = mutableListOf()
                bytes = 0
            }
            chunk.add(item)
            bytes += size
        }
        if (chunk.isNotEmpty()) result.add(chunk)
        return result
    }

    /** 对齐桌面 `isWholeSnapshot`：整套全局设置快照的形状判定。 */
    private fun isWholeSnapshot(value: Any?): Boolean {
        val item = value as? JSONObject ?: return false
        return safeInteger(item.opt("schema")) == 1L &&
            item.opt("sourceDeviceId") is String &&
            item.opt("values") is JSONObject &&
            item.opt("versions") is JSONArray &&
            item.opt("version") is String
    }

    private fun readSnapshots(value: Any?): JSONArray = when (value) {
        is JSONArray -> JSONArray().also { array ->
            for (index in 0 until value.length()) {
                val item = value.opt(index) as? JSONObject ?: throw IllegalStateException(INVALID)
                array.put(item)
            }
        }
        else -> throw IllegalStateException(INVALID)
    }

    private fun storageObject(op: String, args: JSONObject): JSONObject =
        storage(op, args) as? JSONObject ?: throw IllegalStateException(INVALID)

    private fun readOps(value: Any?): List<JSONObject> = when (value) {
        null, JSONObject.NULL -> throw IllegalStateException(INVALID)
        is JSONArray -> (0 until value.length()).map { index ->
            value.opt(index) as? JSONObject ?: throw IllegalStateException(INVALID)
        }
        else -> throw IllegalStateException(INVALID)
    }

    companion object {
        const val OP_INDEX = "mobileSyncIndex"
        const val OP_EXPORT = "mobileSyncExportOps"
        const val OP_APPLY = "mobileSyncApplyPage"
        const val OP_CURSOR = "mobileSyncCursor"
        const val OP_SETTINGS_EXPORT = "mobileSettingsSyncExport"
        const val OP_SETTINGS_RECEIVE = "mobileSettingsSyncReceive"
        const val OP_DECK_EXPORT = "mobileDeckSyncExport"
        const val OP_DECK_RECEIVE = "mobileDeckSyncReceive"
        const val PAGE_LIMIT = 2000
        const val MAX_LIMIT = 5000
        const val MAX_BATCH_BYTES = 24576
        const val MAX_BATCH_ITEMS = 256
        private const val INVALID = "同步数据无效。"
        private const val CURSOR_ERROR = "同步游标异常。"
        private const val SAFE_BOUND = 9007199254740992.0

        /** 与 JS `Number.isSafeInteger` 同口径：只接受 ±(2^53-1) 内的整数数值，不接受布尔或字符串。 */
        internal fun safeInteger(value: Any?): Long? = when (value) {
            is Int -> value.toLong()
            is Long -> value.takeIf { it in -9007199254740991L..9007199254740991L }
            is Short -> value.toLong()
            is Byte -> value.toLong()
            is Double -> if (value.isFinite() && value == Math.floor(value) && Math.abs(value) < SAFE_BOUND) value.toLong() else null
            is Float -> safeInteger(value.toDouble())
            is BigInteger -> value.toLong().takeIf { value.bitLength() <= 53 && it != -9007199254740992L }
            is BigDecimal -> if (value.stripTrailingZeros().scale() <= 0) {
                val integer = value.toBigIntegerExact()
                integer.toLong().takeIf { integer.bitLength() <= 53 && it != -9007199254740992L }
            } else {
                null
            }
            else -> null
        }
    }
}
