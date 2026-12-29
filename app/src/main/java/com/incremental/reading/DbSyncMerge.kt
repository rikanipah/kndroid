package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.SoftReference

/** 同步内容预校验、推送前连续性检查、事务提交与离线快照归并。 */

internal fun Db.prepareContent(
    versions: List<ContentChecks.Version>,
    allowUploads: Boolean = false,
    ensureAsset: ((String) -> Unit)? = null,
): Db.PreparedContent = prepareContent(versions, allowUploads, false, ensureAsset)

internal fun Db.prepareContent(
    versions: List<ContentChecks.Version>,
    allowUploads: Boolean,
    allowTextEdits: Boolean,
    ensureAsset: ((String) -> Unit)? = null,
): Db.PreparedContent {
    val snapshot = loadSnapshot()
    val bases = getKv("content_heads")
    val bindingRaw = getKv("desktop_restore")
    var verHash = 1
    for (v in versions) verHash = verHash * 31 + v.id.hashCode()
    val cacheSig = "${snapshot.length}:${snapshot.hashCode()}|${bases?.length ?: -1}:${bases.hashCode()}|" +
        "${bindingRaw?.length ?: -1}:${bindingRaw.hashCode()}|${versions.size}:$verHash|$allowUploads|$allowTextEdits"
    preparedCache?.get()?.let { entry ->
        if (entry.sig == cacheSig && entry.prepared.snapshot == snapshot && entry.prepared.bases == bases) {
            return entry.prepared
        }
    }
    val root = JSONObject(snapshot)
    val local = mutableMapOf<String, Map<*, *>>()
    for (key in listOf("cards", "folders")) {
        if (key == "folders" && !root.has(key)) continue
        val rows = root.getJSONArray(key)
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i).contentFields()
            val id = row["id"]
            check(id is String && id.isNotBlank() && !local.containsKey(id))
            if (key == "cards") check(row["kind"] in setOf("topic", "cloze", "material"))
            local[id] = if (key == "folders") row + ("kind" to "folder") else row
        }
    }
    val confirmed = JSONObject(bases ?: "{}").contentFields()
    val uploads = if (allowUploads) AttachmentUpload.pending(versions, local, confirmed) else emptyList()
    val textEdits = if (allowTextEdits) {
        SyncExtendedData.pendingTextEdits(versions, local, confirmed, uploads.mapTo(hashSetOf()) { it.node })
    } else emptyList()
    // 只在校验副本中还原待上传字段，保留其余位置、属性和全库冲突检查。
    if (uploads.isNotEmpty() || textEdits.isNotEmpty()) {
        val sending = uploads.mapTo(hashSetOf()) { it.node } + textEdits.map { it.node }
        val referenced = versions.asSequence().mapNotNull { it.value?.get("sourceId") as? String }.toSet()
        check(sending.none { it in referenced }) {
            "卡片改动可能影响摘录来源，请在桌面核对。"
        }
        val known = versions.associateBy { it.id }
        for (item in uploads) {
            val before = checkNotNull(known.getValue(item.parent).value)
            local[item.node] = local.getValue(item.node).entries.associate { it.key to it.value } +
                mapOf("content" to before["content"], "answer" to before["answer"])
        }
        for (edit in textEdits) {
            val before = checkNotNull(known.getValue(edit.parent).value)
            local[edit.node] = local.getValue(edit.node).entries.associate { it.key to it.value } +
                mapOf("title" to before["title"], "content" to before["content"], "answer" to before["answer"])
        }
    }
    val binding = bindingRaw?.let { JSONObject(it) }
    val plans = try {
        ContentChecks.plan(
            versions,
            local,
            confirmed,
            restored = binding != null,
            trash = binding?.optJSONObject("trash"),
            ensureAsset = ensureAsset,
            scaleRestore = binding?.optBoolean("scaleRestore", false) == true,
            scaleDeleted = binding?.optJSONObject("scaleDeletedVersions"),
            localTrash = if (binding?.optString("backup")?.endsWith("-force.kn") == true)
                OfflineTrash.rows(root).mapTo(hashSetOf()) { it.getString("id") } else emptySet(),
        )
    } catch (err: Exception) {
        runCatching { SyncConflicts.captureContentConflicts(this, versions, local, confirmed) }
        throw err
    }
    val converting = plans.filter { it.converted }.mapTo(hashSetOf()) { it.head.node }
    if (converting.isNotEmpty()) {
        RetentionSync.checkReferences(root, converting)
        check(uploads.none { it.node in converting } && textEdits.none { it.node in converting }) { "留存卡另有本机正文改动。" }
    }
    val added = plans.filter { it.insert }.mapTo(hashSetOf()) { it.head.node }
    if (added.isNotEmpty()) {
        // 回收站还原沿用原卡编号和已重放的学习记录，只有全新卡片要求无既有引用。
        val fresh = added - plans.filter { it.recovered != null }.map { it.head.node }.toSet()
        if (fresh.isNotEmpty()) NewCards.checkReferences(root, fresh)
        for ((_, op) in pendingOps()) NewCards.checkReferences(op, added)
        readableDatabase.rawQuery("SELECT DISTINCT node_id FROM review_log", null).use { rows ->
            while (rows.moveToNext()) check(rows.getString(0) !in fresh) { "新增卡片已有本机复习记录。" }
        }
    }
    val result = Db.PreparedContent(snapshot, bases, plans, uploads, root, textEdits)
    if (uploads.isEmpty() && textEdits.isEmpty() && plans.none { it.update || it.insert }) {
        preparedCache = SoftReference(Db.PreparedCacheEntry(cacheSig, result))
    }
    if (uploads.isEmpty() && textEdits.isEmpty()) {
        runCatching { SyncConflicts.pruneCleanContent(this, local.keys) }
    }
    return result
}

