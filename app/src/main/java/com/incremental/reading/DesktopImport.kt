package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** 只转换能从首次排程完整重放的普通待办。任何无法表示的业务数据均中止整批换入。 */
internal class DesktopImport(main: SQLiteDatabase, logs: SQLiteDatabase, private val independent: Boolean = false) {
    val snapshot = JSONObject().put("priorityScale", SyncProtocol.ASCENDING)
        .put("relations", JSONArray()).put("prerequisites", JSONArray())
    val heads = JSONObject()
    val trash = DesktopTrash(main, independent)
    val files = linkedMapOf<String, String>()
    val counts = JSONObject()
    val scheduleIds = linkedSetOf<String>()
    val receipts = linkedMapOf<String, String>()
    private val cards = linkedMapOf<String, JSONObject>()
    val retiredMemory: JSONArray
    val studyProfiles: JSONObject
    val deckProfiles: JSONObject
    val deckHistory: DesktopDecks
    val reviews = DesktopReviews(cards)
    private val restoredOrigins = mutableMapOf<String, DesktopPromotions.Origin>()
    private val kinds = HeldKinds()
    private val links = hashSetOf<Pair<String, String>>()
    private val embed = Regex("""!\[\[asset:([0-9a-f]{64})(?:\|ir-name=([^\]\r\n|]+))?\]\]""")

    // 与桌面 formatAssetEmbed 的 encodeURIComponent 保持一致，名称只作文本。
    private fun encodedName(name: String): String {
        check(name.isNotEmpty() && name.toByteArray().toString(Charsets.UTF_8) == name)
        return java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
            .replace("%21", "!").replace("%27", "'").replace("%28", "(")
            .replace("%29", ")").replace("%7E", "~")
    }

    private fun SQLiteDatabase.each(columns: Int, sql: String, visit: (List<String?>) -> Unit) {
        rawQuery(sql, null).use { r ->
            while (r.moveToNext()) visit(List(columns) { if (r.isNull(it)) null else r.getString(it) })
        }
    }

    private fun SQLiteDatabase.empty(sql: String) {
        rawQuery("SELECT 1 FROM $sql LIMIT 1", null).use {
            check(!it.moveToFirst()) {
                if (independent) "桌面资料库包含暂不能完整转换的记录，未导入。"
                else "回溯库包含尚不能完整转换的记录，已停止换库。"
            }
        }
    }

    // 首次抓取前已删除的卡片只有空版本，按桌面对象位置还原附件标记，再走相同的双向核对。
    private fun expand(raw: String, objects: JSONArray): String = buildString {
        var next = 0
        for (i in 0 until objects.length()) {
            val item = objects.getJSONObject(i)
            val at = item.getInt("at")
            check(at >= next && raw[at] == '\uFFFC')
            append(raw, next, at)
            val data = item.getJSONObject("embed")
            append("![[asset:").append(data.getString("assetId"))
            if (data.has("name")) append("|ir-name=").append(encodedName(data.getString("name")))
            append("]]")
            next = at + 1
        }
        append(raw, next, raw.length)
    }

    // 历史也要双向核对占位、名称和附件对象，不允许转换时丢失遮挡或裁剪信息。
    fun historyBody(id: String, raw: String, objects: JSONArray): String {
        check(independent && links.isEmpty())
        val expanded = expand(raw, objects)
        text(id, expanded, raw, objects)
        links.clear()
        return expanded
    }

    private fun text(id: String, source: String, raw: String?, objects: JSONArray) {
        check('\uFFFC' !in source)
        if (objects.length() == 0 && "![[asset:" !in source) {
            check(raw == source) { "正文与附件对象不一致。" }
            return
        }
        var index = 0
        var removed = 0
        val stored = embed.replace(source) { match ->
            val item = objects.getJSONObject(index++)
            val data = item.getJSONObject("embed")
            val asset = match.groupValues[1]
            val name = match.groups[2]?.value
            if (name == null) check(data.length() == 4)
            else check(data.length() == 5 && data.opt("name") is String && encodedName(data.getString("name")) == name) {
                "附件名称与正文记录不一致。"
            }
            check(item.length() == 2 && item.get("at") == match.range.first - removed &&
                data.get("assetId") == asset && data.get("display") == "" &&
                data.getJSONArray("boxes").length() == 0 && data.get("mask") === JSONObject.NULL)
            links.add(id to asset)
            removed += match.value.length - 1
            "\uFFFC"
        }
        check(index == objects.length() && raw == stored) { "正文与附件对象不一致。" }
    }

