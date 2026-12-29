package com.incremental.reading

import java.security.MessageDigest

/** 只接受可逐字段核验的普通正文。附件按摘要核验，删除需另行处理。 */
internal object ContentChecks {
    private val digest = Regex("[0-9a-f]{64}")
    private val keys = listOf("kind", "parentId", "sourceId", "title", "content", "answer",
        "position", "priority", "priorityScale", "anchor")
    private val keysSet = keys.toSet()
    private val keysWithTodoStartSet = keysSet + "todoStart"
    private val validKinds = setOf("folder", "topic", "material", "cloze")
    private val versionFields = setOf("id", "nodeId", "parents", "value", "createdAt", "originDeviceName")
    private val textKeys = listOf("title", "content", "answer")
    private val hex = "0123456789abcdef"
    private val sha256Local = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }

    data class Version(val id: String, val node: String, val parents: List<String>, val value: Map<*, *>?,
                       val originDeviceName: String? = null, val createdAt: Long? = null)
    data class Plan(val head: Version, val update: Boolean, val insert: Boolean = false, val folderId: String? = null,
                    val recovered: String? = null, val converted: Boolean = false)

    private fun integer(n: Any?): Long {
        check(n is Int || n is Long)
        return (n as Number).toLong().also { check(it in -9007199254740991L..9007199254740991L) }
    }

    // 与 JSON.stringify 一致，保留斜线和非 ASCII 字符，转义孤立代理项。
    internal fun quote(s: String): String {
        val len = s.length
        val sb = StringBuilder(len + 16)
        sb.append('"')
        for (i in 0 until len) {
            val c = s[i]
            when (c) {
                '"', '\\' -> sb.append('\\').append(c)
                '\b' -> sb.append("\\b")
                '\u000c' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ' ||
                    (c.isHighSurrogate() && (i + 1 >= len || !s[i + 1].isLowSurrogate())) ||
                    (c.isLowSurrogate() && (i == 0 || !s[i - 1].isHighSurrogate()))
                ) sb.append("\\u").append(c.code.toString(16).padStart(4, '0')) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun canonical(v: Map<*, *>, withRanges: Boolean = true): String {
        check((v.keys == keysSet || v.keys == keysWithTodoStartSet)) {
            "卡片含暂不支持的扩展字段。"
        }
        check(v["kind"] in validKinds)
        val parent = v["parentId"]
        check(parent == null || parent is String && parent.isNotBlank())
        check(textKeys.all { v[it] is String })
        integer(v["position"])
        check(v["priorityScale"] == "ascending-v1" && integer(v["priority"]) in 0L..10L)
        val sb = StringBuilder(128)
        sb.append('{')
        for (idx in keys.indices) {
            if (idx > 0) sb.append(',')
            val key = keys[idx]
            val field = v[key]
            sb.append(quote(key)).append(':')
            when (field) {
                is String -> sb.append(quote(field))
                is SourceAnchor -> sb.append(field.versionJson(withRanges))
                else -> sb.append(field.toString())
            }
        }
        sb.append('}')
        return sb.toString()
    }

    fun decode(data: Map<*, *>): Version {
        check(data.keys.all { it in versionFields })
        val id = data["id"]
        val node = data["nodeId"]
        val raw = data["parents"]
        check(id is String && digest.matches(id) && node is String && node.isNotBlank() && raw is List<*>)
        val parents = raw.map { check(it is String && digest.matches(it)); it }
        check(parents == parents.distinct().sorted())
        if (data.containsKey("createdAt")) check(integer(data["createdAt"]) >= 0)
        val value = data["value"]
        check(data.containsKey("value") && (value == null || value is Map<*, *>))
        val fields = if (value is Map<*, *>) SourceAnchor.decode(value) else null
        val ids = parents.joinToString(",", "[", "]", transform = ::quote)
        val json = """["ir-card-content-v1",${quote(node)},$ids,${fields?.let { canonical(it) }}]"""
        fun matches(value: String): Boolean {
            val md = sha256Local.get()!!
            md.reset()
            val hash = md.digest(value.toByteArray())
            for (i in hash.indices) {
                val b = hash[i].toInt() and 255
                if (id[2 * i] != hex[b shr 4] || id[2 * i + 1] != hex[b and 15]) return false
            }
            return true
        }
        if (!matches(json)) {
            val legacy = fields?.let { canonical(it, withRanges = false) }
            check(legacy != null) { "卡片版本与正文校验值不符。" }
            val legacyJson = """["ir-card-content-v1",${quote(node)},$ids,$legacy]"""
            check(legacyJson != json && matches(legacyJson)) { "卡片版本与正文校验值不符。" }
        }
        if (fields != null) TodoStartChecks.validate(id, fields)
        val origin = (data["originDeviceName"] as? String)?.trim()?.takeIf { name ->
            name.length in 1..80 && name.none { it.isISOControl() || it == '/' || it == '\\' }
        }
        return Version(id, node, parents, fields, origin, (data["createdAt"] as? Number)?.toLong())
    }

    fun heads(versions: List<Version>): List<Version> {
        val known = versions.associateBy { it.id }
        check(known.size == versions.size)
        val superseded = hashSetOf<String>()
        for (v in versions) for (p in v.parents) {
            check(known[p]?.node == v.node) { "卡片父版本缺失或属于另一张卡片。" }
            superseded.add(p)
        }
        return versions.groupBy { it.node }.values.map { rows ->
            val head = rows.singleOrNull { it.id !in superseded }
                ?: error("卡片版本分叉，请先在桌面处理冲突。")
            val queue = ArrayDeque<Version>()
            val seen = hashSetOf<String>()
            queue.add(head)
            while (queue.isNotEmpty()) {
                val row = queue.removeFirst()
                if (seen.add(row.id)) row.parents.forEach { queue.add(known.getValue(it)) }
            }
            check(seen.size == rows.size)
            head
        }
    }

    // 旧卡的合并版本可能有多个父分支。只核查共同基线尚未确认的部分，不能只比较首尾。
    private fun checkCardHistory(head: Version, base: Version, known: Map<String, Version>) {
        val confirmed = hashSetOf<String>()
        val pending = ArrayDeque<Version>()
        pending.add(base)
        while (pending.isNotEmpty()) {
            val row = pending.removeFirst()
            if (confirmed.add(row.id)) row.parents.forEach { pending.add(known.getValue(it)) }
        }
        val latest = checkNotNull(head.value)
        val seen = hashSetOf<String>()
        head.parents.forEach { pending.add(known.getValue(it)) }
        while (pending.isNotEmpty()) {
            val row = pending.removeFirst()
            if (row.id in confirmed || !seen.add(row.id)) continue
            val v = row.value ?: error("卡片历史中有删除记录，请在桌面核对。")
            check(row.parents.isNotEmpty() && keys.all { it in textKeys || v[it] == latest[it] } &&
                textKeys.none { (v[it] as String).contains("asset:") && v[it] != latest[it] }) {
                "卡片历史中有独立来源、属性变化或附件，请在桌面核对。"
            }
            row.parents.forEach { pending.add(known.getValue(it)) }
        }
    }

    // 同一张新卡只建一次。沿父版本回查，避免把删除后重建、移动或更换排程误当成改写正文。
    private fun checkNewHistory(head: Version, known: Map<String, Version>, previous: MutableMap<String, String>? = null,
                                independent: Boolean = false) {
        val latest = checkNotNull(head.value)
        val seed = latest["todoStart"] as Map<*, *>
        var row = head
        while (row.parents.isNotEmpty()) {
            check(row.parents.size == 1) { "新增卡片有合并历史，请在桌面核对。" }
            row = known.getValue(row.parents.single())
            val old = row.value ?: error("新增卡片历史中有删除记录。")
            if (previous != null && old["kind"] != (previous[head.node] ?: latest["kind"])) {
                check(old["kind"] in setOf("cloze", "material", "topic") && head.node !in previous) {
                    "卡片存在多次改型，无法核对留存来源。"
                }
                previous[head.node] = old["kind"] as String
            }
            // 独立导入仅采用当前正文和另行核验的单文件快照。旧同步版本只检查引用语法。
            if (independent) collectAssets(old, mutableSetOf())
            val start = old["todoStart"] as? Map<*, *>
            check(start != null && start["due"] == seed["due"] && start["origin"] == seed["origin"] &&
                keys.all { it in textKeys || (it == "kind" && previous != null) || old[it] == latest[it] } &&
                (independent || textKeys.none { (old[it] as String).contains("asset:") })) {
                "新增卡片历史中存在排程、属性变化或附件，已停止同步。"
            }
        }
    }

    // 文件夹层级与正文版本是两套父子关系。按编号核对整条路径，不依赖接收顺序。
    private fun checkFolders(folders: Map<String, Version>) {
        val verified = hashSetOf<String>()
        for (id in folders.keys) {
            if (id in verified) continue
            val path = hashSetOf<String>()
            var current: String? = id
            while (current != null && current !in verified) {
                check(path.add(current)) { "文件夹层级存在循环。" }
                val folder = folders[current]?.value ?: error("上级文件夹缺失或类型不符。")
                current = folder["parentId"] as String?
            }
            verified.addAll(path)
        }
    }

    // 从直属父卡迭代追到第一个文件夹。复用已核对的路径，卡片的传输顺序不影响归属。
    private fun cardFolders(heads: List<Version>, folders: Set<String>): Map<String, String> {
        val nodes = heads.associateBy { it.node }
        val owners = hashMapOf<String, String>()
        for (id in nodes.keys) {
            if (id in folders || id in owners) continue
            val path = hashSetOf<String>()
            var current = id
            while (current !in folders && current !in owners) {
                check(path.add(current)) { "待办父卡链存在循环。" }
                val value = nodes[current]?.value ?: error("待办父卡缺失或已删除。")
                current = value["parentId"] as? String ?: error("待办卡缺少上级。")
            }
            val folder = owners[current] ?: current
            for (member in path) owners[member] = folder
        }
        return owners
    }

    private fun checkFolderHistory(head: Version, known: Map<String, Version>, base: String? = null) {
        val latest = checkNotNull(head.value)
        var parent = latest["parentId"]
        var position = latest["position"]
        var reordered = false
        var moved = false
        var row = head
        while (true) {
            val v = row.value ?: error("文件夹历史中有删除记录。")
            if (v["position"] != position) {
                check(!reordered && base != null && head.node != "folder:unfiled") {
                    "文件夹排序历史需要先在桌面核对。"
                }
                reordered = true
                position = v["position"]
            }
            if (v["parentId"] != parent) {
                check(!moved && base != null && head.node != "folder:unfiled") {
                    "文件夹移动历史需要先在桌面核对。"
                }
                moved = true
                parent = v["parentId"]
            }
            check((row.id == base || row.parents.size <= 1) && v["content"] == "" && v["answer"] == "" &&
                (v["title"] as String).isNotBlank() && !v["title"].toString().contains("asset:") &&
                keys.all { it == "title" || it == "parentId" || it == "position" || v[it] == latest[it] }) {
                "文件夹历史中有冲突或不支持的内容。"
            }
            if (row.id == base) return
            if (row.parents.isEmpty()) {
                check(base == null) { "文件夹缺少共同版本。" }
                return
            }
            row = known.getValue(row.parents.single())
        }
    }


    // 先核对正文和答案中的完整引用，整批版本通过后才请求文件。
    private val embed = Regex("""!\[\[asset:([a-f0-9]{64})(?:\|[^\]\r\n]*)?\]\]""")

    private fun collectAssets(value: Map<*, *>, ids: MutableSet<String>) {
        check(!(value["title"] as String).contains("asset:")) { "标题中含附件，请在桌面核对。" }
        for (key in listOf("content", "answer")) {
            val text = value[key] as String
            if ("asset:" !in text) continue
            val rest = embed.replace(text) {
                ids.add(it.groupValues[1])
                ""
            }
            check(!rest.contains("asset:")) { "附件引用不完整，请在桌面核对。" }
        }
    }

    // 换库不使用普通增量同步的本机共同版本，单独核对完整树和首次排程。
    fun restorePlans(versions: List<Version>, previous: MutableMap<String, String>? = null,
                     unregistered: (String) -> Boolean = { false }, promoted: Set<String> = emptySet(),
                     independent: Boolean = false, verify: (String) -> Unit): List<Plan> {
        val known = versions.associateBy { it.id }
        val all = heads(versions)
        SourceAnchor.validate(all)
        val folders = all.filter { it.value?.get("kind") == "folder" }.associateBy { it.node }
        checkFolders(folders)
        val owners = cardFolders(all, folders.keys)
        val required = linkedSetOf<String>()
        val plans = all.map { head ->
            val v = checkNotNull(head.value)
            val history = if (head.id in promoted) known.getValue(head.parents.single()) else head
            if (head.node in folders) checkFolderHistory(history, known)
            else {
                if (unregistered(head.node)) {
                    check(head.parents.isEmpty() && v["kind"] == "topic" && "todoStart" !in v)
                } else {
                    check(v["kind"] in setOf("topic", "material", "cloze") && v["todoStart"] is Map<*, *>)
                    checkNewHistory(history, known, previous, independent)
                }
                collectAssets(v, required)
            }
            Plan(head, false, true, owners[head.node])
        }
        required.forEach(verify)
        return plans
    }

    fun plan(
        versions: List<Version>, local: Map<String, Map<*, *>>, bases: Map<*, *>,
        restored: Boolean = false, trash: org.json.JSONObject? = null, ensureAsset: ((String) -> Unit)? = null,
        scaleRestore: Boolean = false, scaleDeleted: org.json.JSONObject? = null,
        localTrash: Set<String> = emptySet(),
    ): List<Plan> {
        val required = linkedSetOf<String>()
        val known = versions.associateBy { it.id }
        val latest = heads(versions)
        val heads = DesktopTrash.active(latest, trash, local.keys, known).filter { head ->
            // 手机发起整库同步后，桌面重建的无父删除版本与本机回收站对应，不是待办树的活动节点。
            // 有活动节点、共同版本或后续删除历史时，仍走原来的校验与裁决。
            if (restored && trash == null && !scaleRestore && head.value == null && head.parents.isEmpty() &&
                head.node in localTrash && head.node !in local && head.node !in bases) false
            else if (!scaleRestore || head.value != null || head.node in local || head.node in bases) true
            else if (scaleDeleted != null) scaleDeleted.optString(head.node) != head.id
            else false
        }
        val stillDeleted = latest.filter { it.value == null && trash?.has(it.node) == true }.mapTo(hashSetOf()) { it.node }
        if (restored) SourceAnchor.validate(heads)
        else check(versions.none { it.value?.get("sourceId") != null }) { "普通同步暂不支持来源选区。" }
        check(heads.map { it.node }.toSet().containsAll(local.keys) && bases.keys.all { it is String && it in local }) {
            "两端卡片或文件夹清单不同，已保留本机数据。"
        }
        val folders = heads.filter { it.value?.get("kind") == "folder" }.associateBy { it.node }
        checkFolders(folders)
        val owners = if (restored) cardFolders(heads, folders.keys) else emptyMap()
        if (heads.size > local.size) {
            // 最后一张卡也可凭已核对的删除版本恢复。真正新增的卡片仍须有共同活卡。
            val onlyRestores = restored && trash != null &&
                heads.all { it.node in local || trash.has(it.node) }
            check(local.keys == bases.keys && (onlyRestores || local.values.any { it["kind"] != "folder" })) {
                "缺少共同卡片版本，无法确认新增内容。"
            }
        }
        val plans = heads.map { head ->
            val v = head.value ?: error("对端有删除记录，需先确认恢复或删除。")
            if (textKeys.any { (v[it] as String).contains("asset:") }) {
                check(ensureAsset != null && v["kind"] != "folder") { "附件尚未同步，已保留本机内容。" }
                collectAssets(v, required)
            }
            if (trash != null && trash.has(head.node)) {
                return@map DesktopTrash.recover(head, trash.getJSONObject(head.node), owners[head.node], stillDeleted)
            }
            if (head.node !in local) {
                if (v["kind"] == "folder") {
                    checkFolderHistory(head, known)
                    return@map Plan(head, update = false, insert = true)
                }
                check(v["kind"] in setOf("topic", "material") &&
                    v["todoStart"] is Map<*, *> && (head.node in owners || v["parentId"] in folders)) {
                    "新增普通卡需要可核对的待办归属和首次排程。"
                }
                checkNewHistory(head, known)
                return@map Plan(head, update = false, insert = true, folderId = owners[head.node])
            }
            val card = local.getValue(head.node)
            val folder = v["kind"] == "folder"
            if (restored && !folder) check(card["folderId"] == owners.getValue(head.node)) {
                "待办卡所属文件夹与父链不一致。"
            }
            val baseId = bases[head.node]
            val before = if (baseId == null) v else {
                val old = known[baseId] ?: error("对端缺少本机已确认版本。")
                check(old.node == head.node)
                if (!folder && old.id != head.id) checkCardHistory(head, old, known)
                old.value ?: error("本机版本已删除。")
            }
            val parent = card["parentId"] ?: if (folder) null else card["folderId"]
            // 首次留存与改型同批时，还须在发送前和提交时核对留存操作。仅合并原问答，拒绝夹带编辑、移位或来源变更。
            if (!folder && card["kind"] == "cloze" && v["kind"] in setOf("topic", "material")) {
                val front = before["content"] as String
                val back = before["answer"] as String
                val merged = if (back.isEmpty()) front else front + "\n\n---\n\n" + back
                val tags = card["tags"] as? List<*> ?: error("缺少本机标签。")
                val held = card["retentionSource"] == "review" && tags.count { it == "hold" } == 1 && card["enabled"] == false
                val entering = "retentionSource" !in card && "hold" !in tags && card["enabled"] == true
                check(baseId != null && head.parents == listOf(baseId) && before["kind"] == "cloze" &&
                    before["parentId"] == parent && before["sourceId"] == null && card["sourceId"] == null &&
                    before["anchor"] == null && card["anchor"] == null &&
                    integer(card["priority"] ?: 5) == integer(before["priority"]) &&
                    (card["position"] == null || integer(card["position"]) == integer(before["position"])) &&
                    keys.all { it in listOf("kind", "content", "answer") || before[it] == v[it] } &&
                    textKeys.all { card[it] == before[it] } && v["answer"] == "" && v["content"] == merged &&
                    (held || entering) && card["readingEnabled"] == false &&
                    card["readingPointsProtected"] != true && "readingPointLedger" !in card &&
                    (card["readingPoints"] == null || card["readingPoints"] == emptyList<Any>() || back.isEmpty()) &&
                    local.values.none { it["sourceId"] == head.node }) {
                    "留存改型缺少共同版本或卡片另有改动，已保留原状。"
                }
                return@map Plan(head, true, converted = true)
            }
            // 来源已清空（sourceId 为 null）的版本即使残留锚点也按“无锚点”比对，与桌面语义一致。
            fun effectiveAnchor(version: Map<*, *>): Any? = if (version["sourceId"] == null) null else version["anchor"]
            val localAnchor = if (folder || card["sourceId"] == null) null
                else SourceAnchor.parse(card["kind"], card["sourceId"], card["anchor"])
            val remoteAnchor = if (folder) null else effectiveAnchor(v)
            val anchorChanged = !folder && localAnchor != remoteAnchor
            check(!anchorChanged || (baseId != null && localAnchor == effectiveAnchor(before))) {
                "卡片来源选区有改动或缺少共同版本，已保留双方内容。"
            }
            // 只有已确认的普通文件夹允许变更上级。整批目标路径已经过缺失与循环校验。
            val moving = folder && baseId != null && head.node != "folder:unfiled" &&
                before["parentId"] != v["parentId"]
            val sorting = folder && baseId != null && head.node != "folder:unfiled" &&
                before["position"] != v["position"]
            check(v["kind"] == card["kind"] && (moving || v["parentId"] == parent) &&
                card["sourceId"] == v["sourceId"] &&
                (folder || integer(card["priority"] ?: 5) == integer(v["priority"])) &&
                (sorting || card["position"] == null && !folder || integer(card["position"]) == integer(v["position"])) &&
                keys.all { it in textKeys || (anchorChanged && it == "anchor") ||
                    (it == "anchor" && !folder && effectiveAnchor(before) == effectiveAnchor(v)) ||
                    (moving && it == "parentId") || (sorting && it == "position") || before[it] == v[it] }) {
                "卡片位置、类型或属性有差异，已保留本机数据。"
            }
            if (folder) {
                check(v["content"] == "" && v["answer"] == "")
                if (baseId != null && baseId != head.id) checkFolderHistory(head, known, baseId as String)
            }
            val fields = if (folder) listOf("title", "parentId", "position") else textKeys
            val update = fields.any { card[it] != v[it] } || anchorChanged
            check(!update || (baseId != null && fields.all { card[it] == before[it] })) {
                "本机内容有改动或缺少共同版本，已保留双方内容。"
            }
            if (update) {
                check(card["readingPointsProtected"] != true &&
                    (card["readingPoints"] == null || card["readingPoints"] == emptyList<Any>()) &&
                    (card["tags"] as? List<*>)?.contains("hold") != true) {
                    "卡片含阅读点或留存判断，请在桌面核对。"
                }
                // 仍被历史引用的附件不可因改文而丢失。逐卡核对，不能借用其他卡的摘要。
                if (textKeys.any { (before[it] as String).contains("asset:") }) {
                    val prior = mutableSetOf<String>()
                    val current = mutableSetOf<String>()
                    collectAssets(before, prior)
                    collectAssets(v, current)
                    check(current.containsAll(prior)) { "附件已移除或替换，请在桌面核对。" }
                }
            }
            Plan(head, update)
        }
        // 整批通过后才下载，同一摘要在正文和答案中只校验一次。
        if (ensureAsset != null) required.forEach(ensureAsset)
        return plans
    }
}
