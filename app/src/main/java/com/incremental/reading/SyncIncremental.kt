package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/**
 * 旧库内容版本增量（contentSeq + contentAck）与事件流游标（opStream + knownDigest）传输扩展。
 * 优先走 O(delta) 游标拉取，索引重建或旧端自动无损回退至分页/全量协议。
 */

private const val MAX_SAFE_SEQ = 9007199254740991L

/** 真实内容版本对象证据；无法取得时保持 null，不伪造零。 */
internal data class LegacyContentGapEvidence(
    val peerIndexId: String? = null,
    val peerIds: List<String>? = null,
    val receivedIds: List<String>? = null,
    val appliedIds: List<String>? = null,
)

internal fun SyncClient.pullContentVersionsIncremental(
    db: Db?,
    onGapEvidence: ((LegacyContentGapEvidence) -> Unit)? = null,
    onDeletion: ((String, Long) -> Unit)? = null,
): List<ContentChecks.Version> {
    if (db == null || !peerSupportsContentSeq || peerDeviceId.isBlank()) {
        return pullContentVersions(onGapEvidence = onGapEvidence, onDeletion = onDeletion)
    }
    return try {
        pullContentBySeq(db, onDeletion, onGapEvidence)
    } catch (_: ContentSeqFallback) {
        SyncCursorStore.clearCursor(db, peerDeviceId, "content")
        pullContentVersions(onGapEvidence = onGapEvidence, onDeletion = onDeletion)
    }
}

private class ContentSeqFallback : Exception()

private fun SyncClient.pullContentBySeq(
    db: Db,
    onDeletion: ((String, Long) -> Unit)?,
    onGapEvidence: ((LegacyContentGapEvidence) -> Unit)?,
): List<ContentChecks.Version> {
    val probe = post("/sync/content/ids", JSONObject().put("since", MAX_SAFE_SEQ))
    val indexId = probe.optString("indexId", "").trim()
    if (indexId.isEmpty()) throw ContentSeqFallback()
    val probeLastSeq = probe.optLong("lastSeq", -1L)

    val saved = SyncCursorStore.readCursor(db, peerDeviceId, "content")
    val journal = SyncCursorStore.loadJournalVersions(db).toMutableMap()
    val sameIndex = saved != null && saved.indexId == indexId && (saved.seq == 0L || journal.isNotEmpty())
    var since = if (sameIndex) saved!!.seq else 0L

    // O(1) 空增量快路径：对端 indexId 与 lastSeq 均未变化，零翻页、零拉取、零 SHA-256。
    if (sameIndex && probeLastSeq == since) {
        val versions = journal.values.map { it.first }
        if (versions.isNotEmpty()) {
            try {
                ContentChecks.heads(versions)
            } catch (_: Exception) {
                throw ContentSeqFallback()
            }
        }
        if (onDeletion != null) {
            for ((id, pair) in journal) pair.second?.let { onDeletion(id, it) }
        }
        if (ContentChecks.heads(versions).any { it.id !in knownContentHeads }) onTransfer(true)
        onGapEvidence?.invoke(LegacyContentGapEvidence(indexId, journal.keys.toList(), emptyList(), emptyList()))
        return versions
    }

    val seenOnFullRebuild = if (!sameIndex) HashSet<String>() else null
    val newEntries = ArrayList<Triple<String, JSONObject, ContentChecks.Version>>()
    val peerIds = LinkedHashSet<String>()
    val receivedIds = ArrayList<String>()
    while (true) {
        val page = post("/sync/content/ids", JSONObject().put("since", since))
        if (page.optString("indexId", "") != indexId) throw ContentSeqFallback()
        val entries = page.optJSONArray("entries") ?: throw ContentSeqFallback()
        val more = page.optBoolean("more", false)
        val lastSeq = page.optLong("lastSeq", -1L)
        if (entries.length() == 0) {
            if (more || lastSeq != since) throw ContentSeqFallback()
            break
        }
        val pageIds = ArrayList<String>(entries.length())
        var prevSeq = since
        for (i in 0 until entries.length()) {
            val row = entries.optJSONObject(i) ?: throw ContentSeqFallback()
            val id = row.optString("id", "")
            val seq = row.optLong("seq", -1L)
            if (id.length != 64 || seq <= prevSeq) throw ContentSeqFallback()
            prevSeq = seq
            pageIds.add(id)
            seenOnFullRebuild?.add(id)
            peerIds.add(id)
        }
        if (lastSeq != prevSeq) throw ContentSeqFallback()

        val missing = pageIds.filter { !journal.containsKey(it) }
        if (missing.isNotEmpty()) {
            val data = post("/sync/content/read", JSONObject().put("ids", JSONArray(missing)).put("includeOrigin", true)).getJSONArray("versions")
            check(data.length() == missing.size) { "对端返回的卡片版本不完整。" }
            for ((idx, id) in missing.withIndex()) {
                val versionObj = data.getJSONObject(idx)
                check(versionObj.get("id") == id) { "卡片版本与请求不匹配。" }
                val decoded = ContentChecks.decode(versionObj.contentFields())
                val deletedAt = if (decoded.value == null && versionObj.has("createdAt")) versionObj.getLong("createdAt") else null
                journal[id] = decoded to deletedAt
                newEntries.add(Triple(id, versionObj, decoded))
                receivedIds.add(id)
            }
        }
        since = lastSeq
        if (!more) break
    }

    if (newEntries.isNotEmpty()) SyncCursorStore.saveJournalBatch(db, newEntries)
    if (seenOnFullRebuild != null) {
        journal.keys.retainAll(seenOnFullRebuild)
        SyncCursorStore.pruneJournalNotIn(db, seenOnFullRebuild)
    }

    val versions = journal.values.map { it.first }
    val heads = try {
        ContentChecks.heads(versions)
    } catch (_: Exception) {
        throw ContentSeqFallback()
    }
    SyncCursorStore.saveCursor(db, peerDeviceId, "content", indexId, since)
    if (peerSupportsContentAck) {
        runCatching {
            post(
                "/sync/content/ack",
                JSONObject().put("deviceId", deviceId).put("indexId", indexId).put("seq", since),
            )
        }
    }
    if (onDeletion != null) {
        for ((id, pair) in journal) pair.second?.let { onDeletion(id, it) }
    }
    if (heads.any { it.id !in knownContentHeads }) onTransfer(true)
    onGapEvidence?.invoke(LegacyContentGapEvidence(indexId, peerIds.toList(), receivedIds, emptyList()))
    return versions
}

