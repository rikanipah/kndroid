package com.incremental.reading

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** 仅处理已从关系库完整导出的快照操作。按稳定 id 更新变化行，不能重排历史引用的 nid。 */
internal object ScaleSnapshotWrite {
    private fun rows(root: JSONObject, key: String): Map<String, JSONObject> {
        val items = root.optJSONArray(key) ?: return emptyMap()
        val result = HashMap<String, JSONObject>()
        for (i in 0 until items.length()) {
            val row = items.getJSONObject(i)
            val id = row.getString("id")
            check(id.isNotBlank() && result.put(id, row) == null) { "快照编号无效或重复。" }
        }
        return result
    }

    private fun JSONObject.text(key: String) = if (isNull(key)) null else getString(key)

    private fun putCard(sql: SQLiteDatabase, card: JSONObject, old: JSONObject?, clear: Boolean) {
        val id = card.getString("id")
        val title = card.optString("title")
        val content = card.optString("content")
        val answer = card.optString("answer")
        val extra = JSONObject(ScaleStore.cardExtraJson(card))
        val existing = ScaleStore.scalarLong(sql, "SELECT nid FROM scale_nodes WHERE id=?", arrayOf(id))
        check((old != null) == (existing > 0)) { "卡片已变化，请刷新。" }
        if (existing > 0) {
            val previous = sql.compileStatement("SELECT extra_json FROM scale_nodes WHERE nid=?").use {
                it.bindLong(1, existing)
                JSONObject(it.simpleQueryForString() ?: "{}")
            }
            val managed = setOf("state", "fsrsState", "stage", "holdSource", "readingPoints", "anchor",
                "sourceId", "systemPosition", "readingOrigin", "readingPendingGrade", "readingLastAt",
                "readingReps", "readingIntervalMs", "readingPosition", "contentUpdatedAt")
            for (key in previous.keys()) {
                if (key in managed || extra.has(key)) continue
                if (clear && key in setOf("readingAlgorithmDue", "readingLastAction", "readingEligible")) continue
                extra.put(key, previous.get(key))
            }
        }
        val text = extra.toString()
        val (stage, dayLearning) = ScaleStore.extractReviewStageAndDayLearning(text)
        val values = ContentValues().apply {
            put("id", id)
            put("kind", card.getString("kind"))
            put("parent_id", card.text("parentId"))
            put("folder_id", card.text("folderId"))
            put("deck_id", card.text("deckId"))
            put("system_folder_id", card.text("systemFolderId"))
            put("system_parent_id", card.text("systemParentId"))
            put("title", title)
            put("content", content)
            put("answer", answer)
            put("position", card.optLong("position"))
            put("priority", card.optInt("priority"))
            put("updated_at", card.optLong("updatedAt", System.currentTimeMillis()))
            put("created_at", card.text("createdAt"))
            put("revision", card.optLong("revision", 1L))
            put("review_enabled", card.optBoolean("enabled", false))
            put("review_due_at", card.optLong("dueAt", 0L))
            put("reading_enabled", card.optBoolean("readingEnabled", true))
            put("reading_due_at", card.optLong("readingDueAt", 0L))
            put("reading_buried_until", card.optLong("readingBuriedUntil", 0L))
            put("review_buried_until", card.optLong("buriedUntil", 0L))
            put("hold", !card.isNull("retentionSource"))
            put("review_stage", stage)
            put("day_learning", dayLearning)
            put("extra_json", text)
        }
        val nid = if (existing == 0L) sql.insertOrThrow("scale_nodes", null, values) else {
            check(sql.update("scale_nodes", values, "id=?", arrayOf(id)) == 1)
            existing
        }
        if (existing == 0L) {
            for (table in listOf("hist.hist_review_log", "hist.hist_reading_log"))
                sql.execSQL("UPDATE $table SET nid=? WHERE node_id=?", arrayOf<Any>(nid, id))
        }
        sql.delete("scale_node_tags", "nid=?", arrayOf(nid.toString()))
        val tags = card.optJSONArray("tags") ?: JSONArray()
        for (i in 0 until tags.length()) sql.execSQL(
            "INSERT OR IGNORE INTO scale_node_tags(nid,tag) VALUES(?,?)", arrayOf<Any>(nid, tags.getString(i))
        )
        if (old == null || old.text("title") != title || old.text("content") != content || old.text("answer") != answer) {
            ScaleStore.deleteFtsRow(sql, nid)
            if (content.length + answer.length > ScaleSchema.GIANT_CARD_CHARS) {
                sql.execSQL("INSERT OR REPLACE INTO fts.fts_unindexed(nid,reason,queued_at) VALUES(?,'giant',?)",
                    arrayOf<Any>(nid, System.currentTimeMillis()))
            } else {
                ScaleStore.upsertFtsRow(sql, nid, title, content, answer)
                sql.delete("fts.fts_unindexed", "nid=?", arrayOf(nid.toString()))
            }
        }
    }