    private fun nodes(db: SQLiteDatabase) {
        val versions = mutableListOf<ContentChecks.Version>()
        db.each(4, "SELECT version_id,node_id,parents,value FROM sync_content_versions") { r ->
            versions.add(ContentChecks.decode(JSONObject().put("id", r[0]).put("nodeId", r[1])
                .put("parents", JSONArray(r[2]!!)).put("value", if (r[3] == "null") JSONObject.NULL else JSONObject(r[3]!!)).contentFields()))
        }
        val restored = if (independent) OfflineRestored.read(db) else emptyMap()
        val dirty = if (independent) offlineNodes(db, versions, restored.keys, ::expand) else emptySet()
        val verified = OfflineRestored.verify(db, versions, restored, restoredOrigins)
        val visible = trash.beforeDeletion(versions, ::expand, if (independent) dirty else null)
        val promoted = if (independent) DesktopPromotions.read(db, trash.rows, visible) + verified else emptySet()
        val plans = ContentChecks.restorePlans(visible, kinds.previous, trash::unregistered, promoted, independent) { check(it in files) }
        val pending = plans.associateBy { it.head.node }.toMutableMap()
        db.empty("nodes WHERE metadata IS NOT '{}'")
        db.empty("sync_content_local WHERE node_id NOT IN (SELECT id FROM nodes)")
        val created = mutableMapOf<String, String>()
        db.each(16, """SELECT n.id,n.parent_id,n.kind,n.title,n.position,n.priority,n.content,n.content_objects,
            n.answer,n.answer_objects,l.version_id,n.folder_id,n.source_id,n.anchor,l.applied_version_id,n.created_at FROM nodes n
            LEFT JOIN sync_content_local l ON l.node_id=n.id""") { r ->
            val id = r[0]!!
            r[15]?.let { created[id] = it }
            val plan = checkNotNull(pending.remove(id))
            check(plan.folderId == r[11]) { "待办卡所属文件夹与父链不一致。" }
            val h = plan.head
            val v = checkNotNull(h.value)
            SourceAnchor.checkRow(v, r[12], r[13])
            // 桌面新建文件夹可不存优先度，升序内容版本按默认值 5 序列化。
            val priority = if (r[2] == "folder" && r[5] == null) "5" else r[5]
            // 离线存档可能尚未发布本地编辑。仍须唯一头、版本编号及当前行全部字段相符。
            val applied = r[10] == r[14] || (r[14] == null && (independent || trash.version(id) != null || h.id in promoted))
            check((id in dirty || (applied && (trash.version(id) ?: h.id) == r[10])) && v["parentId"] == r[1] && v["kind"] == r[2] && v["title"] == r[3] &&
                v["position"].toString() == r[4] && v["priority"].toString() == priority)
            text(id, v["content"] as String, r[6], JSONArray(r[7]!!))
            text(id, v["answer"] as String, r[8], JSONArray(r[9]!!))
            if (!independent && trash.version(id) == null) heads.put(id, h.id)
        }
        check(pending.isEmpty())
        val seeds = plans.mapNotNull { p -> p.head.value?.get("todoStart")?.let { p.head.node to it } }
            .toMap().toMutableMap()
        db.each(2, "SELECT substr(key,11),value FROM settings WHERE key GLOB 'todoStart:*'") { r ->
            val expected = checkNotNull(seeds.remove(r[0])) as Map<*, *>
            val seed = JSONObject(r[1]!!)
            check(seed.length() == 2 && seed.get("due") == expected["due"] &&
                seed.getJSONObject("origin").contentFields() == expected["origin"])
        }
        check(seeds.isEmpty())
        val usedAssets = hashSetOf<String>()
        db.each(2, "SELECT node_id,asset_id FROM node_assets") {
            check(links.remove(it[0]!! to it[1]!!))
            usedAssets.add(it[1]!!)
        }
        check(links.isEmpty())
        // 当前正文清单单独校验。整库历史的引用由独立导入另行核对。
        files.keys.retainAll(usedAssets)
        NewCards.add(snapshot, cards, plans.filterNot { trash.unregistered(it.head.node) }.sortedWith(compareBy<ContentChecks.Plan> {
            (it.head.value!!.get("position") as Number).toLong()
        }.thenBy { it.head.node }))
        for ((id,card) in cards) created[id]?.let { card.put("createdAt",it) }
        snapshot.put("cards", JSONArray(cards.values.toList()))
    }

