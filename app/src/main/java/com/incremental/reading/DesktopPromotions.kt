package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** 仅手动导入使用。逐项对照桌面删除前的队列和子级提升位置。 */
internal object DesktopPromotions {
    private const val prefix = "trashPromotedChildren:"
    private const val invalid = "回收站子级位置或删除前排程异常，未导入。"

    fun read(db: SQLiteDatabase, deleted: JSONObject, versions: List<ContentChecks.Version>): Set<String> {
        val verified = mutableSetOf<String>()
        val heads by lazy { ContentChecks.heads(versions).associateBy { it.node } }
        val known by lazy { versions.associateBy { it.id } }
        db.rawQuery("SELECT key,value FROM settings WHERE key GLOB '$prefix*'", null).use { r ->
            while (r.moveToNext()) {
                val id = r.getString(0).removePrefix(prefix)
                val row = checkNotNull(deleted.optJSONObject(id)) { invalid }
                val data = JSONObject(r.getString(1))
                val parent = row.get("parentId")
                check(data.get("parentId") == parent && id != "folder:unfiled") { invalid }
                for (field in listOf("reading", "review")) {
                    val flag = data.get(field + "Enabled")
                    check(if (row.has(field)) flag is Int && flag.toString() == row.get(field)
                        else flag === JSONObject.NULL) { invalid }
                }
                val ids = data.getJSONArray("ids")
                val destinations = if (data.has("destinations")) data.getJSONObject("destinations") else null
                check(destinations == null || destinations.length() == ids.length()) { invalid }
                val moves = JSONArray()
                val seen = hashSetOf<String>()
                for (i in 0 until ids.length()) {
                    val child = ids.get(i) as String
                    val head = checkNotNull(heads[child]) { invalid }
                    val current = checkNotNull(head.value) { invalid }
                    val folder = current["kind"] == "folder"
                    check(seen.add(child) && child != id && child != "folder:unfiled" &&
                        (!folder || row.get("kind") == "folder")) { invalid }
                    val to = if (parent === JSONObject.NULL && !folder) "folder:unfiled" else parent
                    check(destinations == null || destinations.has(child) && destinations.get(child) == to) { invalid }
                    moves.put(JSONObject().put("id", child).put("parentId", to))
                    // 仅跳过已证明为这次提升的单步移动。正文、附件、首次排程和其余字段必须完全一致。
                    val before = head.parents.singleOrNull()?.let(known::get)?.value ?: continue
                    // 各版本的首次排程校验值与各自版本号绑定，已在解码时分开核验。
                    val oldSeed = before["todoStart"] as? Map<*, *>
                    val seed = current["todoStart"] as? Map<*, *>
                    if (oldSeed?.get("due") == seed?.get("due") && oldSeed?.get("origin") == seed?.get("origin") &&
                        before["parentId"] == id && (current["parentId"] ?: JSONObject.NULL) == to &&
                        before.keys == current.keys && before.keys.all {
                            it == "position" || it == "parentId" || it == "todoStart" || before[it] == current[it]
                        }) verified.add(head.id)
                }
                row.put("trashChildren", moves)
            }
        }
        return verified
    }

    data class Origin(val folder: String, val deletedAt: Long)

    // 复习操作快照保存当时所在的文件夹。只沿未移走的提升卡及其直属卡链回查。
    fun history(cards: Map<String, JSONObject>, deleted: JSONObject): Map<String, Origin> {
        if (deleted.length() == 0) return emptyMap()
        val result = mutableMapOf<String, Origin>()
        val children = cards.keys.groupBy { cards.getValue(it).opt("parentId") as? String }
        for (key in deleted.keys()) {
            val folder = key as String
            val row = deleted.getJSONObject(folder)
            if (row.get("kind") != "folder") continue
            val moves = row.optJSONArray("trashChildren") ?: continue
            val origin = Origin(folder, row.getLong("deletedAt"))
            val queue = ArrayDeque<String>()
            for (i in 0 until moves.length()) {
                val move = moves.getJSONObject(i)
                val child = move.getString("id")
                val card = cards[child] ?: continue
                if ((card.opt("parentId") as? String ?: card.get("folderId")) == move.get("parentId")) queue.add(child)
            }
            while (queue.isNotEmpty()) {
                val id = queue.removeFirst()
                check(result.put(id, origin) == null) { invalid }
                queue.addAll(children[id].orEmpty())
            }
        }
        return result
    }

    fun restore(root: JSONObject, deleted: JSONObject) {
        val nodes = listOf("cards", "folders").flatMap { key ->
            val array = root.getJSONArray(key)
            (0 until array.length()).map { array.getJSONObject(it) }
        }.associateBy { it.getString("id") }
        for ((id, node) in nodes) {
            val moves = deleted.optJSONObject(id)?.optJSONArray("trashChildren") ?: continue
            OfflineRemoval.reattach(node.put("trashChildren", moves), nodes)
        }
    }
}