// 每个稍后效果必须有同卡同刻的正式评价。多次评价夹有留存、解除时，先还原下一次评价前的排程。
private fun Db.applyReadings(root: JSONObject, cards: Map<String, JSONObject>, batch: ReviewChanges.Batch): List<JSONObject> {
    if (batch.holds.isEmpty()) {
        ReadingChanges.apply(root, cards, batch.readings) { id -> getKv("readingFact:" + id) }
        return emptyList()
    }
    val later = mutableSetOf<Pair<String, Long>>()
    val logs = root.optJSONArray("readingLogs") ?: JSONArray()
    for (i in 0 until logs.length()) {
        val row = logs.getJSONObject(i)
        if (row.opt("action") == "later" && row.isNull("undoneAt"))
            later.add(row.getString("nodeId") to row.getLong("reviewedAt"))
    }
    for (entry in batch.readings) {
        val key = entry.node to entry.time
        if (entry.undo != null) later.remove(key)
        else if (entry.op.get("action") == "later") later.add(key)
    }
    val pending = batch.holds.sortedBy { it.getLong("reviewedAt") }.groupBy { it.getString("nodeId") }
        .mapValues { ArrayDeque(it.value) }
    for (op in batch.holds) {
        val info = JSONObject(op.getString("details"))
        if (!info.has("groupId") || (!JSONObject(op.getString("beforeState")).has("later") &&
                JSONObject(op.getString("afterState")).has("later"))) {
            check((op.getString("nodeId") to op.getLong("reviewedAt")) in later) {
                "稍后标注缺少对应评价，已保留原排程。"
            }
        }
    }
    ReadingChanges.apply(root, cards, batch.readings, before = { entry ->
        val events = pending[entry.node]
        if (events != null && events.isNotEmpty()) {
            val prior = mutableListOf<JSONObject>()
            while (events.isNotEmpty() && events.first().getLong("reviewedAt") < entry.time)
                prior.add(events.removeFirst())
            RetentionSync.apply(cards, prior)
        }
    }) { id -> getKv("readingFact:" + id) }
    return pending.values.flatten()
}

