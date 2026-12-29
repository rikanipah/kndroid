package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** 体系目录、卡片归属和直属父卡分别记录最新事件。子卡继承父卡所在目录，断开后回到自己的归属。 */
internal class SystemTree(private val proof: JSONObject = emptyProof()) {
    companion object {
        const val standard = "system-folder:default"
        private const val folders = "system_folder"
        private const val members = "system_card"
        private const val parents = "system_card_parent"
        private val scopes = setOf(folders, members, parents)
        fun handles(op: JSONObject) = op.opt("kind") == "memory" && op.opt("action") in scopes
        private fun emptyProof() = JSONObject().apply { for (scope in scopes) put(scope, JSONObject()) }
        private fun keys(obj: JSONObject) = obj.keys().asSequence().map { it as String }.toSet()
        private fun number(v: Any): Long {
            check(v is Int || v is Long)
            return (v as Number).toLong().also { check(it in -9007199254740991L..9007199254740991L) }
        }

        fun checkLocal(root: JSONObject, binding: JSONObject) {
            if (binding.has("systemTree")) SystemTree(binding.getJSONObject("systemTree")).project(root, false)
        }

        // 与桌面 ensureSystemCard 一致。未移动的新提取卡沿用节点位置，再用同批事件覆盖。
        fun seed(binding: JSONObject, cards: Collection<JSONObject>): Boolean {
            if (!binding.has("systemTree")) return false
            val tree = SystemTree(binding.getJSONObject("systemTree"))
            var changed = false
            for (card in cards) {
                if (card.get("kind") != "material") continue
                val id = card.getString("id")
                val position = number(card.get("position"))
                check(!tree.owners.has(id) && !tree.links.has(id) && !tree.dirs.has(id) &&
                    card.isNull("systemFolderId") && card.isNull("systemParentId")) { "新增提取卡已有体系记录。" }
                tree.owners.put(id, tree.prior(JSONObject().put("containerId", standard).put("position", position)))
                card.put("systemFolderId", standard).put("systemParentId", JSONObject.NULL).put("systemPosition", position)
                changed = true
            }
            return changed
        }

        fun merge(changes: List<JSONObject>, root: JSONObject, binding: JSONObject): Boolean {
            if (changes.isEmpty()) return false
            check(binding.has("systemTree")) { "缺少体系树原始凭据，已停止同步。" }
            checkLocal(root, binding)
            val next = SystemTree(JSONObject(binding.getJSONObject("systemTree").toString()))
            for (op in changes.sortedWith(compareBy<JSONObject> { it.getLong("reviewedAt") }.thenBy { it.getString("id") })) {
                val edge = JSONObject(op.get("afterState") as String)
                val scope = edge.get("scope") as String
                val id = edge.get("a") as String
                check(handles(op) && edge.length() == 5 && scope == op.get("action") && id == op.get("nodeId") &&
                    op.get("undoneAt") === JSONObject.NULL && op.get("beforeState") == "{}" && op.get("details") == "{}")
                next.record(scope, id, edge.get("b") as String, edge.get("state") as String,
                    edge.getJSONObject("payload"), number(op.get("reviewedAt")), op.get("id") as String)
            }
            next.verifyDepartures(root, binding.getJSONObject("systemTree"))
            next.project(root, true)
            binding.put("systemTree", next.proof)
            for (op in changes) binding.getJSONArray("deckEvents").put(op.get("id"))
            return true
        }
    }

    fun verifiedProof(root: JSONObject): JSONObject {
        project(root, false)
        return proof
    }

    private val dirs = proof.getJSONObject(folders)
    private val owners = proof.getJSONObject(members)
    private val links = proof.getJSONObject(parents)
    private fun folder(id: String) = id.startsWith("system-folder:") && id.length > 14
    private fun prior(payload: JSONObject) = payload.put("at", -1).put("event", "")