    // 桌面操作记录另存一份排程，不能仅凭事件号与时间戳推定两份事实相同。
    private fun matchReading(raw: String, operation: String, paused: Boolean) {
        val state = JSONObject(raw).contentFields() - setOf("todo", "source")
        val row = JSONObject(operation)
        val extra = setOf("_leech", "_pendingGrade", "_push", "_localClear")
        check(if (paused) row.opt("_leech") == true else !row.has("_leech") || row.get("_leech") == false) {
            "待办难记标签与历史不一致。"
        }
        check(row.isNull("_pendingGrade") && row.isNull("_localClear") &&
            row.contentFields() - extra == state &&
            (!row.has("_push") || row.getJSONObject("_push").contentFields() == state)) {
            "桌面阅读日志与操作排程不一致。"
        }
    }

    private fun history(db: SQLiteDatabase, main: SQLiteDatabase): Set<String> {
        db.empty("study_operations s WHERE kind='fsrs' AND NOT EXISTS " +
            "(SELECT 1 FROM review_log r WHERE r.event_id=s.event_id)")
        db.empty("anki_review_log")
        db.empty("study_operations WHERE kind IS NULL OR kind NOT IN ('reading','schedule','fsrs')")
        db.empty("study_operations s LEFT JOIN reading_log r USING(event_id) WHERE s.kind='reading' AND " +
            "(r.event_id IS NULL OR s.node_id IS NOT r.node_id OR s.reviewed_at IS NOT r.reviewed_at OR " +
            "s.undone_at IS NOT r.undone_at)")
        val unpaired = "reading_log r WHERE NOT EXISTS (SELECT 1 FROM study_operations s " +
            "WHERE s.kind='reading' AND r.event_id=s.event_id)"
        val extras = if (independent) DesktopReadingExtras(main, cards) else null
        if (extras == null) db.empty(unpaired)
        else db.each(7, "SELECT event_id,node_id,reviewed_at,action,before_state,after_state,undone_at FROM " +
            "$unpaired ORDER BY reviewed_at") { extras.mobile(it) }
        val ops = mutableListOf<JSONObject>()
        val promoted = DesktopPromotions.history(cards, trash.rows)
        check(restoredOrigins.keys.none { it in promoted }) { "回收站还原目录记录重复。" }
        val folders = promoted + restoredOrigins
        reviews.load(db, ops, deckHistory, folders)
        val pausedCards = mutableSetOf<String>()
        db.each(10, """SELECT r.event_id,r.node_id,r.reviewed_at,r.action,r.before_state,r.after_state,
            r.undone_at,s.before_state,s.after_state,s.session_id FROM reading_log r JOIN study_operations s USING(event_id)""") { r ->
            val paused = reviews.leeches.pausedBefore(r[1]!!, r[2]!!.toLong())
            if (paused) {
                check(r[6] == null && cards.getValue(r[1]!!).get("kind") == "cloze")
                pausedCards.add(r[1]!!)
            }
            val prior = JSONObject(r[7]!!)
            extras?.reading(r, prior)
            matchReading(r[4]!!, prior.toString(), paused)
            matchReading(r[5]!!, r[8]!!, paused)
            val op = JSONObject().put("id", r[0]).put("kind", "reading").put("nodeId", r[1])
                .put("reviewedAt", r[2]!!.toLong()).put("action", r[3]).put("beforeState", r[4])
                .put("afterState", r[5]).put("details", "{}").put("rating", JSONObject.NULL)
                .put("algorithmVersion", JSONObject.NULL).put("undoneAt", r[6]?.toLong() ?: JSONObject.NULL)
            check(r[0]!!.isNotBlank() && !r[0]!!.startsWith("schedule:"))
            ops.add(op)
        }
        extras?.let { source ->
            db.each(2, "SELECT node_id,after_state FROM study_operations WHERE session_id='sync-schedule-v1' AND kind='schedule'") {
                source.findExcerpt(it[0]!!, it[1]!!)
            }
        }
        val queueHistory = DesktopQueueHistory(kinds)
        db.each(7, """SELECT event_id,node_id,reviewed_at,before_state,after_state,session_id,undone_at
            FROM study_operations WHERE kind='schedule'""") { r ->
            if (extras?.consume(r) == true) {
                if (r[5] == "sync-schedule-v1") check(scheduleIds.add(r[0]!!))
                return@each
            }
            check(r[5] == "sync-schedule-v1" && r[6] == null && scheduleIds.add(r[0]!!))
            val payload = JSONObject(r[4]!!)
            val info = JSONObject(payload.get("details") as String)
            val before = JSONObject(r[3]!!)
            val after = JSONObject(payload.get("schedule") as String)
            check(r[0]!!.startsWith("schedule:"))
            if (info.get("action") == "undo" && info.has("burialOrder")) {
                queueHistory.add(r[1]!!, r[2]!!.toLong(), info, payload, before, after)
                return@each
            }
            if (info.get("action") == "queue") {
                if (info.has("burialOrder") || info.opt("operation") == "schedule") {
                    queueHistory.add(r[1]!!, r[2]!!.toLong(), info, payload, before, after)
                    return@each
                }
                check(before.length() == 5 && after.length() == 5)
                queueHistory.enrolled(r[1]!!, r[2]!!.toLong(), info.getString("groupId"))
                kinds.enrolling(r[1]!!, cards.getValue(r[1]!!))
                reviews.enroll(r[1]!!, r[2]!!.toLong(), before, after, payload, info)
                return@each
            }
            if (info.has("todoShift")) checkNotNull(extras).undo(r,payload,info)
            else extras?.laterUndo(r,info)
            check(payload.length() == 4 && payload.get("compensation") == true &&
                payload.get("localClear") === JSONObject.NULL)
            val target = info.getJSONObject("target")
            check(info.length() == 4 && info.get("category") == "operation" && info.get("action") == "undo" &&
                target.length() == 3 && target.get("kind") in setOf("reading", "fsrs"))
            for (state in listOf(before, after)) {
                check(state.length() == 5 && state.getJSONObject("reading").length() == 5)
            }
            ops.add(JSONObject().put("id", r[0]).put("kind", "schedule").put("nodeId", r[1])
                .put("reviewedAt", r[2]!!.toLong()).put("action", "undo").put("beforeState", r[3])
                .put("afterState", payload.get("schedule")).put("details", payload.get("details"))
                .put("undoneAt", JSONObject.NULL))
        }
        reviews.leeches.prepare(ops, cards, queueHistory)
        val batch = ReviewChanges.prepare(ops, pausedCards, reviews.previousModels)
        val events = batch.readings
        check(events.all { it.node in pausedCards || cards.getValue(it.node).get("kind") != "cloze" })
        reviews.replay(snapshot, batch, queueHistory, if (independent) main else null)
        // 先重建暂停时的待办队列，再从该排程逐条核对读完记录。
        val automatic = reviews.leeches.restore(cards)
        for (event in events) check(receipts.put(event.id, ReadingChanges.fingerprint(event.op)) == null)
        ReadingChanges.restore(snapshot, cards, events, queueHistory) { event ->
            folders[event.node]?.takeIf { event.time <= it.deletedAt }?.folder
        }
        extras?.verify()
        extras?.finishReplay(snapshot)
        queueHistory.verify(cards)
        return automatic
    }