/** 结合 knownDigest 快判的远端事件编号查询：无变更时 100 字节返回 unchanged:true。 */
internal fun SyncClient.activeIdsWithCache(db: Db?, protected: Set<String>, savedRetired: JSONArray?): Set<String> {
    val cached = if (db != null && peerDeviceId.isNotBlank()) SyncCursorStore.readIdsCache(db, peerDeviceId) else null
    val req = JSONObject()
        .put("studyChanges", 1)
        .put("eventReceipts", 1)
        .put("discardReceipts", 1)
    if (cached != null) req.put("knownDigest", cached.digest)
    val listing = post("/sync/ids", req)
    if (cached != null && listing.optBoolean("unchanged", false) && listing.optString("digest") == cached.digest) {
        val replay = JSONObject()
            .put("ids", JSONArray(cached.ids))
            .put("retiredIds", JSONArray(cached.retiredIds))
        return SyncProtocol.activeIds(replay, protected, savedRetired)
    }
    val active = SyncProtocol.activeIds(listing, protected, savedRetired)
    if (db != null && peerDeviceId.isNotBlank() && listing.has("ids") && listing.has("retiredIds")) {
        val idsArr = listing.getJSONArray("ids")
        val retArr = listing.getJSONArray("retiredIds")
        val ids = List(idsArr.length()) { idsArr.getString(it) }
        val ret = List(retArr.length()) { retArr.getString(it) }
        SyncCursorStore.saveIdsCache(db, peerDeviceId, ids, ret)
    }
    return active
}

/** 游标流增量拉取（/sync/ops/stream）：仅在无待推本机事件且 opIndex 匹配时启用，异常或 reset 自动回退。 */
internal fun SyncClient.tryPullOpStream(db: Db): Pair<List<JSONObject>, Long>? {
    if (!peerSupportsOpStream || peerDeviceId.isBlank() || peerOpIndex.isBlank()) return null
    val saved = SyncCursorStore.readCursor(db, peerDeviceId, "op_stream") ?: return null
    if (saved.indexId != peerOpIndex || saved.seq < 0L || saved.seq > peerOpSeq) return null
    if (saved.seq == peerOpSeq) return emptyList<JSONObject>() to saved.seq

    var cursor = saved.seq
    val pulled = ArrayList<JSONObject>()
    while (true) {
        val reply = post(
            "/sync/ops/stream",
            JSONObject()
                .put("sinceSeq", cursor)
                .put("indexId", peerOpIndex)
                .put("limit", 2000)
                .put("studyChanges", 1),
        )
        if (reply.optBoolean("reset", false)) return null
        val opsArr = reply.optJSONArray("ops") ?: return null
        for (i in 0 until opsArr.length()) pulled.add(opsArr.getJSONObject(i))
        val next = reply.optLong("nextSeq", -1L)
        if (next < cursor) return null
        if (next == cursor) break
        cursor = next
        if (!reply.optBoolean("more", false)) break
    }
    return pulled to cursor
}