    fun record(scope: String, a: String, b: String, state: String, payload: JSONObject, at: Long, event: String) {
        check(at in 0L..9007199254740991L && a.isNotBlank())
        val group = proof.getJSONObject(scope)
        val old = group.optJSONObject(a)
        check(old == null || at > old.getLong("at") || at == old.getLong("at") && event > old.getString("event")) {
            "体系事件已过期或重复。"
        }
        val row = JSONObject()
        val raw = when (scope) {
            folders -> {
                check(folder(a) && b == "__container__")
                if (state == "off") {
                    check(a != standard && payload.length() == 0 && old != null && !old.optBoolean("deleted")) {
                        "缺少删除前的体系目录凭据。"
                    }
                    for (field in listOf("title", "parentId", "position")) row.put(field, old.get(field))
                    row.put("deleted", true)
                    "{}"
                } else {
                    check(state == "on" && payload.length() == 3)
                    if (old?.optBoolean("deleted") == true) row.put("restoredAt", at)
                    else if (old != null && old.has("restoredAt")) row.put("restoredAt", old.get("restoredAt"))
                    val title = payload.get("title") as String
                    val pos = number(payload.get("position"))
                    val parent = payload.get("parentId")
                    check(title.isNotBlank() && (parent === JSONObject.NULL || parent is String && folder(parent) && parent != a))
                    check(if (a == standard) parent === JSONObject.NULL && pos == -999999L else pos > -999999L)
                    row.put("title", title).put("parentId", parent).put("position", pos)
                    val encoded = if (parent is String) ContentChecks.quote(parent) else "null"
                    """{"title":""" + ContentChecks.quote(title) + ""","parentId":""" + encoded + ""","position":""" + pos + "}"
                }
            }
            members -> {
                val target = payload.get("containerId") as String
                val pos = number(payload.get("position"))
                check(state == "on" && b == "__membership__" && payload.length() == 2 && folder(target))
                row.put("containerId", target).put("position", pos)
                """{"containerId":""" + ContentChecks.quote(target) + ""","position":""" + pos + "}"
            }
            parents -> {
                check(state in setOf("on","off") && a != b && b.isNotBlank() && payload.length() == 0)
                row.put("parent", if (state == "on") b else JSONObject.NULL).put("target", b)
                "{}"
            }
            else -> error("未知体系事件。")
        }
        val parts = listOf(scope, a, b, state).map(ContentChecks::quote) + raw + at.toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(parts.joinToString(",", "[", "]").toByteArray())
        check(event == "memory:" + digest.joinToString("") { "%02x".format(it.toInt() and 255) }) { "体系事件摘要不一致。" }
        group.put(a, row.put("at", at).put("event", event))
    }

    // 目录删除不能代替移卡和解除父卡的记录。只检查本机原来位于已删目录的卡。
    private fun verifyDepartures(root: JSONObject, previous: JSONObject) {
        val removed = keys(dirs).filterTo(hashSetOf()) { dirs.getJSONObject(it).optBoolean("deleted") }
        if (removed.isEmpty()) return
        val cards = root.getJSONArray("cards")
        val old = previous.getJSONObject(members)
        val edges = previous.getJSONObject(parents)
        for (i in 0 until cards.length()) {
            val card = cards.getJSONObject(i)
            if (card.opt("systemFolderId") !in removed) continue
            val id = card.getString("id")
            check(owners.getJSONObject(id).get("event") != old.getJSONObject(id).get("event")) {
                "删除体系目录缺少卡片移出记录。"
            }
            if (!card.isNull("systemParentId")) {
                check(links.getJSONObject(id).get("event") != edges.getJSONObject(id).get("event")) {
                    "删除体系目录缺少直属父卡变更记录。"
                }
            }
        }
    }

    /** 首次创建的提取卡可只有默认归属。其他归属、父卡和非默认目录必须有对应事件。 */
    fun restore(db: SQLiteDatabase, root: JSONObject, cards: Map<String, JSONObject>): JSONObject {
        val rows = JSONArray()
        val found = hashSetOf<String>()
        db.rawQuery("SELECT id,title,parent_id,position,deleted_at FROM system_folders ORDER BY position,id", null).use { r ->
            while (r.moveToNext()) {
                val id = r.getString(0)
                val parent = if (r.isNull(2)) JSONObject.NULL else r.getString(2)
                val title = r.getString(1)
                val pos = r.getString(3).toLong()
                check(found.add(id) && title.isNotBlank())
                if (id == standard && !dirs.has(id)) {
                    check(parent === JSONObject.NULL && pos == -999999L)
                    dirs.put(id, prior(JSONObject().put("title", title).put("parentId", parent).put("position", pos)))
                }
                val head = checkNotNull(dirs.optJSONObject(id)) { "缺少体系目录历史。" }
                check(head.optBoolean("deleted") == !r.isNull(4)) { "体系目录删除标记与最新事件不一致。" }
                if (!r.isNull(4)) {
                    check(id != standard && r.getString(4).toLong() in 0L..head.getLong("at") &&
                        head.get("title") == title && head.get("parentId") == parent && number(head.get("position")) == pos) {
                        "已删除体系目录与删除前记录不一致。"
                    }
                    continue
                }
                rows.put(JSONObject().put("id", id).put("parentId", parent).put("title", title).put("position", pos))
            }
        }
        check(found == keys(dirs)) { "体系目录清单与历史不一致。" }
        root.put("systemFolders", rows)
        db.rawQuery("SELECT node_id,folder_id,parent_card_id,position FROM system_cards", null).use { r ->
            while (r.moveToNext()) {
                val id = r.getString(0)
                val card = checkNotNull(cards[id])
                val owner = r.getString(1)
                val parent = if (r.isNull(2)) JSONObject.NULL else r.getString(2)
                val pos = r.getString(3).toLong()
                check(card.get("kind") == "material" && card.isNull("systemFolderId"))
                if (!owners.has(id)) {
                    check(owner == standard && parent === JSONObject.NULL && !links.has(id)) { "缺少体系卡归属事件。" }
                    owners.put(id, prior(JSONObject().put("containerId", owner).put("position", pos)))
                }
                card.put("systemFolderId", owner).put("systemParentId", parent).put("systemPosition", pos)
            }
        }
        project(root, false)
        return proof
    }

