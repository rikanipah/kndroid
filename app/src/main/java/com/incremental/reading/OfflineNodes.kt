package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** 普通导出不要求先同步。未生成版本的本机修改从当前行重建，仅用于离线导入。 */
internal fun offlineNodes(db: SQLiteDatabase, versions: MutableList<ContentChecks.Version>,
    restored: Set<String>, expand: (String, JSONArray) -> String): Set<String> {
    val heads = ContentChecks.heads(versions).associateBy { it.node }
    val dirty = mutableSetOf<String>()
    val sql = """SELECT n.id,n.parent_id,n.kind,n.title,n.position,n.priority,n.content,n.content_objects,
        n.answer,n.answer_objects,n.source_id,n.anchor,s.value,l.version_id,l.applied_version_id,n.deleted_at
        FROM sync_content_dirty d LEFT JOIN nodes n ON n.id=d.node_id
        LEFT JOIN settings s ON s.key='todoStart:'||n.id LEFT JOIN sync_content_local l ON l.node_id=n.id"""
    db.rawQuery(sql, null).use { row ->
        while (row.moveToNext()) {
            val id = checkNotNull(row.getString(0))
            val previous = heads[id]
            val local = if (row.isNull(13)) null else row.getString(13)
            val applied = if (row.isNull(14)) null else row.getString(14)
            check(dirty.add(id) && id.isNotBlank() && previous?.id == local &&
                (if (id in restored) previous != null && previous.value == null && (applied == null || local == applied)
                 else local == applied && (previous == null || previous.value != null))) {
                "本机修改与桌面版本不一致，请先在桌面核对。"
            }
            if (!row.isNull(15)) {
                // 删除尚未生成版本。由 DesktopTrash 按原节点与首次排程核对，临时版本不会写入库。
                versions.add(ContentChecks.Version("offline-delete:$id", id, listOfNotNull(previous?.id), null))
                continue
            }
            val kind = row.getString(2)
            check(kind in setOf("folder", "topic", "material", "cloze"))
            val value = JSONObject().put("kind", kind).put("parentId", if (row.isNull(1)) JSONObject.NULL else row.getString(1))
                .put("title", row.getString(3)).put("position", row.getString(4).toLong())
                .put("priority", if (kind == "folder" && row.isNull(5)) 5 else row.getString(5).toInt())
                .put("priorityScale", SyncProtocol.ASCENDING)
                .put("content", expand(row.getString(6), JSONArray(row.getString(7))))
                .put("answer", expand(row.getString(8), JSONArray(row.getString(9))))
                .put("sourceId", if (row.isNull(10)) JSONObject.NULL else row.getString(10))
                .put("anchor", if (row.isNull(11)) JSONObject.NULL else JSONObject(row.getString(11)))
            check(value.getLong("position") in -9007199254740991L..9007199254740991L &&
                value.getInt("priority") in 0..10 && row.isNull(12) == (kind == "folder"))
            if (!row.isNull(12)) value.put("todoStart", JSONObject(row.getString(12)))
            val raw = JSONObject().put("value", value).contentFields()["value"] as Map<*, *>
            if (kind != "folder") TodoStartChecks.validateSeed(raw["todoStart"] as Map<*, *>)
            versions.add(ContentChecks.Version("offline:$id", id, listOfNotNull(previous?.id), SourceAnchor.decode(raw)))
        }
    }
    return dirty
}