internal fun SyncClient.validateBoundChanges(
    snapshot: String?,
    plans: List<ContentChecks.Plan>,
    incoming: List<JSONObject>,
    profiles: RestoredSettings?,
    hasLocalPending: Boolean,
) {
    val bound = binding ?: return
    if (profiles?.hasChanges != true && plans.none { it.update || it.insert } && incoming.none { it.opt("kind") == "memory" }) return
    val copy = JSONObject(checkNotNull(snapshot))
    val proof = JSONObject(bound.toString())
    NewCards.stage(copy, plans, proof)
    DeckTree.merge(incoming, copy, proof)
    if (profiles != null && profiles.merge(copy, proof)) {
        check(!hasLocalPending || profiles.localOnly) { "桌面排程已变化且本机有待发评价，请先核对双方设置。" }
    }
    RelationSync.apply(incoming, copy, proof)
    RelationAnchor.validate(copy, proof, plans)
    PrerequisiteSync.apply(incoming, copy, proof)
    PrerequisiteAnchors.validate(copy, proof, plans)
}

internal fun SyncClient.tryExchangeStreamFastPath(
    db: Db,
    known: Set<String>,
    protected: Set<String>,
    imported: Set<String>,
    snapshot: String?,
    plans: List<ContentChecks.Plan>,
    profiles: RestoredSettings?,
    fetchOps: (List<String>) -> List<JSONObject>,
): List<JSONObject>? {
    val streamed = tryPullOpStream(db) ?: return null
    val (rawOps, nextSeq) = streamed
    val incoming = rawOps.filter { op ->
        val id = op.optString("id", "")
        id.isNotBlank() && id !in protected && id !in imported
    }
    if (incoming.isEmpty() && profiles?.hasChanges != true && plans.none { it.update || it.insert }) {
        pendingOpCursor = peerOpIndex to nextSeq
        return emptyList()
    }
    validateBoundChanges(snapshot, plans, incoming, profiles, hasLocalPending = false)
    val targets = ReviewChanges.targets(incoming)
    val fetched = incoming + if (targets.isEmpty()) emptyList() else fetchOps(targets.filter { it in known })
    val received = if (binding == null) DeckTree.verifiedContainers(fetched, snapshot) else fetched
    ReviewChanges.prepare(if (binding == null) received else received.filterNot(SystemTree::handles))
    pendingOpCursor = peerOpIndex to nextSeq
    return received
}

