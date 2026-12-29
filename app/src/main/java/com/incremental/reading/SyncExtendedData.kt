package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/**
 * 同步数据扩展通道（对齐 PC mobile-text / readingPoints / clear-history / decisions）：
 * - 手机纯文本编辑推送（/sync/content/mobile-text）；
 * - 阅读点逐页拉取与按高亮规则自动收敛（/sync/content/points）；
 * - 清除历史因果标记交换（/sync/clear-history）；
 * - 排程冲突裁决双向交换（/sync/decisions）。
 */
internal object SyncExtendedData {
    private val assetMarker = Regex("""!\[\[asset:([a-f0-9]{64})(?:\|[^\]\r\n]*)?\]\]""")

    data class TextEditUpload(
        val node: String,
        val parent: String,
        val title: String,
        val content: String,
        val answer: String,
    )

    private fun extractAssets(text: String): List<String>? {
        if (assetMarker.replace(text, "").contains("asset:")) return null
        return assetMarker.findAll(text).map { it.value }.toList()
    }

    /** 找出手机在已确认版本上修改了标题/正文/答案、且无新增待传附件的卡片。 */
    fun pendingTextEdits(
        versions: List<ContentChecks.Version>,
        local: Map<String, Map<*, *>>,
        bases: Map<*, *>,
        attachmentNodes: Set<String>,
    ): List<TextEditUpload> = ContentChecks.heads(versions).mapNotNull { head ->
        if (head.node in attachmentNodes) return@mapNotNull null
        val card = local[head.node] ?: return@mapNotNull null
        val before = head.value ?: return@mapNotNull null
        if (bases[head.node] != head.id || card["kind"] == "folder") return@mapNotNull null
        if (before["sourceId"] != null || before["anchor"] != null) return@mapNotNull null
        if (card["sourceId"] != null || card["anchor"] != null) return@mapNotNull null
        val title = card["title"] as? String ?: return@mapNotNull null
        val content = card["content"] as? String ?: return@mapNotNull null
        val answer = card["answer"] as? String ?: return@mapNotNull null
        val oldTitle = before["title"] as? String ?: return@mapNotNull null
        val oldContent = before["content"] as? String ?: return@mapNotNull null
        val oldAnswer = before["answer"] as? String ?: return@mapNotNull null
        if (title == oldTitle && content == oldContent && answer == oldAnswer) return@mapNotNull null
        if (title.contains("asset:")) return@mapNotNull null
        if (card["readingPointsProtected"] == true || (card["tags"] as? List<*>)?.contains("hold") == true) {
            return@mapNotNull null
        }
        val oldFront = extractAssets(oldContent) ?: return@mapNotNull null
        val oldBack = extractAssets(oldAnswer) ?: return@mapNotNull null
        val newFront = extractAssets(content) ?: return@mapNotNull null
        val newBack = extractAssets(answer) ?: return@mapNotNull null
        val known = (oldFront + oldBack).toSet()
        if ((newFront + newBack).any { it !in known }) return@mapNotNull null
        TextEditUpload(head.node, head.id, title, content, answer)
    }