// 网络发送不可回滚。先在独立快照上检查排程连续性，提交时仍在事务内重新检查。
internal fun Db.checkBeforePush(prepared: Db.PreparedContent, batch: ReviewChanges.Batch) {
    check(loadSnapshot() == prepared.snapshot && getKv("content_heads") == prepared.bases) {
        "同步期间本机数据已变化，请重试。"
    }
    if (batch.enrollments.isEmpty() && batch.undos.isEmpty() && batch.grades.isEmpty() && batch.readings.isEmpty() && batch.holds.isEmpty() &&
        prepared.plans.none { it.converted }) return
    val root = JSONObject(prepared.snapshot)
    val rows = root.getJSONArray("cards")
    val cards = (0 until rows.length()).map { rows.getJSONObject(it) }.associateByTo(linkedMapOf()) { it.getString("id") }
    NewCards.add(root, cards, prepared.plans)
    val remaining = RetentionSync.beforeConversion(cards, prepared.plans, batch)
    for (plan in prepared.plans) if (plan.converted) {
        RetentionSync.convert(cards.getValue(plan.head.node), plan)
    }
    val remainingHolds = applyReadings(root, cards, remaining)
    val existing = applyReviews(root, cards, remaining, getKv("desktop_restore") != null)
    for (undo in remaining.undos) {
        val grade = undo.grade
        val id = grade.getString("id")
        val present = if (id in existing) {
            readableDatabase.rawQuery("SELECT 1 FROM review_log WHERE $activeReview", reviewArgs(grade))
        } else {
            readableDatabase.rawQuery("SELECT 1 FROM review_log WHERE event_id=?", arrayOf(id))
        }
        present.use {
            check(it.moveToFirst() == (id in existing)) { "本机复习日志与撤销凭据不一致，已停止同步。" }
        }
    }
    RetentionSync.apply(cards, remainingHolds)
}

private fun Db.applyReviews(
    root: JSONObject,
    cards: Map<String, JSONObject>,
    batch: ReviewChanges.Batch,
    restored: Boolean,
): Set<String> {
    if (restored && batch.undos.isNotEmpty()) {
        // 同卡较早的有效评分必须先落入排程，才能核对后续撤销。
        val targets = hashMapOf<String, Long>()
        for (undo in batch.undos) {
            val node = undo.grade.getString("nodeId")
            if (targets.put(node, undo.change.getLong("reviewedAt")) != null)
                return ReviewChanges.replayRestored(root, cards, batch)
        }
        if (batch.grades.any { grade ->
                val at = targets[grade.getString("nodeId")]
                at != null && grade.getLong("reviewedAt") <= at
            })
            return ReviewChanges.replayRestored(root, cards, batch)
    }
    return ReviewChanges.apply(root, cards, batch)
}

