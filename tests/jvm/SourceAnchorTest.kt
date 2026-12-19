package com.incremental.reading

import org.json.JSONObject
import java.security.MessageDigest

private fun sha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }

private fun q(text: String) = ContentChecks.quote(text)

private fun valueJson(anchor: String, kind: String = "material", content: String = "甲乙", answer: String = ""): String =
    """{"kind":${q(kind)},"parentId":"f","sourceId":"s","title":"摘录","content":${q(content)},"answer":${q(answer)},"position":1,"priority":5,"priorityScale":"ascending-v1","anchor":$anchor}"""

private fun versionData(id: String, node: String, value: String): Map<*, *> =
    JSONObject().put("id", id).put("nodeId", node).put("parents", org.json.JSONArray()).put("value", JSONObject(value)).contentFields()

private fun anchorJson(text: String, start: Int, end: Int, ranges: Boolean = true, section: String? = null,
                       highlight: String = "extract", stamp: String? = null): JSONObject {
    val anchor = JSONObject()
        .put("quote", text.substring(start, end))
        .put("prefix", text.substring(maxOf(0, start - 40), start))
        .put("suffix", text.substring(end, end + minOf(text.length - end, 40)))
        .put("start", start)
        .put("highlight", highlight)
    if (ranges) anchor.put("ranges", org.json.JSONArray().put(JSONObject().put("start", start).put("end", end)))
    if (section != null) anchor.put("section", section)
    if (stamp != null) anchor.put("stamp", stamp)
    return anchor
}

private fun rawValue(kind: String, source: String?, anchor: JSONObject?, content: String, answer: String = "",
                     parentId: String? = "f", title: String = "卡片"): JSONObject =
    JSONObject().put("kind", kind).put("parentId", parentId ?: JSONObject.NULL).put("sourceId", source ?: JSONObject.NULL)
        .put("anchor", anchor ?: JSONObject.NULL).put("content", content).put("answer", answer)
        .put("title", title).put("position", 1).put("priority", 5).put("priorityScale", "ascending-v1")

private fun value(kind: String, source: String?, anchor: JSONObject?, content: String, answer: String = ""): Map<*, *> =
    SourceAnchor.decode(rawValue(kind, source, anchor, content, answer).contentFields())

private fun localValue(kind: String, source: String?, anchor: JSONObject?, content: String, answer: String = "",
                       parentId: String? = "f", title: String = "卡片"): Map<*, *> =
    rawValue(kind, source, anchor, content, answer, parentId, title)
        .put("folderId", if (kind == "folder") JSONObject.NULL else parentId ?: JSONObject.NULL).contentFields()

private fun version(id: String, kind: String, source: String?, anchor: JSONObject?, content: String, answer: String = "") =
    ContentChecks.Version(id, id, emptyList(), value(kind, source, anchor, content, answer))

private fun folderValue() = rawValue("folder", null, null, "", parentId = null, title = "目录").contentFields()

private fun folderVersion() = ContentChecks.Version("vf0", "f", emptyList(), folderValue())

