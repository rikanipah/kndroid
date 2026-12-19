package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** 接收普通关联、单选区关联与手动先修。以有序端点保留两条相反方向的关联。 */
internal class DesktopLinks(private val cards: Map<String, JSONObject>) {
    private val roles = linkedMapOf<Pair<String, String>, JSONObject>()
    private val required = linkedMapOf<Pair<String, String>, JSONObject>()

    fun remove(a: String, b: String) {
        check(a in cards && b in cards)
        roles.remove(a to b)
    }

    fun accept(scope: String, a: String, b: String, payload: JSONObject) {
        check(a != b && a in cards && b in cards && '|' !in a && '|' !in b) { "关系端点无效。" }
        when (scope) {
            "relation" -> {
                val size = payload.length() - if (RelationAnchor.suffix(payload, a, b).isEmpty()) 0 else 2
                check(payload.get("kind") == "related" &&
                    (if (a > b) size == 3 && payload.get("reverseSlot") == true else size == 2))
                val role = payload.get("role")
                check(role === JSONObject.NULL || role in setOf("parent", "child", "sibling"))
                roles[a to b] = payload
            }
            "prerequisite" -> {
                check(cards.getValue(a).get("kind") == "cloze" && cards.getValue(b).get("kind") == "cloze")
                check(payload.length() == 4 && payload.get("mode") == "require" && payload.get("origin") == "manual" &&
                    PrerequisiteAnchors.fields.all(payload::has))
                // 桌面事件 a 是依赖卡，b 是先修卡。业务表以先修卡在前。
                required[b to a] = payload
            }
            else -> error("未知关系类型。")
        }
    }

    fun removePrerequisite(a: String, b: String) {
        check(cards[a]?.get("kind") == "cloze" && cards[b]?.get("kind") == "cloze")
        required.remove(b to a)
    }

    fun finish(db: SQLiteDatabase, root: JSONObject) {
        PrerequisiteSync.checkDependencies(required.keys)
        val relations = JSONArray()
        db.rawQuery("""SELECT parent_id,child_id,kind,related_role,source_id,anchor
            FROM card_relations ORDER BY parent_id,child_id""", null).use { r ->
            while (r.moveToNext()) {
                val edge = r.getString(0) to r.getString(1)
                val role = if (r.isNull(3)) null else r.getString(3)
                val payload = roles.remove(edge)
                check(r.getString(2) == "related" && payload != null &&
                    payload.get("role") == (role ?: JSONObject.NULL)) { "关联方向或角色与事件不一致。" }
                val row = JSONObject().put("parentId", edge.first).put("childId", edge.second).put("kind", "related")
                if (role != null) row.put("relatedRole", role)
                if (!r.isNull(4)) {
                    val source = r.getString(4)
                    row.put("sourceId", source).put("anchor", if (r.isNull(5)) JSONObject.NULL else JSONObject(r.getString(5)))
                    RelationAnchor.verify(payload, cards.getValue(source))
                } else check(r.isNull(5))
                check(RelationAnchor.suffix(row, edge.first, edge.second) ==
                    RelationAnchor.suffix(payload, edge.first, edge.second)) { "关联选区与事件不一致。" }
                relations.put(row)
            }
        }
        check(roles.isEmpty()) { "存在未落入关联表的事件。" }
        val prerequisites = JSONArray()
        db.rawQuery("""SELECT prerequisite_id,dependent_id,mode,origin,dependent_anchor,prerequisite_anchor
            FROM card_dependency_overrides ORDER BY prerequisite_id,dependent_id""", null).use { r ->
            while (r.moveToNext()) {
                val edge = r.getString(0) to r.getString(1)
                // 旧桌面保留的忽略记录不产生先修锁，也不能抵消有效事件。
                if (r.getString(2) == "ignore") {
                    check(edge !in required && edge.first != edge.second && r.getString(3) == "manual" &&
                        r.isNull(4) && r.isNull(5) && cards[edge.first]?.get("kind") == "cloze" &&
                        cards[edge.second]?.get("kind") == "cloze") { "旧版忽略先修记录异常。" }
                    continue
                }
                val payload = required.remove(edge)
                check(r.getString(2) == "require" && r.getString(3) == "manual" && payload != null) {
                    "手动先修与事件不一致。"
                }
                val row = JSONObject().put("prerequisiteId", edge.first).put("dependentId", edge.second)
                for ((i, field) in PrerequisiteAnchors.fields.withIndex()) {
                    if (!r.isNull(4 + i)) row.put(field, JSONObject(r.getString(4 + i)))
                    check(PrerequisiteAnchors.encode(row, field) == PrerequisiteAnchors.encode(payload, field)) {
                        "先修选区与事件不一致。"
                    }
                    RelationAnchor.verify(row, cards.getValue(if (i == 0) edge.second else edge.first), field)
                }
                prerequisites.put(row)
            }
        }
        check(required.isEmpty()) { "手动先修缺少对应记录。" }
        root.put("relations", relations).put("prerequisites", prerequisites)
    }
}
