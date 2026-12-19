package com.incremental.reading

import org.json.JSONObject

/** 与桌面 makeAnchor 一致，按 UTF-16 序号保存单个连续选区。 */
internal object RelationAnchor {
    fun copy(from: JSONObject, to: JSONObject) {
        if (from.has("sourceId")) to.put("sourceId", from.get("sourceId")).put("anchor", from.get("anchor"))
    }

    // 事件摘要采用桌面字段顺序。不能直接使用 Android 的 JSON 转义规则。
    fun suffix(row: JSONObject, a: String, b: String): String {
        if (!row.has("sourceId")) {
            check(!row.has("anchor"))
            return ""
        }
        val source = row.get("sourceId") as String
        check(source == a || source == b)
        val prefix = ""","sourceId":""" + ContentChecks.quote(source) + ""","anchor":"""
        if (row.get("anchor") === JSONObject.NULL) return prefix + "null"
        return prefix + encode(row.getJSONObject("anchor"), "related")
    }

    fun encode(anchor: JSONObject, highlight: String): String {
        val section = if (anchor.has("section")) {
            check(anchor.get("section") == "answer")
            ""","section":"answer""""
        } else ""
        check(anchor.length() == (if (section.isEmpty()) 7 else 8) && anchor.get("highlight") == highlight)
        val ranges = anchor.getJSONArray("ranges")
        val range = ranges.getJSONObject(0)
        val start = anchor.get("start") as Int
        val end = range.get("end") as Int
        val quote = anchor.get("quote") as String
        check(start >= 0 && ranges.length() == 1 && range.length() == 2 &&
            range.get("start") == start && quote.isNotBlank() && end - start == quote.length && end > start)
        fun field(name: String) = ContentChecks.quote(anchor.get(name) as String)
        return """{"quote":${field("quote")},"prefix":${field("prefix")},"suffix":${field("suffix")},"start":$start,"ranges":[{"start":$start,"end":$end}],"stamp":${field("stamp")}$section,"highlight":"$highlight"}"""
    }

    fun verify(row: JSONObject, card: JSONObject, field: String = "anchor") {
        if (row.isNull(field)) return
        val anchor = row.getJSONObject(field)
        val text = card.get(if (anchor.has("section")) "answer" else "content") as String
        check(matches(anchor, text, documentStamp(text))) { "关联选区与来源原文不一致。" }
    }

    fun documentStamp(text: String): String {
        var hash = 0x811c9dc5.toInt()
        for (unit in text) hash = (hash xor unit.code) * 0x01000193
        return text.length.toString(36) + ":" + hash.toUInt().toString(36)
    }

    fun matches(anchor: JSONObject, text: String, stamp: String): Boolean {
        val start = anchor.getInt("start")
        val end = anchor.getJSONArray("ranges").getJSONObject(0).getInt("end")
        return start >= 0 && end > start && end <= text.length && anchor.get("quote") == text.substring(start, end) &&
            anchor.get("prefix") == text.substring(maxOf(0, start - 40), start) &&
            anchor.get("suffix") == text.substring(end, end + minOf(text.length - end, 40)) &&
            anchor.get("stamp") == stamp
    }

    fun validate(root: JSONObject, binding: JSONObject, plans: List<ContentChecks.Plan> = emptyList()) {
        val heads = binding.optJSONObject("relationHeads") ?: return
        val pending = heads.keys().asSequence().map { it as String }.filter { heads.getJSONObject(it).has("sourceId") }.toMutableSet()
        val rows = root.getJSONArray("relations")
        val cards = root.getJSONArray("cards")
        val byId by lazy { (0 until cards.length()).map { cards.getJSONObject(it) }.associateBy { it.getString("id") } }
        val updates by lazy { plans.filter { it.update }.associateBy { it.head.node } }
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val a = row.getString("parentId")
            val b = row.getString("childId")
            val slot = "$a|$b"
            if (pending.remove(slot)) {
                check(suffix(row, a, b) == suffix(heads.getJSONObject(slot), a, b)) { "本机关联选区已变化。" }
                val source = row.getString("sourceId")
                val update = updates[source]?.head?.value
                verify(row, if (update == null) byId.getValue(source) else JSONObject(update))
            } else check(!row.has("sourceId") && !row.has("anchor")) { "本机关联选区已变化。" }
        }
        check(pending.isEmpty()) { "本机关联选区缺失。" }
    }
}