    private fun schedules(db: SQLiteDatabase) {
        val remaining = cards.toMutableMap()
        db.empty("reading_state WHERE enabled NOT IN (0,1) OR eligible NOT IN (0,1) OR typeof(buried_until)<>'integer' OR " +
            "postponed_at IS NOT 0 OR reading_position IS NOT 0")
        db.each(10, """SELECT node_id,due_at,interval_ms,reps,last_read_at,folder_id,value,enabled,eligible,buried_until FROM reading_state
            LEFT JOIN settings ON key='todoOrigin:'||node_id""") { r ->
            val card = checkNotNull(remaining.remove(r[0]))
            check(r[9] == card.optLong("readingBuriedUntil", 0L).toString()) {
                "待办搁置截止时间与历史不一致。"
            }
            val enabled = if (card.getBoolean("readingEnabled")) "1" else "0"
            check(if (trash.version(card.getString("id")) != null)
                r[7] == "0" && r[8] == "0" && trash.reading(card.getString("id")) == enabled
            else r[7] == enabled && r[8] == (if (card.has("retentionSource")) "1" else enabled)) {
                "待办启用状态或入队资格与历史不一致。"
            }
            val keys = listOf("readingDueAt","readingIntervalMs","readingReps","readingLastAt","folderId")
            check(keys.indices.all { (if (card.isNull(keys[it])) null else card.get(keys[it]).toString()) == r[it+1] } &&
                JSONObject(r[6]!!).contentFields() == card.getJSONObject("readingOrigin").contentFields()) {
                "重放结果与桌面待办排程不一致。"
            }
        }
        check(remaining.isEmpty())
    }

