package com.incremental.reading

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private val legacyDeviceId = Regex("android-[0-9a-f]{8}")

/** 普通同步沿用原有编号。配对和已绑定的资料库使用持久化的完整 UUID。 */
internal fun JSONObject.pairingId(): String {
    val device = get("deviceId") as String
    val id = if (legacyDeviceId.matches(device)) get("pairingId") as String else device
    check(UUID.fromString(id).toString() == id && (!has("pairingId") || get("pairingId") == id)) {
        "设备配对编号不一致，请核对同步配置。"
    }
    return id
}

/**
 * 本地离线 SQLite 存储：保存牌组/卡片/关系/先修/复习状态快照、幂等 op 日志与同步配置。
 */
class Db(context: Context) : SQLiteOpenHelper(context, "library.sqlite", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS kv_store(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS review_log(event_id TEXT PRIMARY KEY, node_id TEXT, reviewed_at INTEGER, rating INTEGER," +
                "algorithm_version TEXT, before_state TEXT, after_state TEXT, details TEXT, undone_at INTEGER)"
        )
        db.execSQL("CREATE TABLE IF NOT EXISTS sync_pending(event_id TEXT PRIMARY KEY, op TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    fun getKv(key: String): String? {
        readableDatabase.rawQuery("SELECT value FROM kv_store WHERE key=?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun setKv(key: String, value: String) {
        val cv = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        check(writableDatabase.insertWithOnConflict("kv_store", null, cv, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
    }

    fun loadSnapshot(): String {
        val existing = getKv("library_snapshot")
        if (!existing.isNullOrBlank()) return existing
        val init = JSONObject().apply {
            put("decks", JSONArray().put(
                JSONObject().put("id", "review-deck:default").put("parentId", JSONObject.NULL).put("title", "默认牌组").put("position", -999999)
            ))
            put("cards", JSONArray())
            put("priorityScale", SyncProtocol.ASCENDING)
            put("relations", JSONArray())
            put("prerequisites", JSONArray())
        }
        val text = init.toString()
        setKv("library_snapshot", text)
        return text
    }

    fun saveSnapshot(json: String) {
        setKv("library_snapshot", json)
    }

    // 待发事件、复习日志与快照必须一起提交，任意一条失败就回滚整次评价。
    private fun changeStudy(snapshot: String, change: (SQLiteDatabase) -> Unit): Boolean {
        return try {
            val database = writableDatabase
            database.beginTransaction()
            try {
                change(database)
                val values = ContentValues().apply {
                    put("key", "library_snapshot")
                    put("value", snapshot)
                }
                check(database.insertWithOnConflict("kv_store", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun commitStudy(snapshot: String, events: JSONArray, kind: String): Boolean = changeStudy(snapshot) { database ->
        check(events.length() > 0)
        for (i in 0 until events.length()) {
            val op = events.getJSONObject(i)
            val id = op.getString("id")
            check(id.isNotBlank() && op.getString("kind") == kind)
            val values = ContentValues().apply {
                put("event_id", id)
                put("op", op.toString())
            }
            database.insertOrThrow("sync_pending", null, values)
            if (kind == "fsrs") check(recordReviewOp(op))
        }
    }

    // 任何一条已发出的评价都不能再靠还原旧快照撤回。
    fun undoStudy(snapshot: String, ids: JSONArray, kind: String): Boolean = changeStudy(snapshot) { database ->
        check(ids.length() > 0)
        for (i in 0 until ids.length()) {
            val args = arrayOf(ids.getString(i))
            database.rawQuery("SELECT op FROM sync_pending WHERE event_id=?", args).use { cursor ->
                check(cursor.moveToFirst() && JSONObject(cursor.getString(0)).getString("kind") == kind)
            }
            check(database.delete("sync_pending", "event_id=?", args) == 1)
            if (kind == "fsrs") check(database.delete("review_log", "event_id=?", args) == 1)
        }
    }


    fun queueOp(opJson: String) {
        val op = JSONObject(opJson)
        val id = op.optString("id", UUID.randomUUID().toString())
        val cv = ContentValues().apply {
            put("event_id", id)
            put("op", opJson)
        }
        writableDatabase.insertWithOnConflict("sync_pending", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        recordReviewOp(op)
    }

    fun recordReviewOp(op: JSONObject): Boolean {
        if (op.optString("kind") != "fsrs") return false
        val cv = ContentValues().apply {
            put("event_id", op.getString("id"))
            put("node_id", op.optString("nodeId"))
            put("reviewed_at", op.optLong("reviewedAt"))
            put("rating", op.optInt("rating", 1))
            put("algorithm_version", op.optString("algorithmVersion", "ts-fsrs/6.0.0:FSRS-6"))
            put("before_state", op.optString("beforeState", "null"))
            put("after_state", op.optString("afterState", "null"))
            put("details", op.optString("details", "{}"))
            if (op.isNull("undoneAt")) putNull("undone_at") else put("undone_at", op.optLong("undoneAt"))
        }
        return writableDatabase.insertWithOnConflict("review_log", null, cv, SQLiteDatabase.CONFLICT_IGNORE) > 0L
    }

    // 仅允许同一张卡的原始评价首次变为已撤销。任何字段不一致都会回滚快照和收据。
    private fun markReviewUndone(grade: JSONObject) {
        val values = ContentValues().apply { put("undone_at", grade.getLong("undoneAt")) }
        val args = arrayOf("id", "nodeId", "reviewedAt", "rating", "algorithmVersion", "beforeState",
            "afterState", "details").map { grade.get(it).toString() }.toTypedArray()
        val rows = writableDatabase.update("review_log", values,
            "event_id=? AND node_id=? AND reviewed_at=? AND rating=? AND algorithm_version=? AND " +
                "before_state=? AND after_state=? AND details=? AND undone_at IS NULL", args)
        check(rows == 1) { "本机复习日志与撤销凭据不一致，已停止同步。" }
    }

    internal fun syncPriorityScale(): String = SyncProtocol.priorityScale(JSONObject(loadSnapshot()))

    fun knownOpIds(): Set<String> {
        val ids = mutableSetOf<String>()
        readableDatabase.rawQuery("SELECT event_id FROM review_log", null).use { c ->
            while (c.moveToNext()) ids.add(c.getString(0))
        }
        readableDatabase.rawQuery("SELECT key FROM kv_store WHERE key GLOB 'seen:schedule:*'", null).use { c ->
            while (c.moveToNext()) ids.add(c.getString(0).removePrefix("seen:"))
        }
        val reading = JSONObject(loadSnapshot()).optJSONArray("readingLogs")
        if (reading != null) for (i in 0 until reading.length()) {
            val event = reading.getJSONObject(i)
            if (event.optString("action") in setOf("read", "later")) ids.add(event.getString("eventId"))
        }
        return ids
    }

    fun pendingOps(): List<Pair<String, JSONObject>> {
        val list = mutableListOf<Pair<String, JSONObject>>()
        readableDatabase.rawQuery("SELECT event_id, op FROM sync_pending", null).use { c ->
            while (c.moveToNext()) list.add(c.getString(0) to JSONObject(c.getString(1)))
        }
        return list
    }

    internal data class PreparedContent(val snapshot: String, val bases: String?, val plans: List<ContentChecks.Plan>,
        val uploads: List<AttachmentUpload> = emptyList())

    internal fun prepareContent(
        versions: List<ContentChecks.Version>, allowUploads: Boolean = false, ensureAsset: ((String) -> Unit)? = null
    ): PreparedContent {
        val snapshot = loadSnapshot()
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
        val bases = getKv("content_heads")
        val confirmed = JSONObject(bases ?: "{}").contentFields()
        val uploads = if (allowUploads) AttachmentUpload.pending(versions, local, confirmed) else emptyList()
        // 只在校验副本中还原待上传字段，保留其余位置、属性和全库冲突检查。
        if (uploads.isNotEmpty()) {
            val sending = uploads.mapTo(hashSetOf()) { it.node }
            val referenced = versions.asSequence().mapNotNull { it.value?.get("sourceId") as? String }.toSet()
            check(sending.none { it in referenced }) {
                "附件改动可能影响摘录来源，请在桌面核对。"
            }
            val known = versions.associateBy { it.id }
            for (item in uploads) {
                val before = checkNotNull(known.getValue(item.parent).value)
                local[item.node] = local.getValue(item.node).entries.associate { it.key to it.value } +
                    mapOf("content" to before["content"], "answer" to before["answer"])
            }
        }
        val binding = getKv("desktop_restore")
        val plans = ContentChecks.plan(versions, local, confirmed, restored = binding != null,
            trash = binding?.let { JSONObject(it).optJSONObject("trash") },
            ensureAsset = ensureAsset)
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
        return PreparedContent(snapshot, bases, plans, uploads)
    }

    private fun applyReadings(root: JSONObject, cards: Map<String, JSONObject>, batch: ReviewChanges.Batch) {
        ReadingChanges.apply(root, cards, batch.readings) { id -> getKv("readingFact:" + id) }
    }

    // 网络发送不可回滚。先在独立快照上检查排程连续性，提交时仍在事务内重新检查。
    internal fun checkBeforePush(prepared: PreparedContent, batch: ReviewChanges.Batch) {
        check(loadSnapshot() == prepared.snapshot && getKv("content_heads") == prepared.bases) {
            "同步期间本机数据已变化，请重试。"
        }
        if (batch.enrollments.isEmpty() && batch.undos.isEmpty() && batch.grades.isEmpty() && batch.readings.isEmpty()) return
        val root = JSONObject(prepared.snapshot)
        val rows = root.getJSONArray("cards")
        val cards = (0 until rows.length()).map { rows.getJSONObject(it) }.associateByTo(linkedMapOf()) { it.getString("id") }
        NewCards.add(root, cards, prepared.plans)
        applyReadings(root, cards, batch)
        applyReviews(root, cards, batch, getKv("desktop_restore") != null)
    }

    private fun applyReviews(root: JSONObject, cards: Map<String, JSONObject>, batch: ReviewChanges.Batch,
                             restored: Boolean): Set<String> {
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
    internal fun commitSync(pending: List<Pair<String, JSONObject>>, prepared: PreparedContent,
                            ops: List<JSONObject>, clearPending: Boolean, profiles: RestoredSettings? = null) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            check(loadSnapshot() == prepared.snapshot && getKv("content_heads") == prepared.bases &&
                pendingOps().size == pending.size) { "同步期间本机数据已变化，请重试。" }
            for ((id, sent) in pending) {
                db.rawQuery("SELECT op FROM sync_pending WHERE event_id=?", arrayOf(id)).use { row ->
                    check(row.moveToFirst() && JSONObject(row.getString(0)).toString() == sent.toString()) {
                        "同步期间待发记录已变更，请重试。"
                    }
                }
                if (sent.opt("kind") == "reading") setKv("readingFact:" + id, ReadingChanges.fingerprint(sent))
                if (clearPending) check(db.delete("sync_pending", "event_id=?", arrayOf(id)) == 1)
            }
            check(prepared.uploads.isEmpty())
            val heads = JSONObject()
            for (plan in prepared.plans) heads.put(plan.head.node, plan.head.id)
            setKv("content_heads", heads.toString())
            val updates = prepared.plans.filter { it.update || it.insert }
            if (updates.isNotEmpty() || ops.isNotEmpty() || profiles != null) mergeSyncedData(updates, ops, profiles)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun loadSyncConfig(): JSONObject {
        fun read() = getKv("sync_config")?.let { JSONObject(it) }
        fun needsId(cfg: JSONObject) = legacyDeviceId.matches(cfg.optString("deviceId")) && !cfg.has("pairingId")
        read()?.let { if (!needsId(it)) return it }
        // 持写锁后重读，避免两个首次打开同时生成不同的配对编号。
        val sql = writableDatabase
        sql.beginTransaction()
        try {
            val current = read()
            val cfg = current ?: newSyncConfig()
            if (current == null || needsId(cfg)) {
                if (current != null) cfg.put("pairingId", UUID.randomUUID().toString())
                saveSyncConfig(cfg)
            }
            sql.setTransactionSuccessful()
            return cfg
        } finally {
            sql.endTransaction()
        }
    }

    private fun newSyncConfig() = JSONObject().apply {
        put("deviceId", UUID.randomUUID().toString())
        put("deviceName", "安卓手机")
        put("enabled", false)
        put("port", 38641)
        put("passphrase", "")
        put("peers", JSONArray())
        put("connected", false)
        put("lastOk", 0L)
        put("pulled", 0)
        put("pushed", 0)
        put("conflicts", 0)
        put("failures", 0)
    }

    fun saveSyncConfig(cfg: JSONObject) {
        setKv("sync_config", cfg.toString())
    }

    /** 将同步拉取到的内容版本与操作归并进本地离线快照。 */
    private fun mergeSyncedData(updates: List<ContentChecks.Plan>, ops: List<JSONObject>, profiles: RestoredSettings?) {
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
        for (plan in updates) {
            if (plan.insert || plan.head.node in folderUpdates) continue
            val card = cardsById.getValue(plan.head.node)
            val value = checkNotNull(plan.head.value)
            for (field in listOf("title", "content", "answer")) card.put(field, value[field])
            if (value["sourceId"] != null) {
                card.put("sourceId", value["sourceId"])
                card.put("anchor", (value["anchor"] as? SourceAnchor)?.snapshot() ?: JSONObject.NULL)
            }
            val revision = card.get("revision")
            check(revision is Int && revision in 1 until Int.MAX_VALUE)
            card.put("revision", revision + 1)
        }

        val batch = ReviewChanges.prepare(if (restored == null) ops else ops.filterNot(SystemTree::handles))
        applyReadings(root, cardsById, batch)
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
        for (change in batch.enrollments + batch.undos.map { it.change }) {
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
}