    /** 供流式大库恢复构造体系树绑定凭据（不依赖整库 cards 内存对象）。 */
    fun restoreProofOnly(db: SQLiteDatabase): JSONObject {
        db.rawQuery("SELECT id,title,parent_id,position,deleted_at FROM system_folders ORDER BY position,id", null).use { r ->
            while (r.moveToNext()) {
                val id = r.getString(0)
                val title = r.getString(1)
                val parent = if (r.isNull(2)) JSONObject.NULL else r.getString(2)
                val pos = r.getLong(3)
                if (!dirs.has(id)) {
                    val row = prior(JSONObject().put("title", title).put("parentId", parent).put("position", pos))
                    if (!r.isNull(4)) row.put("deleted", true)
                    dirs.put(id, row)
                }
            }
        }
        db.rawQuery("SELECT node_id,folder_id,parent_card_id,position FROM system_cards", null).use { r ->
            while (r.moveToNext()) {
                val id = r.getString(0)
                val owner = r.getString(1)
                val pos = r.getLong(3)
                if (!owners.has(id)) {
                    owners.put(id, prior(JSONObject().put("containerId", owner).put("position", pos)))
                }
            }
        }
        return proof
    }

    // 迭代沿父链求根。每个节点只标记一次，深层目录和父卡不占用递归栈。
    private fun roots(ids: Set<String>, parent: (String) -> String?): Map<String, String> {
        val result = hashMapOf<String, String>()
        for (id in ids) {
            if (id in result) continue
            val path = hashSetOf<String>()
            var cursor = id
            while (cursor !in result) {
                check(cursor in ids && path.add(cursor)) { "体系层级存在循环或上级缺失。" }
                cursor = parent(cursor) ?: break
            }
            val root = result[cursor] ?: cursor
            for (item in path) result[item] = root
        }
        return result
    }

    private fun project(root: JSONObject, write: Boolean) {
        val directoryIds = keys(dirs).filterTo(hashSetOf()) { !dirs.getJSONObject(it).optBoolean("deleted") }
        check(standard in directoryIds)
        roots(directoryIds) { dirs.getJSONObject(it).opt("parentId") as? String }
        val members = keys(owners)
        check(keys(links).all { it in members && links.getJSONObject(it).get("target") in members })
        val tops = roots(members) { links.optJSONObject(it)?.opt("parent") as? String }
        val cards = root.getJSONArray("cards")
        val active = hashMapOf<String, JSONObject>()
        val conflict = "体系目录或卡片与已确认记录不一致，保留双方内容。"
        for (i in 0 until cards.length()) {
            val card = cards.getJSONObject(i)
            val id = card.getString("id")
            if (card.get("kind") == "material") {
                check(!dirs.has(id) && active.put(id, card) == null)
            } else check(card.isNull("systemFolderId") && card.isNull("systemParentId")) { conflict }
        }
        check(active.keys == members) { conflict }
        if (!write) {
            val rows = root.getJSONArray("systemFolders")
            val ids = hashSetOf<String>()
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val id = row.getString("id")
                val expected = dirs.optJSONObject(id)
                check(ids.add(id) && expected != null && row.get("title") == expected.get("title") &&
                    row.get("parentId") == expected.get("parentId") &&
                    number(row.get("position")) == number(expected.get("position"))) { conflict }
            }
            check(ids == directoryIds) { conflict }
        }
        val target = hashMapOf<String, String>()
        for (id in members) {
            val owner = owners.getJSONObject(id)
            val folder = owner.getString("containerId")
            check(folder in directoryIds && owner.getLong("at") >= dirs.getJSONObject(folder).optLong("restoredAt", -1L)) {
                "缺少有效的体系目录或恢复后的卡片归属。"
            }
            target[id] = owners.getJSONObject(tops.getValue(id)).getString("containerId")
        }
        for ((id, card) in active) {
            val parent = links.optJSONObject(id)?.opt("parent") ?: JSONObject.NULL
            val pos = number(owners.getJSONObject(id).get("position"))
            if (write) card.put("systemFolderId", target[id]).put("systemParentId", parent).put("systemPosition", pos)
            else check(card.get("systemFolderId") == target[id] && card.get("systemParentId") == parent &&
                number(card.get("systemPosition")) == pos) { conflict }
        }
        if (write) {
            val rows = directoryIds.map { id ->
                val row = dirs.getJSONObject(id)
                JSONObject().put("id", id).put("title", row.get("title"))
                    .put("parentId", row.get("parentId")).put("position", row.get("position"))
            }.sortedWith(compareBy<JSONObject> { it.getLong("position") }.thenBy { it.getString("id") })
            root.put("systemFolders", JSONArray(rows))
        }
    }
}