    /** 逐页拉取桌面阅读点事件并与本地卡片合并；无事件时不解析整库快照，多 head 按确定性事件 ID 自动收敛，不登记冲突。 */
    fun syncReadingPoints(db: Db, client: SyncClient): Boolean {
        if (!client.peerSupportsReadingPoints) return false
        val fetched = LinkedHashMap<String, JSONArray>()
        var after: String? = null
        do {
            val page = client.post("/sync/content/points", JSONObject().put("after", after ?: JSONObject.NULL))
            val items = page.optJSONArray("items") ?: break
            var prev = after
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val cardId = item.optString("id", "")
                if (cardId.isBlank() || (prev != null && cardId <= prev)) break
                prev = cardId
                val remoteEvents = item.optJSONArray("events") ?: continue
                if (remoteEvents.length() > 0) fetched[cardId] = remoteEvents
            }
            val next = page.opt("next")
            after = if (next == null || next === JSONObject.NULL) null else next as String
        } while (after != null)
        if (fetched.isEmpty()) return false
        return SyncConflicts.editSnapshot(db, rebuildScale = false) { root ->
            val cardsArr = root.optJSONArray("cards") ?: return@editSnapshot false
            val cardsById = HashMap<String, JSONObject>(cardsArr.length())
            for (i in 0 until cardsArr.length()) {
                val c = cardsArr.getJSONObject(i)
                cardsById[c.getString("id")] = c
            }
            var anyChanged = false
            for ((cardId, remoteEvents) in fetched) {
                val card = cardsById[cardId] ?: continue
                if (mergeCardReadingPoints(db, card, cardId, remoteEvents)) anyChanged = true
            }
            anyChanged
        }
    }

    private fun mergeCardReadingPoints(db: Db, card: JSONObject, cardId: String, remoteEvents: JSONArray): Boolean {
        val ledger = card.optJSONObject("readingPointLedger") ?: JSONObject()
            .put("document", JSONObject.NULL)
            .put("events", JSONArray())
            .put("shown", JSONArray())
        val existingArr = ledger.optJSONArray("events") ?: JSONArray()
        val byEvent = LinkedHashMap<String, JSONObject>()
        for (i in 0 until existingArr.length()) {
            val ev = existingArr.getJSONObject(i)
            val id = ev.optString("event", "")
            if (id.isNotBlank()) byEvent[id] = ev
        }
        val beforeCount = byEvent.size
        for (i in 0 until remoteEvents.length()) {
            val ev = remoteEvents.optJSONObject(i) ?: continue
            val id = ev.optString("event", "")
            if (id.isNotBlank() && !byEvent.containsKey(id)) byEvent[id] = ev
        }
        if (byEvent.size == beforeCount) return false

        val mergedArr = JSONArray()
        val superseded = HashSet<String>()
        val byPoint = LinkedHashMap<String, MutableList<JSONObject>>()
        for (ev in byEvent.values) {
            mergedArr.put(ev)
            val p = ev.optString("parent", "")
            if (p.isNotBlank() && p != "null") superseded.add(p)
            val pid = ev.optString("point", "")
            if (pid.isNotBlank()) byPoint.getOrPut(pid) { mutableListOf() }.add(ev)
        }
        val shownIds = JSONArray()
        val activePoints = JSONArray()
        for ((pid, rows) in byPoint) {
            val heads = rows.filter { it.optString("event") !in superseded }
            if (heads.size == 1) {
                val head = heads[0]
                if (!head.isNull("value")) {
                    shownIds.put(head.getString("event"))
                    activePoints.put(head.getJSONObject("value"))
                }
            } else if (heads.size > 1) {
                // 阅读点与其他高亮遵循相同规则：不单独计数、分栏或发起裁决，按事件 ID 确定性选定主 head 自动收敛，完整 ledger 历史保留。
                val ordered = heads.sortedByDescending { it.optString("event") }
                val main = ordered.firstOrNull { !it.isNull("value") } ?: ordered.first()
                if (!main.isNull("value")) {
                    shownIds.put(main.getString("event"))
                    activePoints.put(main.getJSONObject("value"))
                }
            }
        }
        ledger.put("events", mergedArr).put("shown", shownIds)
        card.put("readingPointLedger", ledger)
        card.put("readingPoints", activePoints)
        return true
    }

    /** 拉取桌面清除历史因果标记与裁决记录，持久化到本地供审计与冲突核对。 */
    fun syncClearHistory(db: Db, client: SyncClient) {
        if (!client.peerSupportsClearHistory) return
        for ((kind, kvKey) in listOf("markers" to "sync_clear_markers", "decisions" to "sync_clear_decisions")) {
            runCatching {
                val known = LinkedHashMap<String, JSONObject>()
                db.getKv(kvKey)?.let { raw ->
                    val arr = JSONArray(raw)
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        known[item.toString()] = item
                    }
                }
                val beforeSize = known.size
                var offset = 0
                while (true) {
                    val page = client.post(
                        "/sync/clear-history",
                        JSONObject().put("exchange", JSONObject().put("kind", kind).put("offset", offset)),
                    )
                    val items = page.optJSONArray("items") ?: break
                    for (i in 0 until items.length()) {
                        val item = items.optJSONObject(i) ?: continue
                        known[item.toString()] = item
                    }
                    if (!page.optBoolean("more", false) || items.length() == 0) break
                    offset += items.length()
                }
                if (known.size != beforeSize) {
                    val out = JSONArray()
                    known.values.forEach { out.put(it) }
                    db.setKv(kvKey, out.toString())
                }
            }
        }
    }

    /** 双向交换排程裁决（/sync/decisions）：推送本机已选裁决并拉取对端裁决自动消解冲突。 */
    fun syncScheduleDecisions(db: Db, client: SyncClient) {
        runCatching {
            val outboxRaw = db.getKv("sync_decisions_outbox")
            if (!outboxRaw.isNullOrBlank()) {
                val outbox = JSONArray(outboxRaw)
                if (outbox.length() > 0) {
                    val all = (0 until outbox.length()).map { outbox.getJSONObject(it) }
                    var allOk = true
                    for (batch in all.chunked(200)) {
                        val reply = client.post("/sync/decisions", JSONObject().put("decisions", JSONArray(batch)))
                        val errs = reply.optJSONArray("errors")
                        if (errs != null && errs.length() > 0) allOk = false
                    }
                    if (allOk) db.setKv("sync_decisions_outbox", "[]")
                }
            }
            val remote = client.post(
                "/sync/decisions",
                JSONObject().put("choiceRounds", 1).put("studyChanges", 1),
            ).optJSONArray("decisions") ?: return@runCatching
            if (remote.length() == 0) return@runCatching
            val known = LinkedHashMap<String, JSONObject>()
            db.getKv("sync_decisions_known")?.let { raw ->
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val pair = item.optJSONArray("pair")?.toString() ?: continue
                    known[pair] = item
                }
            }
            val resolvedPairs = HashSet<String>()
            for (i in 0 until remote.length()) {
                val d = remote.optJSONObject(i) ?: continue
                val pair = d.optJSONArray("pair")?.toString() ?: continue
                known[pair] = d
                resolvedPairs.add(pair)
            }
            val merged = JSONArray()
            known.values.forEach { merged.put(it) }
            db.setKv("sync_decisions_known", merged.toString())
            if (resolvedPairs.isNotEmpty()) SyncConflicts.pruneSchedulePairs(db, resolvedPairs)
        }
    }
}