    init {
        main.empty("review_cards WHERE algorithm IS NOT 'fsrs' OR enabled NOT IN (0,1) OR typeof(buried_until)<>'integer'")
        if (!independent) main.empty("sync_content_dirty")
        for (table in listOf("external_links",
            "sync_content_pending","anki_sources","sync_discarded_events","relation_upgrade_v48")) main.empty(table)
        // 普通导出包可能携带设备配置，只允许忽略已知本机键，不读取其值。
        val ignored = if (independent) """key NOT IN ('localArchiveHead','archiveDayStartMinutes','localBackupAt','localBackupHistory','syncSettings',
            'syncSecret','syncDeviceName','backupSettings','localRestoreGeneration')
            AND key NOT GLOB 'readingPendingGrade:*' AND key NOT GLOB 'creationUndoReading:*' AND key NOT GLOB 'cardReadingPoints:*' AND key NOT GLOB 'syncPointHistoryV1:*' AND key NOT GLOB 'syncContentAck:*' AND key NOT GLOB 'trashPromotedChildren:*' AND """ else ""
        main.empty("""settings WHERE ${ignored}key NOT IN ('syncOpIndexId','ankiTrainingContextV1','holdUpgradeV1',
            'todoAlgorithmV1','convertedRelationEventsV48','temporaryRelationRemovalsV48','libraryUpgradeV48',
            'studySettings','fontSize','theme','shortcuts',
            'studySeededV3','dailyLimitValuesV1','syncContentIndexId','syncContentSequence')
            AND key <> 'settingsLocalDeviceId' AND key NOT GLOB 'deckSyncMeta:*' AND key NOT GLOB 'deckSyncReset:*'
            AND key NOT GLOB 'todoOrigin:*' AND key NOT GLOB 'todoStart:*'""")
        if (!independent) main.each(2, "SELECT source,uses FROM local_restore_counts") { r ->
            check(Regex("[0-9a-f]{64}").matches(r[0]!!) && r[1]!!.toLong() in 1L..9007199254740991L)
            counts.put(r[0]!!, r[1]!!.toLong())
        }
        main.each(2, "SELECT id,relative_path FROM assets") { files[it[0]!!] = it[1]!!.replace(92.toChar(), '/') }
        nodes(main)
        deckHistory = DesktopDecks(main, snapshot, cards)
        studyProfiles = StudyProfiles.restore(main, snapshot)
        if (independent) main.each(1, "SELECT value FROM settings WHERE key='studySettings'") { r ->
            val local = JSONObject(r[0]!!)
            if (local.has("trashRetentionDays")) OfflineCleanup.setDays(snapshot, local.get("trashRetentionDays"))
        }
        deckProfiles = DeckProfiles.restore(main, snapshot)
        val memory = MemoryReceipts(deckHistory.events)
        main.each(1, "SELECT event_id FROM retired_memory_events ORDER BY event_id") { memory.add(it[0]) }
        retiredMemory = memory.ids
        kinds.stage(main, cards, trash)
        val automatic = history(logs, main)
        reviews.verify(main, kinds.reviewIds, trash)
        val reviewed = reviews.grades.keys.toMutableSet()
        val indexed = receipts.keys.toMutableSet()
        val changes = scheduleIds.toMutableSet()
        main.each(2, "SELECT kind,event_id FROM sync_op_stream") { r ->
            check(when (r[0]) {
                "memory", "retired" -> memory.consume(r[0], r[1])
                "review" -> reviewed.remove(r[1])
                "reading" -> indexed.remove(r[1])
                "study" -> changes.remove(r[1])
                else -> false
            })
        }
        memory.verify()
        check(indexed.isEmpty() && changes.isEmpty() && reviewed.isEmpty()) { "阅读记录与桌面同步索引不一致。" }
        schedules(main)
        // 当前标签不能代替历史评分时的状态。核对两种排程后再还原。
        DesktopTags.restore(main, cards, automatic)
        if (independent) {
            // 手动导入在确认后还原整批。缺少首次排程时不能擅自造卡或遗漏卡片。
            check(trash.rows.keys().asSequence().none { trash.unregistered(it as String) }) {
                "回收站含未建立排程的卡片，请先在桌面还原后再导入。"
            }
        } else trash.separate(snapshot, deckHistory.systemProof)
    }
}