/** 手机发起、桌面重新生成的初始结构事件。仅在完整投影与本机逐项相同后建立凭据，绝不据此改卡。 */
internal fun forceOriginProof(binding: JSONObject?, root: JSONObject, ops: List<JSONObject>): JSONObject? {
    if (binding == null || !binding.optString("backup").endsWith("-force.kn") || binding.has("systemTree")) return null
    val memory = ops.filter { it.opt("kind") == "memory" }
    if (memory.isEmpty()) return null
    val fields = listOf("deckEvents", "deckTitles", "deckMemberships", "relationHeads", "prerequisiteHeads")
    check(fields.none { binding.has(it) } && binding.has("route") && binding.has("generation"))
    val result = JSONObject(binding.toString())
    val titles = JSONObject()
    val members = JSONObject()
    val links = JSONObject()
    val prerequisites = JSONObject()
    val system = SystemTree()
    val events = linkedSetOf<String>()
    val slots = hashSetOf<Triple<String, String, String>>()
    for (op in memory) {
        val edge = JSONObject(op.getString("afterState"))
        val scope = edge.getString("scope")
        val a = edge.getString("a")
        val b = edge.getString("b")
        val at = op.getLong("reviewedAt")
        val id = op.getString("id")
        check(edge.length() == 5 && edge.get("state") == "on" && op.get("action") == scope && op.get("nodeId") == a &&
            op.get("undoneAt") === JSONObject.NULL && op.get("beforeState") == "{}" && op.get("details") == "{}" &&
            slots.add(Triple(scope,a,b)) && events.add(id)) { "初始结构事件不唯一或已变化。" }
        val data = edge.getJSONObject("payload")
        when (scope) {
            "review_deck" -> titles.put(a, DeckRename.decode(op, null))
            "review_deck_card" -> members.put(a, JSONObject().put("deck", DeckMembership.verifiedTarget(op)).put("at",at).put("event",id))
            "relation" -> RelationSync.record(links,a,b,"on",data,at,id)
            "prerequisite" -> PrerequisiteSync.record(prerequisites, a, b, "on", data, at, id)
            "system_folder", "system_card", "system_card_parent" -> system.record(scope,a,b,"on",data,at,id)
            else -> error("待核对的初始结构类型，请保留两端数据。")
        }
    }
    result.put("systemTree",system.verifiedProof(root)).put("deckTitles",titles).put("deckMemberships",members)
        .put("relationHeads",links).put("deckEvents",JSONArray(events))
    check(root.getJSONArray("decks").length() == titles.length())
    DeckRename.checkLocal(root,result)
    val cards = root.getJSONArray("cards")
    val byId = (0 until cards.length()).associate { i -> cards.getJSONObject(i).let { it.getString("id") to it } }
    check(byId.size == cards.length())
    for ((id,card) in byId) {
        val deck = card.opt("deckId") as? String ?: DeckTree.standard
        check(titles.has(deck))
        if (deck != DeckTree.standard) check(members.getJSONObject(id).get("deck") == deck)
        else if (card.opt("kind") == "cloze") members.put(id, JSONObject().put("deck",deck).put("at",-1).put("event",""))
    }
    for (key in members.keys()) check(byId.getValue(key).optString("deckId",DeckTree.standard) == members.getJSONObject(key).get("deck"))
    val rows = root.getJSONArray("relations")
    val seen = hashSetOf<String>()
    for (i in 0 until rows.length()) {
        val row = rows.getJSONObject(i)
        val a = row.getString("parentId")
        val b = row.getString("childId")
        val slot = "$a|$b"
        val head = links.getJSONObject(slot)
        check(a in byId && b in byId && seen.add(slot) && row.get("kind") == "related" &&
            (row.opt("relatedRole") ?: JSONObject.NULL) == head.get("role") &&
            RelationAnchor.suffix(row,a,b) == RelationAnchor.suffix(head,a,b))
    }
    check(seen.size == links.length())
    val required = hashSetOf<Pair<String, String>>()
    val local = root.getJSONArray("prerequisites")
    for (i in 0 until local.length()) {
        val edge = local.getJSONObject(i)
        val dependent = edge.getString("dependentId")
        val prior = edge.getString("prerequisiteId")
        check(byId[dependent]?.optString("kind") == "cloze" && byId[prior]?.optString("kind") == "cloze" &&
            required.add(prior to dependent) && prerequisites.has("$dependent|$prior")) { "先修关系与初始基准不一致。" }
    }
    check(required.size == prerequisites.length()) { "先修关系记录不完整。" }
    PrerequisiteSync.checkDependencies(required)
    result.put("prerequisiteHeads", prerequisites)
    PrerequisiteAnchors.validate(root, result)
    RelationAnchor.validate(root,result)
    return result
}

internal fun needsForceProof(binding: JSONObject?) = binding != null && !binding.has("systemTree") &&
    binding.optString("backup").endsWith("-force.kn") && binding.has("route") && binding.has("generation")

internal fun SyncClient.verifyForceBaseline(preparedRoot: JSONObject?, plans: List<ContentChecks.Plan>, incoming: List<JSONObject>): List<JSONObject> {
    if (binding?.optString("backup")?.endsWith("-force.kn") != true || incoming.isEmpty()) return incoming
    val root = checkNotNull(preparedRoot)
    val proof = forceOriginProof(binding, root, incoming)
    if (proof != null) check(plans.none { it.insert || it.update }) { "强制同步后内容已变化，请先核对两端。" }
    // 旧 review_log 不含撤销行，但强制同步导出的历史附库和当前快照均保留撤销事实。
    val undone = hashMapOf<String, JSONObject>()
    val logs = root.optJSONArray("logs") ?: JSONArray()
    for (i in 0 until logs.length()) {
        val row = logs.getJSONObject(i)
        if (!row.isNull("undoneAt")) check(undone.put(row.getString("eventId"), row) == null)
    }
    val remaining = incoming.filterNot { op ->
        if (op.opt("kind") == "memory") proof != null else {
            val log = undone[op.getString("id")] ?: return@filterNot false
            check(op.get("kind") == "fsrs" && listOf("nodeId","reviewedAt","rating","undoneAt").all { log.get(it) == op.get(it) }) {
                "已撤销的复习记录与对端不一致。"
            }
            true
        }
    }
    if (proof != null) check(remaining.isEmpty()) { "建立强制同步基准前对端新增了学习记录，请先核对。" }
    pendingForceProof = proof
    return remaining
}