// 待发、复习日志、正文基线和快照共同提交。强停后可用相同事件编号重试。
internal fun Db.commitSync(
    pending: List<Pair<String, JSONObject>>,
    prepared: Db.PreparedContent,
    ops: List<JSONObject>,
    clearPending: Boolean,
    profiles: RestoredSettings? = null,
    forceProof: JSONObject? = null,
) {
    val db = writableDatabase
    db.beginTransaction()
    try {
        check(loadSnapshot() == prepared.snapshot && getKv("content_heads") == prepared.bases &&
            pendingOps().size == pending.size) { "同步期间本机数据已变化，请重试。" }
        if (forceProof != null) {
            val current = JSONObject(checkNotNull(getKv("desktop_restore")))
            check(needsForceProof(current) && current.get("generation") == forceProof.get("generation") &&
                current.getJSONObject("route").toString() == forceProof.getJSONObject("route").toString())
            for (key in listOf("systemTree", "deckEvents", "deckTitles", "deckMemberships", "relationHeads", "prerequisiteHeads")) {
                check(!current.has(key))
                current.put(key, forceProof.get(key))
            }
            setKv("desktop_restore", current.toString())
        }
        for ((id, sent) in pending) {
            db.rawQuery("SELECT op FROM sync_pending WHERE event_id=?", arrayOf(id)).use { row ->
                check(row.moveToFirst() && JSONObject(row.getString(0)).toString() == sent.toString()) {
                    "同步期间待发记录已变更，请重试。"
                }
            }
            if (sent.opt("kind") == "schedule") setKv("seen:" + id, "1")
            if (sent.opt("kind") == "reading") setKv("readingFact:" + id, ReadingChanges.fingerprint(sent))
            if (clearPending) check(db.delete("sync_pending", "event_id=?", arrayOf(id)) == 1)
        }
        check(prepared.uploads.isEmpty())
        val heads = JSONObject()
        for (plan in prepared.plans) heads.put(plan.head.node, plan.head.id)
        val headsStr = heads.toString()
        if (headsStr != prepared.bases) setKv("content_heads", headsStr)
        val updates = prepared.plans.filter { it.update || it.insert }
        if (updates.isNotEmpty() || ops.isNotEmpty() || profiles?.hasChanges == true) {
            preparedCache = null
            mergeSyncedData(updates, ops, profiles)
        }
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
}

/** 将同步拉取到的内容版本与操作归并进本地离线快照。 */
private fun Db.mergeSyncedData(updates: List<ContentChecks.Plan>, ops: List<JSONObject>, profiles: RestoredSettings?) {
    val root = JSONObject(loadSnapshot())
    val restored = getKv("desktop_restore")?.let { JSONObject(it) }
    val systemSeeded = NewCards.stage(root, updates, restored)
    val decksChanged = restored != null && DeckTree.merge(ops, root, restored)
    val settingsChanged = profiles != null && profiles.merge(root, checkNotNull(restored))
    if (!settingsChanged && ops.isEmpty() && updates.isEmpty()) return
    val decksArr = root.optJSONArray("decks") ?: JSONArray()
    val cardsArr = root.optJSONArray("cards") ?: JSONArray()

    val decksById = linkedMapOf<String, JSONObject>()
    for (i in 0 until decksArr.length()) {
        val d = decksArr.getJSONObject(i)
        decksById[d.getString("id")] = d
    }
    if (!decksById.containsKey("review-deck:default")) {
        decksById["review-deck:default"] = JSONObject()
            .put("id", "review-deck:default").put("parentId", JSONObject.NULL)
            .put("title", "默认牌组").put("position", -999999)
    }

    val cardsById = linkedMapOf<String, JSONObject>()
    for (i in 0 until cardsArr.length()) {
        val c = cardsArr.getJSONObject(i)
        cardsById[c.getString("id")] = c
    }

    val folderUpdates = updates.filter { it.head.value?.get("kind") == "folder" }
        .associateBy { it.head.node }
    if (folderUpdates.isNotEmpty()) {
        val folders = root.getJSONArray("folders")
        val affected = mutableSetOf<Any>()
        for (i in 0 until folders.length()) {
            val folder = folders.getJSONObject(i)
            val plan = folderUpdates[folder.getString("id")] ?: continue
            val value = checkNotNull(plan.head.value)
            val parent = value["parentId"] ?: JSONObject.NULL
            if (plan.insert || folder.opt("parentId") != parent || folder.get("position") != value["position"]) {
                affected.add(parent)
            }
            folder.put("position", value["position"])
            folder.put("title", value["title"])
            folder.put("parentId", parent)
        }
        // 离线待办树按数组顺序列目录，只重排受影响的同级槽位。
        val groups = (0 until folders.length()).groupBy { folders.getJSONObject(it).opt("parentId") ?: JSONObject.NULL }
        for (parent in affected) {
            val slots = groups.getValue(parent)
            val ordered = slots.map { folders.getJSONObject(it) }
                .sortedWith(compareBy<JSONObject> { it.getLong("position") }.thenBy { it.getString("id") })
            slots.forEachIndexed { index, slot -> folders.put(slot, ordered[index]) }
        }
    }
    val received = ReviewChanges.prepare(if (restored == null) ops else ops.filterNot(SystemTree::handles))
    val batch = RetentionSync.beforeConversion(cardsById, updates, received)
    if (updates.isNotEmpty()) FileHistory.expire(this)
    for (plan in updates) {
        if (plan.insert || plan.head.node in folderUpdates) continue
        val card = cardsById.getValue(plan.head.node)
        val value = checkNotNull(plan.head.value)
        FileHistory.beforeSync(this, card, value)
        if (plan.converted) RetentionSync.convert(card, plan)
        for (field in listOf("title", "content", "answer")) card.put(field, value[field])
        if (value["sourceId"] != null) {
            card.put("sourceId", value["sourceId"])
            card.put("anchor", (value["anchor"] as? SourceAnchor)?.snapshot() ?: JSONObject.NULL)
        }
        val revision = card.opt("revision")
        val revNum = when (revision) {
            is Int -> revision
            is Long -> revision.toInt()
            else -> 1
        }
        check(revNum in 0 until Int.MAX_VALUE)
        card.put("revision", revNum + 1)
    }

    val remainingHolds = applyReadings(root, cardsById, batch)
    for (entry in batch.readings) {
        setKv("readingFact:" + entry.id, ReadingChanges.fingerprint(entry.op))
        entry.undo?.let { setKv("seen:" + it.getString("id"), "1") }
    }
    val existing = applyReviews(root, cardsById, batch, restored != null)
    for (review in batch.grades) check(recordReviewOp(review)) { "复习日志写入失败，请重试。" }
    for (undo in batch.undos) {
        val grade = undo.grade
        if (grade.getString("id") in existing) markReviewUndone(grade)
        else check(recordReviewOp(grade)) { "撤销记录与已有复习日志冲突。" }
    }
    RetentionSync.apply(cardsById, remainingHolds)
    for (change in received.holds + batch.enrollments + batch.undos.map { it.change }) {
        setKv("seen:" + change.getString("id"), "1")
    }
    restored?.let { binding ->
        val linksChanged = RelationSync.apply(ops, root, binding)
        RelationAnchor.validate(root, binding)
        val prerequisitesChanged = PrerequisiteSync.apply(ops, root, binding)
        PrerequisiteAnchors.validate(root, binding)
        if (systemSeeded || settingsChanged || decksChanged || linksChanged || prerequisitesChanged)
            setKv("desktop_restore", binding.toString())
    }
    val relArr = root.optJSONArray("relations") ?: JSONArray()
    val relSet = linkedSetOf<String>()
    val relList = mutableListOf<JSONObject>()
    for (i in 0 until relArr.length()) {
        val r = relArr.getJSONObject(i)
        val key = "${r.optString("parentId")}|${r.optString("childId")}|${r.optString("kind")}"
        if (relSet.add(key)) relList.add(r)
    }
    val preArr = root.optJSONArray("prerequisites") ?: JSONArray()
    val preSet = linkedSetOf<String>()
    val preList = mutableListOf<JSONObject>()
    for (i in 0 until preArr.length()) {
        val p = preArr.getJSONObject(i)
        val key = "${p.optString("prerequisiteId")}|${p.optString("dependentId")}"
        if (preSet.add(key)) preList.add(p)
    }

    for (op in ops) {
        val kind = op.optString("kind")
        if (kind == "memory") {
            val scope = op.optString("scope")
            val aId = op.optString("aId")
            val bId = op.optString("bId")
            val stateOn = op.optString("state") == "on"
            val payload = op.optJSONObject("payload") ?: JSONObject()
            if (restored != null) continue
            when (scope) {
                "review_deck" -> {
                    if (stateOn) {
                        decksById[aId] = JSONObject()
                            .put("id", aId)
                            .put("parentId", if (payload.isNull("parentId")) JSONObject.NULL else payload.optString("parentId"))
                            .put("title", payload.optString("title", "牌组"))
                            .put("position", payload.optInt("position", 0))
                    } else if (aId != "review-deck:default") {
                        decksById.remove(aId)
                    }
                }
                "review_deck_card" -> {
                    val c = cardsById[aId]
                    if (c != null && stateOn) {
                        c.put("deckId", payload.optString("containerId", "review-deck:default"))
                    }
                }
                "prerequisite" -> {
                    val key = "$bId|$aId"
                    if (stateOn && preSet.add(key)) {
                        preList.add(JSONObject().put("prerequisiteId", bId).put("dependentId", aId))
                    } else if (!stateOn) {
                        preSet.remove(key)
                        preList.removeAll { it.optString("prerequisiteId") == bId && it.optString("dependentId") == aId }
                    }
                }
                "relation" -> {
                    val relKind = payload.optString("kind", "related")
                    val key = "$aId|$bId|$relKind"
                    if (stateOn && relSet.add(key)) {
                        relList.add(JSONObject().put("parentId", aId).put("childId", bId).put("kind", relKind))
                    } else if (!stateOn) {
                        relSet.remove(key)
                        relList.removeAll { it.optString("parentId") == aId && it.optString("childId") == bId && it.optString("kind") == relKind }
                    }
                }
            }
        }
    }

    val out = root.apply {
        put("decks", JSONArray(decksById.values.toList()))
        put("cards", JSONArray(cardsById.values.toList()))
        put("relations", JSONArray(relList))
        put("prerequisites", JSONArray(preList))
    }
    saveSnapshot(out.toString())
}
