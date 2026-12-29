package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** 换库时先按删除前的状态核对正文和排程，再将回收站内容与学习快照分开保存。 */
internal class DesktopTrash(private val db: SQLiteDatabase, independent: Boolean = false) {
    val rows = JSONObject()
    val defaultAt: Long?

    // 桌面清空默认目录后会立即重建同编号的空目录，旧批次仅在 trash 中留痕。
    private val defaultMarker = if (independent) """t.node_id='folder:unfiled' AND t.kind='folder'
        AND t.parent_id IS NULL AND n.parent_id IS NULL AND n.deleted_at IS NULL AND t.restored_at IS NULL""" else "0"

    init {
        // 整枝删除时 trash.parent_id 记录删除根，nodes.parent_id 仍指向直接父节点。
        // 只有父节点与删除根均属于同批删除时才允许不同。真实父链另由 restorePlans 校验。
        db.rawQuery("""SELECT 1 FROM trash t LEFT JOIN nodes n ON n.id=t.node_id
            WHERE t.purged_at IS NOT NULL OR typeof(t.deleted_at)<>'integer'
            OR t.deleted_at NOT BETWEEN 0 AND 9007199254740991
            OR ((t.restored_at IS NULL)<>(n.deleted_at IS NOT NULL) AND NOT ($defaultMarker))
            OR (t.restored_at IS NOT NULL AND (typeof(t.restored_at)<>'integer'
                OR t.restored_at NOT BETWEEN t.deleted_at AND 9007199254740991))
            OR n.id IS NULL OR n.kind IS NOT t.kind OR n.title IS NOT t.title
            OR (n.parent_id IS NOT t.parent_id
                AND NOT (${if (independent) 1 else 0}=1 AND t.restored_at IS NOT NULL
                    AND n.parent_id IS 'folder:unfiled' AND EXISTS (
                        SELECT 1 FROM trash root WHERE root.node_id=t.parent_id
                        AND root.deleted_at=t.deleted_at AND root.restored_at IS NULL))
                AND NOT EXISTS (
                SELECT 1 FROM trash p JOIN trash root ON root.node_id=t.parent_id
                WHERE p.node_id=n.parent_id AND p.parent_id=root.node_id
                AND p.deleted_at=t.deleted_at AND (root.deleted_at=t.deleted_at
                    OR (${if (independent) 1 else 0}=1 AND root.node_id='folder:unfiled'
                        AND root.restored_at IS NULL AND root.deleted_at>t.deleted_at))
                AND ((p.restored_at IS NULL)=(t.restored_at IS NULL)
                    OR (${if (independent) 1 else 0}=1 AND t.restored_at IS NULL AND p.restored_at IS NOT NULL AND root.deleted_at=t.deleted_at))
                AND (root.restored_at IS NULL)=(t.restored_at IS NULL)))
            UNION ALL SELECT 1 FROM sync_content_deleted_schedule d
                LEFT JOIN nodes n ON n.id=d.node_id WHERE n.deleted_at IS NULL
            UNION ALL SELECT 1 FROM nodes n LEFT JOIN trash t ON t.node_id=n.id
                LEFT JOIN sync_content_deleted_schedule d ON d.node_id=n.id
                WHERE n.deleted_at IS NOT NULL AND (t.node_id IS NULL OR d.node_id IS NULL)
            LIMIT 1""", null).use { check(!it.moveToFirst()) { invalid } }
        defaultAt = if (!independent) null else db.rawQuery(
            "SELECT t.deleted_at FROM trash t JOIN nodes n ON n.id=t.node_id WHERE $defaultMarker", null
        ).use { if (it.moveToFirst()) it.getString(0).toLong() else null }
    }

    fun version(id: String): String? = rows.optJSONObject(id)?.getString("version")
    fun reading(id: String): String? = rows.getJSONObject(id).opt("reading") as? String
    fun unregistered(id: String) = rows.has(id) && reading(id) == null && rows.getJSONObject(id).get("kind") != "folder"