    private fun applyRows(db: Db, sql: SQLiteDatabase, before: JSONObject, after: JSONObject, clearId: String?) {
        val old = rows(before, "cards")
        val next = rows(after, "cards")
        check(old.size.toLong() == ScaleStore.scalarLong(sql, "SELECT COUNT(*) FROM scale_nodes")) { "关系库导出不完整。" }
        var changed = false
        for ((id, card) in next) {
            val previous = old[id]
            if (previous != null && previous.toString() == card.toString()) continue
            putCard(sql, card, previous, clearId == id)
            changed = true
        }
        for (id in old.keys - next.keys) {
            val nid = ScaleStore.scalarLong(sql, "SELECT nid FROM scale_nodes WHERE id=?", arrayOf(id))
            check(nid > 0)
            ScaleStore.deleteFtsRow(sql, nid)
            sql.delete("fts.fts_unindexed", "nid=?", arrayOf(nid.toString()))
            sql.delete("scale_node_tags", "nid=?", arrayOf(nid.toString()))
            sql.delete("scale_node_edges", "src_nid=? OR dst_nid=?", arrayOf(nid.toString(), nid.toString()))
            for (table in listOf("hist.hist_review_log", "hist.hist_reading_log"))
                sql.execSQL("UPDATE $table SET nid=0 WHERE nid=? AND node_id=?", arrayOf<Any>(nid, id))
            check(sql.delete("scale_nodes", "id=?", arrayOf(id)) == 1)
            changed = true
        }
        for ((key, zone) in listOf("folders" to "todo", "decks" to "review", "systemFolders" to "system")) {
            val prior = rows(before, key)
            val current = rows(after, key)
            for (id in prior.keys - current.keys) sql.delete("scale_containers", "id=? AND zone=?", arrayOf(id, zone))
            for ((id, row) in current) {
                if (prior[id]?.toString() == row.toString()) continue
                val cv = ContentValues().apply {
                    put("id", id)
                    put("zone", zone)
                    put("parent_id", row.text("parentId"))
                    put("title", row.getString("title"))
                    put("position", row.optLong("position"))
                }
                if (sql.update("scale_containers", cv, "id=? AND zone=?", arrayOf(id, zone)) == 0)
                    sql.insertOrThrow("scale_containers", null, cv)
            }
        }
        if (changed) ScaleStore.rebuildContainerCounts(sql)
        if (listOf("relations", "prerequisites").any { before.optJSONArray(it).toString() != after.optJSONArray(it).toString() }) {
            sql.delete("scale_meta", "key=?", arrayOf(ScaleStore.META_EDGES_SIG))
            ScaleStore.ensureEdgesImported(db, sql)
        }
    }

    fun commit(db: Db, base: String, json: String, mode: String, id: String) {
        val sql = db.writableDatabase
        ScaleSchema.ensureAttached(sql)
        sql.beginTransaction()
        try {
            check(base.isNotEmpty() && ScaleStore.exportDb(db) == base) { "资料库已变化，请刷新后重试。" }
            val before = JSONObject(base)
            val after = JSONObject(json)
            after.getJSONArray("cards")
            for (key in listOf("folders", "decks", "systemFolders", "relations", "prerequisites")) {
                if (before.has(key)) after.getJSONArray(key)
            }
            when (mode) {
                "edit" -> {
                    db.saveSnapshot(base)
                    FileHistory.edit(db, id, json)
                }
                "holds" -> check(db.commitStudy(json, JSONArray(id), "schedule")) { "批量留存写入失败，已保留原状。" }
                "profiles" -> db.commitProfiles(json)
                "clear" -> {
                    check(rows(after, "cards").containsKey(id))
                    db.clearCardAlgorithm(json, id)
                    sql.delete("hist.hist_review_log", "node_id=?", arrayOf(id))
                    sql.delete("hist.hist_reading_log", "node_id=?", arrayOf(id))
                }
                "save" -> db.saveSnapshot(json)
                else -> error("无效的快照操作。")
            }
            applyRows(db, sql, before, after, if (mode == "clear") id else null)
            val saved = checkNotNull(db.getKv("library_snapshot"))
            val sig = "${ScaleStore.SNAPSHOT_SIG_VERSION}:${saved.length}:${saved.hashCode()}"
            sql.execSQL("UPDATE scale_meta SET value=? WHERE key=? AND value<>?",
                arrayOf(sig, ScaleStore.META_SNAPSHOT_SIG, ScaleStore.STREAM_SIG))
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
        }
    }
}
