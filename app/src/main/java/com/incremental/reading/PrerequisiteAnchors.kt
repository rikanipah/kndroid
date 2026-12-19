package com.incremental.reading

import org.json.JSONObject

/** 依赖卡和先修卡分别在自己的正文或答案上标记，两个方向不能互换。 */
internal object PrerequisiteAnchors {
    val fields = listOf("dependentAnchor", "prerequisiteAnchor")

    fun encode(row: JSONObject, field: String): String =
        if (row.isNull(field)) "null" else RelationAnchor.encode(row.getJSONObject(field), "prerequisite")

    fun copy(from: JSONObject, to: JSONObject): JSONObject {
        for (field in fields) if (!from.isNull(field)) to.put(field, from.getJSONObject(field))
        return to
    }

    fun validate(root: JSONObject, binding: JSONObject, plans: List<ContentChecks.Plan> = emptyList()) {
        val heads = binding.optJSONObject("prerequisiteHeads") ?: return
        val pending = heads.keys().asSequence().map { it as String }
            .filter { fields.any(heads.getJSONObject(it)::has) }.toMutableSet()
        val cards = root.getJSONArray("cards")
        val local by lazy { (0 until cards.length()).map { cards.getJSONObject(it) }.associateBy { it.getString("id") } }
        val changes by lazy { plans.filter { it.update }.associateBy { it.head.node } }
        val rows = root.getJSONArray("prerequisites")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val a = row.getString("dependentId")
            val b = row.getString("prerequisiteId")
            val slot = "$a|$b"
            if (!pending.remove(slot)) {
                check(fields.none(row::has)) { "本机先修已变化，保留双方内容。" }
                continue
            }
            val head = heads.getJSONObject(slot)
            for (field in fields) {
                check(row.has(field) == head.has(field) && encode(row, field) == encode(head, field)) {
                    "本机先修已变化，保留双方内容。"
                }
                if (!row.has(field)) continue
                val source = if (field == "dependentAnchor") a else b
                val value = changes[source]?.head?.value
                RelationAnchor.verify(row, if (value == null) local.getValue(source) else JSONObject(value), field)
            }
        }
        check(pending.isEmpty()) { "本机先修已变化，保留双方内容。" }
    }
}