    fun beforeDeletion(versions: List<ContentChecks.Version>, expand: (String, JSONArray) -> String,
                       offline: Set<String>? = null): List<ContentChecks.Version> {
        if (versions.none { it.value == null }) {
            db.rawQuery("SELECT 1 FROM nodes WHERE deleted_at IS NOT NULL LIMIT 1", null).use {
                check(!it.moveToFirst()) { invalid }
            }
            return versions
        }
        val deleted = ContentChecks.heads(versions).filter { it.value == null }.associateBy { it.node }.toMutableMap()
        val known = versions.associateBy { it.id }
        val visible = versions.filterTo(mutableListOf()) { it.value != null }
        check(versions.size == visible.size + deleted.size) { invalid }
        db.rawQuery("""SELECT n.id,t.deleted_at,n.kind,n.parent_id,n.title,n.position,n.priority,n.content,
            n.content_objects,n.answer,n.answer_objects,d.reading,s.value,l.version_id,l.applied_version_id,d.review
            FROM nodes n JOIN trash t ON t.node_id=n.id JOIN sync_content_deleted_schedule d ON d.node_id=n.id
            LEFT JOIN settings s ON s.key='todoStart:'||n.id LEFT JOIN sync_content_local l ON l.node_id=n.id
            WHERE n.deleted_at IS NOT NULL AND n.source_id IS NULL AND n.anchor IS NULL
            AND (d.review IS NULL OR d.review IN (0,1)) AND (d.reading IS NULL OR d.reading IN (0,1))""", null).use { r ->
            while (r.moveToNext()) {
                val id = r.getString(0)
                val head = checkNotNull(deleted.remove(id)) { invalid }
                val kind = r.getString(2)
                check(kind in setOf("topic", "folder", "cloze", "material") && head.parents.size <= 1 &&
                    (if (offline?.contains(id) == true) head.id == "offline-delete:$id"
                     else head.id == r.getString(13) &&
                         ((offline != null && r.isNull(14)) || head.id == r.getString(14)))) { invalid }
                val row = JSONObject().put("version", head.id).put("deletedAt", r.getString(1).toLong())
                    .put("kind", kind).put("parentId", if (r.isNull(3)) JSONObject.NULL else r.getString(3))
                check(r.isNull(11) == r.isNull(12) && (kind != "folder" || r.isNull(11))) { invalid }
                val seed = if (r.isNull(12)) null else JSONObject(r.getString(12)).also {
                    TodoStartChecks.validateSeed(it.contentFields() + ("origin" to it.getJSONObject("origin").contentFields()))
                    row.put("reading", r.getString(11)).put("seed", it)
                }
                check((kind == "cloze") == !r.isNull(15)) { invalid }
                if (!r.isNull(15)) row.put("review", r.getString(15))
                if (head.parents.isEmpty()) row.put("hasLiveParent", false)
                rows.put(id, row)
                if (head.parents.isNotEmpty()) {
                    check(known.getValue(head.parents.single()).value != null) { invalid }
                    continue
                }
                // 首次同步前删除时没有旧正文版本。按库内节点、附件对象和首次排程构建只读投影。
                val value = JSONObject().put("kind", kind).put("parentId", row.get("parentId"))
                    .put("sourceId", JSONObject.NULL).put("anchor", JSONObject.NULL).put("title", r.getString(4))
                    .put("position", r.getString(5).toLong()).put("priority", if (r.isNull(6)) 5 else r.getString(6).toInt())
                    .put("priorityScale", SyncProtocol.ASCENDING)
                    .put("content", expand(r.getString(7), JSONArray(r.getString(8))))
                    .put("answer", expand(r.getString(9), JSONArray(r.getString(10))))
                if (seed != null) value.put("todoStart", seed)
                val fields = JSONObject().put("value", value).contentFields()["value"] as Map<*, *>
                check((fields["priority"] as Int) in 0..10 && r.getString(5).toLong() in -9007199254740991L..9007199254740991L)
                visible.add(head.copy(value = fields))
            }
        }
        check(deleted.isEmpty()) { invalid }
        if (offline == null) db.rawQuery("""SELECT t.node_id,t.parent_id FROM trash t
            JOIN trash p ON p.node_id=t.parent_id AND p.deleted_at=t.deleted_at
            WHERE t.restored_at IS NULL AND p.restored_at IS NULL AND t.node_id<>t.parent_id""", null).use { r ->
            while (r.moveToNext()) rows.getJSONObject(r.getString(0)).put("trashBatchRoot", r.getString(1))
        }
        if (offline != null) db.rawQuery("""SELECT t.node_id,t.parent_id FROM trash t
            JOIN nodes n ON n.id=t.node_id JOIN trash p ON p.node_id=n.parent_id
            WHERE t.restored_at IS NULL AND p.restored_at IS NOT NULL
            AND t.parent_id<>n.parent_id""", null).use { r ->
            while (r.moveToNext()) rows.getJSONObject(r.getString(0)).put("trashBatchRoot", r.getString(1))
        }
        // 默认目录复用同一行，多次清空会改写根的时间。用同批子级指向默认目录的事实识别旧枝。
        if (defaultAt != null) db.rawQuery("""SELECT DISTINCT n.parent_id FROM trash t
            JOIN nodes n ON n.id=t.node_id JOIN nodes parent ON n.parent_id=parent.id
            WHERE t.restored_at IS NULL AND t.parent_id='folder:unfiled' AND parent.deleted_at IS NOT NULL
            AND parent.parent_id='folder:unfiled'""", null).use { r ->
            while (r.moveToNext()) rows.getJSONObject(r.getString(0)).put("trashDefaultBranch", true)
        }
        for (head in ContentChecks.heads(visible)) {
            val value = checkNotNull(head.value)
            if (!rows.has(head.node)) {
                check(!rows.has(value["parentId"] as? String ?: "") && !rows.has(value["sourceId"] as? String ?: "")) { invalid }
            } else if (unregistered(head.node)) {
                rows.getJSONObject(head.node).put("card", JSONObject().apply {
                    put("id", head.node)
                    for (key in listOf("title", "content", "answer", "priority", "position", "kind")) put(key, value[key])
                })
            }
        }
        return visible
    }

