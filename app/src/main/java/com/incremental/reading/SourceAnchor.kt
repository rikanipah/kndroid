package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 来源卡片的锚点。正文版本摘要不含 ranges，旧编号与多段选区都要独立核对。 */
internal data class SourceAnchor(
    val quote: String,
    val prefix: String,
    val suffix: String,
    val start: Int?,
    val section: String?,
    val highlight: String?,
    val ranges: List<Range>?,
    val stamp: String?,
) {
    data class Range(val start: Int, val end: Int)

    fun snapshot(): JSONObject = JSONObject().apply {
        put("quote", quote)
        put("prefix", prefix)
        put("suffix", suffix)
        if (start != null) put("start", start)
        if (section != null) put("section", section)
        if (highlight != null) put("highlight", highlight)
        if (ranges != null) put("ranges", JSONArray().apply {
            for (range in ranges) put(JSONObject().put("start", range.start).put("end", range.end))
        })
        if (stamp != null) put("stamp", stamp)
    }

    fun versionJson(withRanges: Boolean): String {
        val fields = ArrayList<String>()
        fields.add("\"quote\":" + ContentChecks.quote(quote))
        fields.add("\"prefix\":" + ContentChecks.quote(prefix))
        fields.add("\"suffix\":" + ContentChecks.quote(suffix))
        if (start != null) fields.add("\"start\":$start")
        if (section != null) fields.add("\"section\":" + ContentChecks.quote(section))
        if (highlight != null) fields.add("\"highlight\":" + ContentChecks.quote(highlight))
        if (withRanges && ranges != null) {
            fields.add("\"ranges\":[" + ranges.joinToString(",") { "{\"start\":${it.start},\"end\":${it.end}}" } + "]")
        }
        return fields.joinToString(",", "{", "}")
    }

    fun matches(text: String, currentStamp: String): Boolean {
        val spans = (ranges ?: start?.let { listOf(Range(it, it + quote.length)) } ?: listOf(Range(0, quote.length)))
            .filter { it.end > it.start }
        if (spans.isEmpty() || quote.isEmpty()) return false
        if (start != null && start != spans.first().start) return false
        if (spans.any { it.start < 0 || it.end > text.length }) return false
        if (spans.joinToString("") { text.substring(it.start, it.end) } != quote) return false
        val first = spans.first()
        val last = spans.last()
        if (prefix != text.substring(maxOf(0, first.start - 40), first.start)) return false
        if (suffix != text.substring(last.end, last.end + minOf(text.length - last.end, 40))) return false
        return stamp == null || stamp == currentStamp
    }

    companion object {
        private const val conflict = "卡片来源选区与原文不一致。"
        private val anchorKeys = setOf("quote", "prefix", "suffix", "start", "section", "highlight", "ranges", "stamp")
        private val highlights = setOf("extract", "cloze", "topic")
        private val sections = setOf("question", "answer")

        private fun nullValue(value: Any?): Boolean = value == null || value === JSONObject.NULL

        private fun has(obj: Any?, key: String): Boolean = when (obj) {
            is JSONObject -> obj.has(key)
            is Map<*, *> -> obj.containsKey(key)
            else -> false
        }

        private fun value(obj: Any?, key: String): Any? = when (obj) {
            is JSONObject -> if (obj.has(key)) obj.get(key) else null
            is Map<*, *> -> obj[key]
            else -> null
        }

        private fun keys(obj: Any?): Set<String> = when (obj) {
            is JSONObject -> obj.keys().asSequence().map { it as String }.toSet()
            is Map<*, *> -> obj.keys.map {
                check(it is String) { conflict }
                it
            }.toSet()
            else -> error(conflict)
        }

        private fun stringField(obj: Any?, key: String): String {
            val raw = value(obj, key)
            check(raw is String) { conflict }
            return raw
        }

        private fun intValue(raw: Any?): Int = when (raw) {
            is Int -> raw
            is Long -> {
                check(raw in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { conflict }
                raw.toInt()
            }
            else -> error(conflict)
        }

        private fun listValue(raw: Any?): List<*> = when (raw) {
            is JSONArray -> (0 until raw.length()).map { raw.get(it) }
            is List<*> -> raw
            else -> error(conflict)
        }

        private fun parseRanges(raw: Any?): List<Range>? {
            val rows = listValue(raw)
            if (rows.isEmpty()) return null
            return rows.map { row ->
                val start = intValue(value(row, "start"))
                val end = intValue(value(row, "end"))
                check(start >= 0 && end >= start) { conflict }
                Range(start, end)
            }
        }

        fun parse(kind: Any?, source: Any?, raw: Any?): SourceAnchor? {
            if (nullValue(raw)) {
                if (!nullValue(source)) check(source is String && source.isNotBlank()) { conflict }
                return null
            }
            // 桌面允许来源已清空但保留锚点的版本（sourceId 为 null）：锚点照常解析以保持版本摘要一致，
            // 但调用方按“无来源即无锚点”参与比对，不再当作不一致拒绝同步。
            if (!nullValue(source)) check(source is String && source.isNotBlank()) { conflict }
            check(kind in setOf("topic", "material", "cloze")) { conflict }
            check(keys(raw).all { it in anchorKeys }) { conflict }
            val quote = stringField(raw, "quote")
            val prefix = stringField(raw, "prefix")
            val suffix = stringField(raw, "suffix")
            val start = if (has(raw, "start")) intValue(value(raw, "start")) else null
            val section = if (has(raw, "section")) {
                val field = value(raw, "section")
                check(field is String && field in sections) { conflict }
                field
            } else null
            val highlight = if (has(raw, "highlight")) {
                val field = value(raw, "highlight")
                check(field is String && field in highlights) { conflict }
                field
            } else null
            val ranges = if (has(raw, "ranges")) parseRanges(value(raw, "ranges")) else null
            val stamp = if (has(raw, "stamp")) {
                val field = value(raw, "stamp")
                check(field is String) { conflict }
                field.takeIf { it.isNotEmpty() }
            } else null
            return SourceAnchor(quote, prefix, suffix, start, section, highlight, ranges, stamp)
        }

        fun decode(value: Map<*, *>): Map<*, *> {
            val raw = value["anchor"]
            if (nullValue(raw)) {
                val source = value["sourceId"]
                if (!nullValue(source)) check(source is String && source.isNotBlank()) { conflict }
                return value
            }
            val anchor = parse(value["kind"], value["sourceId"], raw) ?: return value
            return value.entries.associate { it.key to it.value } + ("anchor" to anchor)
        }

        fun checkRow(value: Map<*, *>, source: String?, raw: String?) {
            check(source == value["sourceId"]) { conflict }
            val expected = value["anchor"]
            val actual = if (raw == null) null else parse(value["kind"], source, JSONObject(raw))
            check(actual == expected) { conflict }
        }

        fun validate(heads: List<ContentChecks.Version>) {
            val byId = heads.associateBy { it.node }
            val verified = hashSetOf<String>()
            val stamps = hashMapOf<Pair<String, String>, String>()
            for (head in heads) {
                val value = head.value ?: continue
                val rawSource = value["sourceId"]
                val source = when {
                    nullValue(rawSource) -> null
                    rawSource is String && rawSource.isNotBlank() -> rawSource
                    else -> error(conflict)
                }
                val anchor = value["anchor"] as? SourceAnchor
                if (source == null) {
                    // 来源已清空时残留的锚点不参与核对（桌面允许这种历史版本）。
                    continue
                }
                val original = byId[source]?.value ?: error(conflict)
                check(original["kind"] != "folder") { conflict }
                val path = hashSetOf<String>()
                var cursor: String? = head.node
                while (cursor != null && cursor !in verified) {
                    check(path.add(cursor)) { "卡片来源存在循环。" }
                    val node = byId[cursor]?.value ?: error(conflict)
                    val next = node["sourceId"]
                    check(nullValue(next) || next is String && next.isNotBlank()) { conflict }
                    cursor = if (nullValue(next)) null else next as String
                }
                verified.addAll(path)
                if (anchor == null) continue
                val key = if (anchor.section == "answer") "answer" else "content"
                val text = original[key] as? String ?: error(conflict)
                val cacheKey = source to key
                val stamp = stamps.getOrPut(cacheKey) { RelationAnchor.documentStamp(text) }
                check(anchor.matches(text, stamp)) { conflict }
            }
        }
    }
}

