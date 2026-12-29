package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 阅读点分支由桌面裁决。按桌面字段顺序重算版本，不能信任外部包的保护标记。 */
internal object DesktopPoints {
    private val hash = Regex("[a-f0-9]{64}")
    private fun digest(raw: String) = DesktopArchives.sha(raw.toByteArray())
    private fun id(raw: Any) = (raw as String).also { check(it.isNotBlank() && it.trim() == it && it.length <= 128) }
    private fun quote(s: String) = ContentChecks.quote(s)

    private fun point(p: JSONObject, expected: String, card: JSONObject? = null): String {
        val name = p.get("name") as String
        val section = p.get("section") as String
        check(p.length() == 4 && id(p.get("id")) == expected && name.isNotBlank() && name.length <= 120)
        check(section in setOf("question","answer"))
        val body = card?.getString(if (section == "question") "content" else "answer")
        check(body == null || "![[asset:" !in body)
        val ranges = p.getJSONArray("ranges")
        check(ranges.length() in 1..32)
        val raw = (0 until ranges.length()).joinToString(",", "[", "]") {
            val range = ranges.getJSONObject(it)
            val start = range.get("start") as Int
            val end = range.get("end") as Int
            check(range.length() == 2 && start >= 0 && end > start && (body == null || end <= body.length))
            """{"start":$start,"end":$end}"""
        }
        return """{"id":${quote(expected)},"name":${quote(name)},"section":${quote(section)},"ranges":$raw}"""
    }

    fun current(card: JSONObject, points: JSONArray) {
        val ids = hashSetOf<String>()
        for (i in 0 until points.length()) {
            val p = points.getJSONObject(i)
            val key = id(p.get("id"))
            check(ids.add(key))
            point(p,key,card)
        }
    }

    fun verify(card: String, ledger: JSONObject) {
        val events = ledger.getJSONArray("events")
        val shown = ledger.getJSONArray("shown")
        check(ledger.length() == 3 && events.length() <= 2048 && shown.length() <= 2048)
        check(ledger.get("document") === JSONObject.NULL || hash.matches(ledger.getString("document")))
        val versions = mutableMapOf<String,String>()
        for (i in 0 until events.length()) {
            val row = events.getJSONObject(i)
            val key = id(row.get("point"))
            val doc = row.get("document") as String
            val event = row.get("event") as String
            check(row.get("card") == card && hash.matches(doc) && versions.put(event,key) == null)
            val parent = if (row.get("parent") === JSONObject.NULL) "null" else
                quote((row.get("parent") as String).also { check(hash.matches(it)) })
            val value = if (row.get("value") === JSONObject.NULL) {
                check(parent != "null")
                "null"
            } else point(row.getJSONObject("value"),key)
            check(event == digest("""["point-v1",${quote(card)},${quote(key)},"$doc",$parent,$value]"""))
            if (row.has("binding")) {
                val binding = row.getJSONObject("binding")
                val target = binding.get("document") as String
                check(row.length() == 7 && binding.length() == 2 && hash.matches(target))
                check(binding.get("checksum") == digest("""["point-document-v1","$event","$target"]"""))
            } else check(row.length() == 6)
        }
        val visible = hashSetOf<String>()
        for (i in 0 until shown.length()) check(visible.add(versions.getValue(shown.get(i) as String)))
    }

    // 卡号属于事件摘要。按父版本先于子版本的顺序重建，原有的显示分支不得改变。
    fun rebind(source: String, target: String, ledger: JSONObject) {
        verify(source,ledger)
        val events = ledger.getJSONArray("events")
        val children = mutableMapOf<String,MutableList<JSONObject>>()
        val ready = java.util.ArrayDeque<JSONObject>()
        for (i in 0 until events.length()) {
            val row = events.getJSONObject(i)
            if (row.isNull("parent")) ready.add(row)
            else children.getOrPut(row.getString("parent")) { mutableListOf() }.add(row)
        }
        val mapped = mutableMapOf<String,String>()
        while (ready.isNotEmpty()) {
            val row = ready.remove()
            val old = row.getString("event")
            val key = row.getString("point")
            val doc = row.getString("document")
            val parent = if (row.isNull("parent")) "null" else {
                val next = mapped.getValue(row.getString("parent"))
                row.put("parent",next)
                quote(next)
            }
            val raw = if (row.isNull("value")) "null" else point(row.getJSONObject("value"),key)
            val event = digest("""["point-v1",${quote(target)},${quote(key)},"$doc",$parent,$raw]""")
            mapped[old] = event
            row.put("event",event).put("card",target)
            row.optJSONObject("binding")?.let {
                val document = it.getString("document")
                it.put("checksum",digest("""["point-document-v1","$event","$document"]"""))
            }
            for (child in children[old].orEmpty()) {
                check(child.get("point") == key)
                ready.add(child)
            }
        }
        check(mapped.size == events.length()) { "阅读点缺少前序版本，请先在原库核对。" }
        val shown = ledger.getJSONArray("shown")
        for (i in 0 until shown.length()) shown.put(i,mapped.getValue(shown.getString(i)))
        verify(target,ledger)
    }
}