    fun separate(snapshot: JSONObject, system: JSONObject) {
        if (rows.length() == 0) return
        for (key in listOf("relations", "prerequisites")) {
            val edges = snapshot.getJSONArray(key)
            for (i in 0 until edges.length()) {
                val edge = edges.getJSONObject(i)
                check(listOf("parentId", "childId", "sourceId", "dependentId", "prerequisiteId").none {
                    rows.has(edge.optString(it))
                }) { invalid }
            }
        }
        for (key in listOf("cards", "folders")) {
            val all = snapshot.optJSONArray(key) ?: continue
            val active = JSONArray()
            for (i in 0 until all.length()) {
                val item = all.getJSONObject(i)
                val row = rows.optJSONObject(item.getString("id"))
                if (row == null) {
                    active.put(item)
                    continue
                }
                if (row.get("kind") == "material") {
                    val id = item.getString("id")
                    check(!system.getJSONObject("system_card_parent").has(id) && item.isNull("systemParentId")) { invalid }
                    row.put("owner", checkNotNull(system.getJSONObject("system_card").remove(id)))
                }
                row.put("card", item)
            }
            snapshot.put(key, active)
        }
    }

    fun review(id: String) = rows.optJSONObject(id)?.opt("review") as? String

    companion object {
        fun reinstate(binding: JSONObject, recovered: List<ContentChecks.Plan>) {
            val trash = binding.getJSONObject("trash")
            for (plan in recovered) {
                val id = plan.head.node
                val row = trash.remove(id) as JSONObject
                if (row.has("owner")) {
                    val owners = binding.getJSONObject("systemTree").getJSONObject("system_card")
                    check(!owners.has(id)) { invalid }
                    owners.put(id, row.getJSONObject("owner"))
                }
            }
            if (trash.length() == 0) binding.remove("trash")
        }

        private const val invalid = "回收站记录与原卡或删除状态不一致，已停止换库。"

        // 只接受本次换库已核对的删除版本，普通同步遇到未知删除仍按原规则中止。
        fun active(heads: List<ContentChecks.Version>, trash: JSONObject?, local: Set<String>,
                   known: Map<String, ContentChecks.Version>): List<ContentChecks.Version> {
            if (trash == null) return heads
            var found = 0
            val active = heads.filter { head ->
                val row = trash.optJSONObject(head.node) ?: return@filter true
                found++
                val base = row.getString("version")
                val old = checkNotNull(known[base]) { invalid }
                check(old.node == head.node && old.value == null && head.node !in local &&
                    (head.id == base || head.value != null && head.parents == listOf(base))) { invalid }
                head.id != base
            }
            check(found == trash.length()) { invalid }
            return active
        }

        fun recover(head: ContentChecks.Version, row: JSONObject, folder: String?, stillDeleted: Set<String>): ContentChecks.Plan {
            val value = checkNotNull(head.value)
            val card = row.getJSONObject("card")
            val directory = row.get("kind") == "folder"
            val keys = if (directory) listOf("title", "position") else listOf("title", "position", "content", "answer", "priority")
            // 桌面单独还原子项时，原父级仍是换库时核对过的删除版本，子项只能回到默认目录。
            val previous = row.contentFields()["parentId"]
            val home = "folder:unfiled"
            val savedParent = card.opt("parentId") as? String ?: if (directory) null else card.opt("folderId") as? String
            val fallback = previous == savedParent && previous is String && previous in stillDeleted && value["parentId"] == home
            check((value["parentId"] == previous || fallback) && value["kind"] == row.get("kind") &&
                value["sourceId"] == null && value["anchor"] == null && card.get("id") == head.node &&
                keys.all { card.get(it).toString() == value[it].toString() }) { invalid }
            if (directory) {
                check(value["content"] == "" && value["answer"] == "") { invalid }
            } else {
                val start = value["todoStart"] as Map<*, *>
                val seed = row.getJSONObject("seed")
                check((if (fallback) folder == home else card.get("folderId") == folder) && start["due"] == seed.get("due") &&
                    start["origin"] == seed.getJSONObject("origin").contentFields()) { invalid }
            }
            val restored = if (fallback) JSONObject(card.toString()).apply {
                if (directory) put("parentId", home)
                else put("parentId", JSONObject.NULL).put("folderId", home)
            } else card
            return ContentChecks.Plan(head, false, true, folder, restored.toString())
        }
    }
}