fun main() {
    val text = "开头😀短句/😀中段".repeat(2) + "短句/😀结束"
    val quote = "短句/😀"
    val start = text.lastIndexOf(quote)
    val stamp = RelationAnchor.documentStamp(text)
    val single = SourceAnchor.parse("material", "s", anchorJson(text, start, start + quote.length, stamp = stamp))!!
    check(single.matches(text, stamp) && single.stamp == stamp && single.ranges == listOf(SourceAnchor.Range(start, start + quote.length)))
    check(!single.matches(text, "wrong"))
    check(!single.matches(text.replace("开头", "开头改"), stamp))
    check(SourceAnchor.parse("material", "s", anchorJson(text, start, start + quote.length, ranges = false, stamp = stamp))!!.matches(text, stamp))
    val noStamp = SourceAnchor.parse("material", "s", anchorJson(text, start, start + quote.length))!!
    check(noStamp.matches(text, stamp))
    check(runCatching { SourceAnchor.parse("material", "s", anchorJson(text, start, start + quote.length, ranges = false).put("stamp", 7)) }.isFailure)
    check(runCatching { SourceAnchor.parse("material", "s", anchorJson(text, start, start + quote.length).put("unknown", 1)) }.isFailure)
    check(runCatching { SourceAnchor.parse("material", null, anchorJson(text, start, start + quote.length)) }.isFailure)
    check(runCatching { SourceAnchor.parse("material", "s", anchorJson(text, start, start + quote.length).put("section", "bad")) }.isFailure)
    check(runCatching { SourceAnchor.parse("material", "s", anchorJson(text, start, start + quote.length).put("ranges", org.json.JSONArray().put(JSONObject().put("start", 2).put("end", 1)))) }.isFailure)
    check(SourceAnchor.parse("material", "s", JSONObject.NULL) == null)

    val splitText = "甲X乙"
    val splitAnchor = JSONObject().put("quote", "甲乙").put("prefix", "").put("suffix", "")
        .put("start", 0).put("highlight", "extract")
        .put("ranges", org.json.JSONArray().put(JSONObject().put("start", 0).put("end", 1)).put(JSONObject().put("start", 2).put("end", 3)))
        .put("stamp", RelationAnchor.documentStamp(splitText))
    val split = SourceAnchor.parse("material", "s", splitAnchor)!!
    check(split.matches(splitText, RelationAnchor.documentStamp(splitText)))
    check(!split.matches("甲X乙改", RelationAnchor.documentStamp("甲X乙改")))
    check(split.versionJson(true).contains("\"ranges\":[{\"start\":0,\"end\":1},{\"start\":2,\"end\":3}]"))
    check(!split.versionJson(false).contains("ranges"))
    check(!split.versionJson(true).contains("stamp"))

    val withRanges = single.versionJson(true)
    val withoutRanges = single.versionJson(false)
    val stored = valueJson(single.snapshot().toString())
    val modernId = sha256("""["ir-card-content-v1","c",[],${valueJson(withRanges)}]""")
    val legacyId = sha256("""["ir-card-content-v1","c",[],${valueJson(withoutRanges)}]""")
    check(modernId != legacyId)
    check(ContentChecks.decode(versionData(modernId, "c", stored)).id == modernId)
    check(ContentChecks.decode(versionData(legacyId, "c", stored)).id == legacyId)
    check(runCatching { ContentChecks.decode(versionData("0".repeat(64), "c", stored)) }.isFailure)

    val question = anchorJson("题干", 0, 2, section = "question", stamp = RelationAnchor.documentStamp("题干"))
    val questionChild = version("child", "material", "source", question, "题干")
    val source = version("source", "topic", null, null, "题干", "答案")
    SourceAnchor.validate(listOf(source, questionChild))
    check(runCatching { SourceAnchor.validate(listOf(questionChild)) }.isFailure)
    val folder = version("folder", "folder", null, null, "题干")
    check(runCatching { SourceAnchor.validate(listOf(folder, questionChild)) }.isFailure)

    val answerChild = version("answerChild", "material", "source", anchorJson("答案", 0, 2, section = "answer", stamp = RelationAnchor.documentStamp("答案")), "答案")
    SourceAnchor.validate(listOf(source, answerChild))
    check(runCatching { SourceAnchor.validate(listOf(questionChild, source.copy(value = source.value!! + ("content" to "答案")))) }.isFailure)

    val aText = "甲"
    val bText = "乙"
    val a = version("a", "material", "b", anchorJson(bText, 0, 1, stamp = RelationAnchor.documentStamp(bText)), aText)
    val b = version("b", "material", "a", anchorJson(aText, 0, 1, stamp = RelationAnchor.documentStamp(aText)), bText)
    check(runCatching { SourceAnchor.validate(listOf(a, b)) }.isFailure)

    val oldText = "甲乙"
    val newText = "甲X乙"
    val oldAnchor = anchorJson(oldText, 0, 2, stamp = RelationAnchor.documentStamp(oldText))
    val newAnchor = splitAnchor
    val folderHead = folderVersion()
    val sourceBase = ContentChecks.Version("vs0", "source", emptyList(), value("topic", null, null, oldText, "答案"))
    val sourceHead = ContentChecks.Version("vs1", "source", listOf("vs0"), value("topic", null, null, newText, "答案"))
    val childBase = ContentChecks.Version("vc0", "child", emptyList(), value("material", "source", oldAnchor, oldText))
    val childHead = ContentChecks.Version("vc1", "child", listOf("vc0"), value("material", "source", newAnchor, oldText))
    val local = mapOf(
        "f" to localValue("folder", null, null, "", parentId = null, title = "目录"),
        "source" to localValue("topic", null, null, oldText, "答案"),
        "child" to localValue("material", "source", oldAnchor, oldText),
    )
    val bases = mapOf("f" to "vf0", "source" to "vs0", "child" to "vc0")
    val plans = ContentChecks.plan(listOf(folderHead, sourceBase, sourceHead, childBase, childHead), local, bases, restored = true)
    check(plans.filter { it.update }.map { it.head.node }.toSet() == setOf("source", "child"))
    val editedSource = local + ("source" to localValue("topic", null, null, "本地", "答案"))
    check(runCatching { ContentChecks.plan(listOf(folderHead, sourceBase, sourceHead, childBase, childHead), editedSource, bases, restored = true) }.isFailure)
    val editedChild = local + ("child" to localValue("material", "source", anchorJson(oldText, 0, 1, stamp = RelationAnchor.documentStamp(oldText)), oldText))
    check(runCatching { ContentChecks.plan(listOf(folderHead, sourceBase, sourceHead, childBase, childHead), editedChild, bases, restored = true) }.isFailure)

    println("PASS source anchors, ranges, legacy hashes, section, malformed input, cycles, local conflict and remap plan")
}
