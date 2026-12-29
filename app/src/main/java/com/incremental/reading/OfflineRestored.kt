package com.incremental.reading

import android.database.sqlite.SQLiteDatabase

/** 仅用于独立导入。桌面单独还原中间节点后，子级仍归原删除批次，原上级仍在回收站。 */
internal object OfflineRestored {
    private const val invalid = "回收站单独还原记录与原版本不一致，未导入。"
    private const val home = "folder:unfiled"

    data class Entry(val batch: String, val at: Long)

    fun read(db: SQLiteDatabase): Map<String, Entry> {
        val result = mutableMapOf<String, Entry>()
        db.rawQuery("""SELECT t.node_id,t.parent_id,t.deleted_at,n.parent_id FROM trash t
            JOIN nodes n ON n.id=t.node_id JOIN trash root ON root.node_id=t.parent_id
            WHERE t.restored_at IS NOT NULL AND root.restored_at IS NULL
            AND root.deleted_at=t.deleted_at""", null).use { r ->
            while (r.moveToNext()) {
                check(r.getString(3) == home) { invalid }
                result[r.getString(0)] = Entry(r.getString(1), r.getString(2).toLong())
            }
        }
        return result
    }

    fun verify(db: SQLiteDatabase, versions: MutableList<ContentChecks.Version>, restored: Map<String, Entry>,
               origins: MutableMap<String, DesktopPromotions.Origin>): Set<String> {
        if (restored.isEmpty()) return emptySet()
        val heads = ContentChecks.heads(versions).associateBy { it.node }
        val known = versions.associateBy { it.id }
        val deleted = mutableMapOf<String, Entry>()
        val folders = mutableMapOf<String, String>()
        db.rawQuery("""SELECT t.node_id,t.parent_id,t.deleted_at,n.kind,n.folder_id FROM trash t
            JOIN nodes n ON n.id=t.node_id WHERE t.restored_at IS NULL""", null).use { r ->
            while (r.moveToNext()) {
                val id = r.getString(0)
                deleted[id] = Entry(r.getString(1) ?: "", r.getString(2).toLong())
                if (r.getString(3) == "folder") folders[id] = id
                else if (!r.isNull(4)) folders[id] = r.getString(4)
            }
        }
        val skip = mutableSetOf<String>()
        val links = mutableMapOf<String, String>()
        for ((id, entry) in restored) {
            val head = checkNotNull(heads[id]) { invalid }
            val current = checkNotNull(head.value) { invalid }
            val removal = checkNotNull(head.parents.singleOrNull()?.let(known::get)) { invalid }
            val original = checkNotNull(removal.parents.singleOrNull()?.let(known::get)) { invalid }
            val before = checkNotNull(original.value) { invalid }
            val parent = before["parentId"] as? String
            check(parent != null && parent != home && removal.value == null && current["parentId"] == home &&
                deleted[parent]?.let { it.at == entry.at && (parent == entry.batch || it.batch == entry.batch) } == true) { invalid }
            val prior = before["todoStart"] as? Map<*, *>
            val seed = current["todoStart"] as? Map<*, *>
            check(prior?.get("due") == seed?.get("due") && prior?.get("origin") == seed?.get("origin") &&
                (before["position"] as Number).toLong() == (current["position"] as Number).toLong() &&
                current.keys == before.keys && before.keys.all {
                    it == "parentId" || it == "position" || it == "todoStart" || before[it] == current[it]
                }) { invalid }
            // 恢复前的学习操作仍记在原目录。父节点所在目录另由 DesktopImport 核对实际父链。
            if (current["kind"] != "folder") {
                origins[id] = DesktopPromotions.Origin(checkNotNull(folders[parent]) { invalid }, entry.at)
            }
            skip.add(removal.id)
            links[head.id] = original.id
        }
        // 只在此次导入的内存投影中接回原版本，继续校验此前历史，不修改备份或同步版本。
        versions.removeAll { it.id in skip }
        versions.replaceAll { head -> links[head.id]?.let { head.copy(parents = listOf(it)) } ?: head }
        return links.keys
    }
}
