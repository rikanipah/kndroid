package com.incremental.reading

import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * 纯 Kotlin / org.json 选择性卡片导出（保留/移动）与导入合并到现有独立资料库引擎。
 * 严格保持 PC 往返不变量（ID 前缀、正序号位置、状态 cardId、确定性事件 ID、参数防火墙隔离）。
 */
internal object SelectiveTransfer {
    const val DEFAULT_TODO_FOLDER = "folder:unfiled"
    const val DEFAULT_REVIEW_DECK = "review-deck:default"
    const val DEFAULT_SYSTEM_FOLDER = "system-folder:default"

    private val EXPORTABLE_STUDY_SETTING_KEYS = setOf(
        "desiredRetention", "maximumInterval", "enableShortTerm", "fsrsVersion", "fsrsWeights",
        "learningSteps", "relearningSteps", "easyDays", "ignoreRevlogsBefore", "leechThreshold",
        "leechAction", "prerequisiteReviewDays", "newPerDay", "reviewPerDay", "readingPerDay",
        "dayStartHour", "readingInitialDays", "readingLaterDays", "laterThreshold", "laterAction",
        "laterFolders", "readingPendingDays", "readingEasyDays", "shareEasyDays", "readingFuzz",
        "newCardWaitDays", "newCardSortBaseDays", "defaultPriority", "learnAheadMinutes",
        "newReviewOrder", "newOrder", "reviewOrder", "newCardsIgnoreReviewLimit",
        "newCardGatherOrder", "learningStepFuzz", "directoryDispersion", "loadBalance",
        "reviewFuzz", "interdayLearningMix",
        "showHardRating", "showEasyRating", "buryNew", "buryReview", "buryLearning"
    )

    private val DECK_OVERRIDE_KEYS = listOf(
        "desiredRetention", "maximumInterval", "enableShortTerm", "fsrsVersion",
        "fsrsWeights", "learningSteps", "relearningSteps", "easyDays",
        "ignoreRevlogsBefore", "leechThreshold", "leechAction",
        "prerequisiteReviewDays", "newPerDay", "reviewPerDay"
    )

    data class ExportSelection(
        val cardIds: Set<String> = emptySet(),
        val folderIds: Set<String> = emptySet(),
        val deckIds: Set<String> = emptySet(),
        val systemFolderIds: Set<String> = emptySet(),
        val includeDescendants: Boolean = true,
        val mode: String = "keep",
        val includeParameters: Boolean = false
    )

    data class ExportResult(
        val snapshot: String,
        val reviews: JSONArray,
        val exportedCardIds: Set<String>,
        val exportedFolderIds: Set<String>,
        val removableFolderIds: Set<String>,
        val exportedDeckIds: Set<String>,
        val exportedSystemFolderIds: Set<String>,
        val assetIds: Set<String>
    )

    data class MoveCleanupResult(
        val snapshot: String,
        val removedCardIds: Set<String>,
        val removedFolderIds: Set<String>,
        val removedAssetIds: Set<String>
    )

    data class MergePreview(
        val name: String,
        val cards: Int,
        val folders: Int,
        val decks: Int,
        val systemFolders: Int,
        val assets: Int,
        val reviews: Int,
        val hasParameters: Boolean,
        val nextBatchTitle: String
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("mergePreview", true)
            .put("name", name)
            .put("cards", cards)
            .put("folders", folders)
            .put("decks", decks)
            .put("systemFolders", systemFolders)
            .put("assets", assets)
            .put("reviews", reviews)
            .put("hasParameters", hasParameters)
            .put("nextBatchTitle", nextBatchTitle)
    }

    data class MergeResult(
        val snapshot: String,
        val remappedGrades: JSONArray,
        val folderTitle: String,
        val todoContainerId: String,
        val reviewContainerId: String?,
        val systemContainerId: String?,
        val importedCards: Int,
        val importedFolders: Int,
        val importedDecks: Int,
        val importedSystemFolders: Int,
        val importedAssets: Set<String>,
        val importedReviews: Int
    )

    fun parseSelection(payloadJson: String): ExportSelection {
        val obj = JSONObject(payloadJson)
        fun readIdSet(key: String): Set<String> {
            val arr = obj.optJSONArray(key) ?: return emptySet()
            val out = linkedSetOf<String>()
            for (i in 0 until arr.length()) {
                val id = arr.optString(i, "").trim()
                if (id.isNotEmpty()) out.add(id)
            }
            return out
        }
        val mode = obj.optString("mode", "keep").trim()
        require(mode == "keep" || mode == "move") { "无效的导出模式。" }
        return ExportSelection(
            cardIds = readIdSet("cardIds"),
            folderIds = readIdSet("folderIds"),
            deckIds = readIdSet("deckIds"),
            systemFolderIds = readIdSet("systemFolderIds"),
            includeDescendants = obj.optBoolean("includeDescendants", true),
            mode = mode,
            includeParameters = obj.optBoolean("includeParameters", false)
        )
    }

    internal fun mergedEventId(todoContainerId: String, oldEventId: String): String {
        val payload = listOf("kasaneri:transfer:event", todoContainerId, oldEventId)
            .joinToString(",", "[", "]") { ContentChecks.quote(it) }
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return "ml_" + digest.take(32)
    }

    private fun cloneValue(value: Any): Any = when (value) {
        is JSONObject -> JSONObject(value.toString())
        is JSONArray -> JSONArray(value.toString())
        else -> value
    }

    private fun optNullableString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val s = obj.optString(key, "")
        return s.ifBlank { null }
    }

    private fun hasNonEmptyState(card: JSONObject): Boolean {
        val state = card.optJSONObject("state") ?: return false
        return state.length() > 0
    }

    private fun isReviewCard(card: JSONObject): Boolean =
        card.optString("kind") == "cloze" || hasNonEmptyState(card)

    private fun defaultTodoFolderRow() = JSONObject()
        .put("id", DEFAULT_TODO_FOLDER).put("parentId", JSONObject.NULL)
        .put("title", "默认").put("position", -999999)

    private fun defaultReviewDeckRow() = JSONObject()
        .put("id", DEFAULT_REVIEW_DECK).put("parentId", JSONObject.NULL)
        .put("title", "默认牌组").put("position", -999999)

    private fun defaultSystemFolderRow() = JSONObject()
        .put("id", DEFAULT_SYSTEM_FOLDER).put("parentId", JSONObject.NULL)
        .put("title", "默认体系").put("position", -999999)

    private fun rows(array: JSONArray?): List<JSONObject> =
        if (array == null) emptyList() else (0 until array.length()).map { array.getJSONObject(it) }

    private fun expandContainerSubtrees(
        allRows: List<JSONObject>,
        seedIds: Set<String>
    ): Set<String> {
        if (seedIds.isEmpty()) return emptySet()
        val result = linkedSetOf<String>()
        result.addAll(seedIds)
        val byParent = allRows.groupBy { optNullableString(it, "parentId") }
        val queue = ArrayDeque(result)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (child in byParent[cur].orEmpty()) {
                val cid = child.getString("id")
                if (result.add(cid)) queue.add(cid)
            }
        }
        return result
    }

    private fun retainWithAncestors(
        allRows: List<JSONObject>,
        byId: Map<String, JSONObject>,
        neededIds: Set<String>,
        defaultId: String,
        defaultFactory: () -> JSONObject
    ): Pair<JSONArray, Set<String>> {
        val retainedIds = linkedSetOf<String>()
        for (id in neededIds) {
            var cur: String? = id
            val visited = hashSetOf<String>()
            while (cur != null && visited.add(cur)) {
                if (cur in byId || cur == defaultId) {
                    retainedIds.add(cur)
                }
                cur = byId[cur]?.let { optNullableString(it, "parentId") }
            }
        }
        val out = JSONArray()
        val emitted = hashSetOf<String>()
        for (row in allRows) {
            val id = row.getString("id")
            if (id in retainedIds && emitted.add(id)) {
                out.put(JSONObject(row.toString()))
            }
        }
        if (defaultId in retainedIds && emitted.add(defaultId)) {
            out.put(defaultFactory())
        }
        return out to emitted
    }

    fun nextBatchTitle(targetSnapshot: String): String {
        val root = JSONObject(targetSnapshot)
        val used = hashSetOf<String>()
        fun collectDirectChildren(arrayKey: String, parentId: String) {
            for (row in rows(root.optJSONArray(arrayKey))) {
                if (optNullableString(row, "parentId") == parentId) {
                    used.add(row.optString("title", ""))
                }
            }
        }
        collectDirectChildren("folders", DEFAULT_TODO_FOLDER)
        collectDirectChildren("decks", DEFAULT_REVIEW_DECK)
        collectDirectChildren("systemFolders", DEFAULT_SYSTEM_FOLDER)
        var n = 1
        while ("导入($n)" in used) n++
        return "导入($n)"
    }

    private fun hasExportableParameters(sourceRoot: JSONObject): Boolean {
        val settings = sourceRoot.optJSONObject("settings")
        if (settings != null) {
            for (rawKey in settings.keys()) {
                val key = rawKey as String
                if (key !in EXPORTABLE_STUDY_SETTING_KEYS) continue
                if (key == "laterFolders") {
                    val lf = settings.optJSONObject("laterFolders")
                    if (lf != null && lf.length() > 0) return true
                } else {
                    return true
                }
            }
        }
        val deckSettings = sourceRoot.optJSONObject("deckSettings")
        if (deckSettings != null) {
            for (rawKey in deckSettings.keys()) {
                val key = rawKey as String
                val entry = deckSettings.optJSONObject(key)
                if (entry != null && entry.length() > 0) return true
            }
        }
        return false
    }

    // A desktop restore may offer an alternate snapshot with deleted cards restored.
    // Merging always uses the live rows, for both the preview and the staged import.
    // 仅在全部摘录均随卡导入时重建首次摘录关系。已绑定卡号的版本历史仍须独立导入。
    private fun checkReadingBindings(root: JSONObject) {
        val cards = rows(root.optJSONArray("cards"))
        val byId = cards.associateBy { it.getString("id") }
        check(cards.size == byId.size)
        val logged = rows(root.optJSONArray("readingLogs")).groupBy { it.getString("nodeId") }
        for ((id,card) in byId) {
            if (card.has("readingPointLedger")) {
                check(card.get("readingPointsProtected") == true)
                val points = card.optJSONArray("readingPoints") ?: JSONArray()
                check(points.length() <= 200 && points.toString().length <= 65536)
                DesktopPoints.current(card,points)
                DesktopPoints.rebind(id,id,JSONObject(card.getJSONObject("readingPointLedger").toString()))
            } else check(!card.optBoolean("readingPointsProtected")) { "缺少阅读点历史，请先在原库核对。" }
            if (!card.has("readingExcerpt")) {
                check(!card.optBoolean("readingPendingGrade")) { "缺少首摘凭据，无法合并。" }
                continue
            }
            val proof = card.getJSONObject("readingExcerpt")
            val pending = proof.getJSONObject("pending")
            val more = if (proof.has("additional")) proof.getJSONArray("additional") else JSONArray()
            check(card.get("readingEnabled") == true)
            if (proof.has("history") || id in logged) {
                ExcerptMerge.replay(card,JSONObject(proof.toString()),logged[id].orEmpty(),id,
                    card.getString("folderId"),pending.getString("childId"),null)
            } else check(id !in logged && card.get("readingPendingGrade") == true &&
                card.get("readingReps") == 0 && card.isNull("readingLastAt") &&
                card.get("readingDueAt") == pending.get("dueAt") && card.get("readingIntervalMs") == pending.get("intervalMs")) {
                "首摘评价历史不完整，请导入为独立新库。"
            }
            val event = proof.get("event") as String
            fun integer(value: Any): Long {
                check(value is Int || value is Long)
                return (value as Number).toLong().also { check(it in 0L..9007199254740991L) }
            }
            val interval = integer(pending.get("intervalMs"))
            check(interval in 86400000L..3650L*86400000 && interval % 86400000L == 0L &&
                integer(pending.get("dueAt")) <= 8640000000000000L &&
                card.optLong("readingBuriedUntil") == 0L && card.getJSONObject("readingOrigin").get("paused") == false)
            check(UUID.fromString(event).toString() == event && integer(proof.get("start")) >= 0 &&
                integer(pending.get("triggeredAt")) > 0 && pending.length() == 4 &&
                proof.length() == 3 + listOf("history","additional").count { proof.has(it) })
            val seen = hashSetOf<String>()
            for (i in -1 until more.length()) {
                val child = (if (i < 0) pending.get("childId") else more.get(i)) as String
                check(child != id && seen.add(child) && byId[child]?.opt("parentId") == id) {
                    "请连同首次摘录及追加摘录一起合并。"
                }
            }
        }
    }

    fun planForMerge(inspected: PortableLibrary.Plan): PortableLibrary.Plan {
        val plan = inspected.kept ?: inspected
        return if (plan.fileHistory.isEmpty()) plan else plan.copy(
            ids = PortableLibrary.cardAssets(plan.snapshot), fileHistory = emptyList())
    }

    fun inspectMergePreview(targetSnapshot: String, plan: PortableLibrary.Plan): MergePreview {
        val sourceRoot = JSONObject(plan.snapshot)
        checkReadingBindings(sourceRoot)
        val srcCardsArr = sourceRoot.optJSONArray("cards") ?: JSONArray()
        val activeCardIds = linkedSetOf<String>()
        for (i in 0 until srcCardsArr.length()) {
            activeCardIds.add(srcCardsArr.getJSONObject(i).getString("id"))
        }
        val liveAssets = PortableLibrary.cardAssets(JSONObject().put("cards", srcCardsArr).toString())
        var activeReviews = 0
        for (i in 0 until plan.grades.length()) {
            if (plan.grades.getJSONObject(i).optString("nodeId") in activeCardIds) activeReviews++
        }
        return MergePreview(
            name = plan.name,
            cards = activeCardIds.size,
            folders = sourceRoot.optJSONArray("folders")?.length() ?: 0,
            decks = sourceRoot.optJSONArray("decks")?.length() ?: 0,
            systemFolders = sourceRoot.optJSONArray("systemFolders")?.length() ?: 0,
            assets = liveAssets.size,
            reviews = activeReviews,
            hasParameters = hasExportableParameters(sourceRoot),
            nextBatchTitle = nextBatchTitle(targetSnapshot)
        )
    }

    fun buildSelectiveExport(
        snapshot: String,
        reviews: JSONArray,
        selection: ExportSelection
    ): ExportResult = buildSelectiveExport(snapshot, selection) { cardIds ->
        val filtered = JSONArray()
        for (i in 0 until reviews.length()) {
            val op = reviews.getJSONObject(i)
            if (op.optString("nodeId") in cardIds) {
                filtered.put(JSONObject(op.toString()))
            }
        }
        filtered
    }

    fun buildSelectiveExport(
        snapshot: String,
        selection: ExportSelection,
        reviewsForCards: (Set<String>) -> JSONArray
    ): ExportResult {
        require(selection.mode == "keep" || selection.mode == "move") { "无效的导出模式。" }
        val root = JSONObject(snapshot)
        val allCards = rows(root.optJSONArray("cards"))
        val allFolders = rows(root.optJSONArray("folders"))
        val allDecks = rows(root.optJSONArray("decks"))
        val allSystemFolders = rows(root.optJSONArray("systemFolders"))

        val cardsById = allCards.associateBy { it.getString("id") }
        val foldersById = allFolders.associateBy { it.getString("id") }
        val decksById = allDecks.associateBy { it.getString("id") }
        val systemFoldersById = allSystemFolders.associateBy { it.getString("id") }

        val validSeedFolders = selection.folderIds.filterTo(linkedSetOf()) { it in foldersById || it == DEFAULT_TODO_FOLDER }
        val validSeedDecks = selection.deckIds.filterTo(linkedSetOf()) { it in decksById || it == DEFAULT_REVIEW_DECK }
        val validSeedSystemFolders = selection.systemFolderIds.filterTo(linkedSetOf()) { it in systemFoldersById || it == DEFAULT_SYSTEM_FOLDER }

        val expandedFolderIds = expandContainerSubtrees(allFolders, validSeedFolders)
        val expandedDeckIds = expandContainerSubtrees(allDecks, validSeedDecks)
        val expandedSystemFolderIds = expandContainerSubtrees(allSystemFolders, validSeedSystemFolders)

        val removableFolderIds = expandedFolderIds.filterTo(linkedSetOf()) { it != DEFAULT_TODO_FOLDER && it in foldersById }

        val exportedCardIds = linkedSetOf<String>()
        for (id in selection.cardIds) {
            if (id in cardsById) exportedCardIds.add(id)
        }
        for (card in allCards) {
            val id = card.getString("id")
            val folderId = optNullableString(card, "folderId") ?: DEFAULT_TODO_FOLDER
            // Containers always include their full subtree. Only Todo card edges are optional.
            if (folderId in expandedFolderIds) exportedCardIds.add(id)
            if (isReviewCard(card)) {
                val deckId = optNullableString(card, "deckId") ?: DEFAULT_REVIEW_DECK
                if (deckId in expandedDeckIds) {
                    exportedCardIds.add(id)
                }
            }
            val sysFolderId = optNullableString(card, "systemFolderId")
            if (sysFolderId != null && sysFolderId in expandedSystemFolderIds) {
                exportedCardIds.add(id)
            }
        }

        if (selection.includeDescendants && exportedCardIds.isNotEmpty()) {
            val childrenByParent = allCards.groupBy { optNullableString(it, "parentId") }
            val queue = ArrayDeque(exportedCardIds)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                for (child in childrenByParent[cur].orEmpty()) {
                    val cid = child.getString("id")
                    if (exportedCardIds.add(cid)) queue.add(cid)
                }
            }
        }

        check(exportedCardIds.isNotEmpty()) { "未选中可导出的卡片。" }

        val neededFolderIds = linkedSetOf<String>()
        neededFolderIds.addAll(expandedFolderIds.filter { it in foldersById || it == DEFAULT_TODO_FOLDER })
        val neededDeckIds = linkedSetOf<String>()
        neededDeckIds.addAll(expandedDeckIds.filter { it in decksById || it == DEFAULT_REVIEW_DECK })
        val neededSystemFolderIds = linkedSetOf<String>()
        neededSystemFolderIds.addAll(expandedSystemFolderIds.filter { it in systemFoldersById || it == DEFAULT_SYSTEM_FOLDER })

        for (id in exportedCardIds) {
            val card = cardsById.getValue(id)
            card.optJSONObject("readingExcerpt")?.let {
                val more = it.optJSONArray("additional") ?: JSONArray()
                check(it.getJSONObject("pending").getString("childId") in exportedCardIds &&
                    (0 until more.length()).all { i -> more.getString(i) in exportedCardIds }) {
                    "首摘卡需连同首次及追加摘录一起导出。"
                }
            }
            neededFolderIds.add(optNullableString(card, "folderId") ?: DEFAULT_TODO_FOLDER)
            if (isReviewCard(card)) {
                neededDeckIds.add(optNullableString(card, "deckId") ?: DEFAULT_REVIEW_DECK)
            }
            val sysFolder = optNullableString(card, "systemFolderId")
            if (sysFolder != null) neededSystemFolderIds.add(sysFolder)
        }

        val (retainedFoldersArr, retainedFolderIds) = retainWithAncestors(
            allFolders, foldersById, neededFolderIds, DEFAULT_TODO_FOLDER, ::defaultTodoFolderRow
        )
        val (retainedDecksArr, retainedDeckIds) = retainWithAncestors(
            allDecks, decksById, neededDeckIds, DEFAULT_REVIEW_DECK, ::defaultReviewDeckRow
        )
        val (retainedSystemFoldersArr, retainedSystemFolderIds) = retainWithAncestors(
            allSystemFolders, systemFoldersById, neededSystemFolderIds, DEFAULT_SYSTEM_FOLDER, ::defaultSystemFolderRow
        )

        val exportedCardsArr = JSONArray()
        for (card in allCards) {
            val id = card.getString("id")
            if (id !in exportedCardIds) continue
            val clone = JSONObject(card.toString())
            val folderId = optNullableString(clone, "folderId") ?: DEFAULT_TODO_FOLDER
            clone.put("folderId", folderId)

            val parentId = optNullableString(clone, "parentId")
            if (parentId != null && parentId !in exportedCardIds && parentId !in retainedFolderIds) {
                clone.put("parentId", folderId)
            }

            val sourceId = optNullableString(clone, "sourceId")
            if (sourceId != null && sourceId !in exportedCardIds) {
                clone.remove("sourceId")
                clone.remove("anchor")
            }

            val sysFolder = optNullableString(clone, "systemFolderId")
            val sysParent = optNullableString(clone, "systemParentId")
            if (sysFolder == null) {
                if (clone.has("systemParentId")) clone.put("systemParentId", JSONObject.NULL)
            } else if (sysParent != null) {
                val parentCard = cardsById[sysParent]
                val parentSysFolder = parentCard?.let { optNullableString(it, "systemFolderId") }
                if (sysParent !in exportedCardIds || parentSysFolder != sysFolder) {
                    clone.put("systemParentId", JSONObject.NULL)
                }
            }

            if (!isReviewCard(clone)) {
                val deckId = optNullableString(clone, "deckId")
                if (deckId != null && deckId !in retainedDeckIds) {
                    clone.put("deckId", DEFAULT_REVIEW_DECK)
                }
            }

            exportedCardsArr.put(clone)
        }

        val exportedRelations = JSONArray()
        for (rel in rows(root.optJSONArray("relations"))) {
            val p = rel.optString("parentId", "")
            val c = rel.optString("childId", "")
            if (p !in exportedCardIds || c !in exportedCardIds) continue
            val src = optNullableString(rel, "sourceId")
            if (src != null && src != p && src != c) continue
            exportedRelations.put(JSONObject(rel.toString()))
        }

        val exportedPrerequisites = JSONArray()
        for (pre in rows(root.optJSONArray("prerequisites"))) {
            val preId = pre.optString("prerequisiteId", "")
            val depId = pre.optString("dependentId", "")
            if (preId in exportedCardIds && depId in exportedCardIds) {
                exportedPrerequisites.put(JSONObject(pre.toString()))
            }
        }

        val exportedLogs = JSONArray()
        for (log in rows(root.optJSONArray("logs"))) {
            if (log.optString("nodeId", "") in exportedCardIds) {
                exportedLogs.put(JSONObject(log.toString()))
            }
        }

        val exportedReadingLogs = JSONArray()
        for (log in rows(root.optJSONArray("readingLogs"))) {
            if (log.optString("nodeId", "") in exportedCardIds) {
                exportedReadingLogs.put(JSONObject(log.toString()))
            }
        }

        val rawScopedReviews = reviewsForCards(exportedCardIds)
        val exportedReviews = JSONArray()
        for (i in 0 until rawScopedReviews.length()) {
            val op = rawScopedReviews.getJSONObject(i)
            if (op.optString("nodeId", "") in exportedCardIds) {
                exportedReviews.put(JSONObject(op.toString()))
            }
        }

        val outSettings = JSONObject()
        val outDeckSettings = JSONObject()
        if (selection.includeParameters) {
            val srcSettings = root.optJSONObject("settings")
            if (srcSettings != null) {
                for (rawKey in srcSettings.keys()) {
                    val key = rawKey as String
                    if (key !in EXPORTABLE_STUDY_SETTING_KEYS) continue
                    if (key == "laterFolders") {
                        val srcLf = srcSettings.optJSONObject("laterFolders") ?: continue
                        val filteredLf = JSONObject()
                        for (lfKeyRaw in srcLf.keys()) {
                            val folderId = lfKeyRaw as String
                            if (folderId !in retainedFolderIds) continue
                            val rule = srcLf.optJSONObject(folderId) ?: continue
                            val cleanRule = sanitizeLaterFolderRule(rule)
                            if (cleanRule.length() > 0) filteredLf.put(folderId, cleanRule)
                        }
                        if (filteredLf.length() > 0) outSettings.put("laterFolders", filteredLf)
                    } else {
                        outSettings.put(key, cloneValue(srcSettings.get(key)))
                    }
                }
            }
            val srcDeckSettings = root.optJSONObject("deckSettings")
            if (srcDeckSettings != null) {
                for (rawKey in srcDeckSettings.keys()) {
                    val deckId = rawKey as String
                    if (deckId !in retainedDeckIds) continue
                    val entry = srcDeckSettings.optJSONObject(deckId) ?: continue
                    val cleanEntry = sanitizeDeckOverride(entry)
                    if (cleanEntry.length() > 0) outDeckSettings.put(deckId, cleanEntry)
                }
            }
        }

        val outRoot = JSONObject().apply {
            put("priorityScale", SyncProtocol.priorityScale(root))
            put("folders", retainedFoldersArr)
            put("decks", retainedDecksArr)
            put("systemFolders", retainedSystemFoldersArr)
            put("cards", exportedCardsArr)
            put("relations", exportedRelations)
            put("prerequisites", exportedPrerequisites)
            put("logs", exportedLogs)
            put("readingLogs", exportedReadingLogs)
            put("settings", outSettings)
            put("deckSettings", outDeckSettings)
        }
        val outSnapshot = outRoot.toString()
        val assetIds = PortableLibrary.cardAssets(outSnapshot)
        return ExportResult(
            snapshot = outSnapshot,
            reviews = exportedReviews,
            exportedCardIds = exportedCardIds,
            exportedFolderIds = retainedFolderIds,
            removableFolderIds = removableFolderIds,
            exportedDeckIds = retainedDeckIds,
            exportedSystemFolderIds = retainedSystemFolderIds,
            assetIds = assetIds
        )
    }

    fun applySelectiveMoveCleanup(
        snapshot: String,
        removedCardIds: Set<String>,
        removableFolderIds: Set<String>
    ): MoveCleanupResult {
        val root = JSONObject(snapshot)
        val liveFolders = rows(root.optJSONArray("folders"))
        val liveCards = rows(root.optJSONArray("cards"))
        val trashRows = OfflineTrash.rows(root)

        val liveFoldersById = liveFolders.associateBy { it.getString("id") }
        val liveCardsById = liveCards.associateBy { it.getString("id") }

        val actualRemovedFolders = removableFolderIds.filterTo(linkedSetOf()) {
            it != DEFAULT_TODO_FOLDER && it in liveFoldersById
        }
        val actualRemovedCards = removedCardIds.filterTo(linkedSetOf()) { it in liveCardsById }
        val removedAll = actualRemovedCards + actualRemovedFolders
        if (removedAll.isEmpty()) {
            return MoveCleanupResult(snapshot, emptySet(), emptySet(), emptySet())
        }

        val removedCardsArr = JSONArray()
        for (id in actualRemovedCards) removedCardsArr.put(liveCardsById.getValue(id))
        val candidateAssets = PortableLibrary.cardAssets(JSONObject().put("cards", removedCardsArr).toString())

        val survivingLiveFolderIds = liveFoldersById.keys - actualRemovedFolders
        val survivingLiveCardIds = liveCardsById.keys - actualRemovedCards

        val origParent = hashMapOf<String, String?>()
        for (folder in liveFolders) {
            origParent[folder.getString("id")] = optNullableString(folder, "parentId")
        }
        for (card in liveCards) {
            origParent[card.getString("id")] =
                optNullableString(card, "parentId") ?: optNullableString(card, "folderId")
        }
        for (node in trashRows) {
            val id = node.getString("id")
            origParent[id] = optNullableString(node, "parentId") ?: optNullableString(node, "folderId")
        }

        val trashFolderIds = trashRows.filterNot { it.has("kind") }.mapTo(hashSetOf()) { it.getString("id") }
        val trashCardIds = trashRows.filter { it.has("kind") }.mapTo(hashSetOf()) { it.getString("id") }

        fun nearestSurvivingAncestor(startParent: String?, isCard: Boolean, allowTrash: Boolean): String? {
            var cur = startParent
            val visited = hashSetOf<String>()
            while (cur != null && visited.add(cur)) {
                if (cur !in removedAll) {
                    val valid = if (isCard) {
                        cur in survivingLiveCardIds || cur in survivingLiveFolderIds ||
                            (allowTrash && (cur in trashCardIds || cur in trashFolderIds))
                    } else {
                        cur in survivingLiveFolderIds || (allowTrash && cur in trashFolderIds)
                    }
                    if (valid) return cur
                }
                cur = origParent[cur]
            }
            return if (isCard) DEFAULT_TODO_FOLDER else null
        }

        var needDefaultTodo = false

        // 1. Reparent surviving live folders whose parent was removed.
        for (folder in liveFolders) {
            val id = folder.getString("id")
            if (id in actualRemovedFolders) continue
            val p = optNullableString(folder, "parentId")
            if (p != null && p in removedAll) {
                val target = nearestSurvivingAncestor(p, isCard = false, allowTrash = false)
                folder.put("parentId", target ?: JSONObject.NULL)
            }
        }

        // 2. Reparent surviving live cards whose immediate parent/folder was removed.
        val survivingCardsById = linkedMapOf<String, JSONObject>()
        for (card in liveCards) {
            val id = card.getString("id")
            if (id in actualRemovedCards) continue
            survivingCardsById[id] = card
            val origP = origParent[id]
            if (origP != null && origP in removedAll) {
                val target = nearestSurvivingAncestor(origP, isCard = true, allowTrash = false) ?: DEFAULT_TODO_FOLDER
                if (target in survivingLiveCardIds) {
                    card.put("parentId", target)
                } else {
                    if (target == DEFAULT_TODO_FOLDER) needDefaultTodo = true
                    card.put("parentId", JSONObject.NULL)
                    card.put("folderId", target)
                }
            }
        }

        // 3. Recompute / cascade effective folderId for all surviving live cards.
        val resolvedFolder = hashMapOf<String, String>()
        fun resolveLiveCardFolder(cardId: String): String {
            resolvedFolder[cardId]?.let { return it }
            val chain = mutableListOf<String>()
            val visited = hashSetOf<String>()
            var cur: String? = cardId
            var folder: String? = null
            while (true) {
                val idCur = cur ?: break
                if (!visited.add(idCur)) break
                val cached = resolvedFolder[idCur]
                if (cached != null) {
                    folder = cached
                    break
                }
                chain.add(idCur)
                val c = survivingCardsById[idCur] ?: break
                val p = optNullableString(c, "parentId")
                if (p != null && p in survivingCardsById) {
                    cur = p
                } else {
                    val directFolder = when {
                        p != null && p in survivingLiveFolderIds -> p
                        else -> optNullableString(c, "folderId")?.takeIf { it in survivingLiveFolderIds }
                            ?: DEFAULT_TODO_FOLDER.also { needDefaultTodo = true }
                    }
                    folder = directFolder
                    break
                }
            }
            val finalFolder = folder ?: DEFAULT_TODO_FOLDER.also { needDefaultTodo = true }
            for (cid in chain) {
                resolvedFolder[cid] = finalFolder
                survivingCardsById.getValue(cid).put("folderId", finalFolder)
            }
            return finalFolder
        }
        for (id in survivingCardsById.keys) resolveLiveCardFolder(id)

        // 4. Clear dangling sourceId+anchor and systemParentId on surviving live cards.
        for (card in survivingCardsById.values) {
            val src = optNullableString(card, "sourceId")
            if (src != null && src in actualRemovedCards) {
                card.remove("sourceId")
                card.remove("anchor")
            }
            val sysParent = optNullableString(card, "systemParentId")
            if (sysParent != null && sysParent in actualRemovedCards) {
                card.put("systemParentId", JSONObject.NULL)
            }
        }

        // 5. Reparent & sanitize surviving offlineTrash nodes.
        val trashById = trashRows.associateBy { it.getString("id") }
        for (node in trashRows) {
            val id = node.getString("id")
            val isCard = node.has("kind")
            val origP = origParent[id]
            if (origP != null && origP in removedAll) {
                val target = nearestSurvivingAncestor(origP, isCard = isCard, allowTrash = true)
                if (isCard) {
                    val dest = target ?: DEFAULT_TODO_FOLDER
                    if (dest in survivingCardsById) {
                        node.put("parentId", dest)
                        node.put("folderId", survivingCardsById.getValue(dest).getString("folderId"))
                    } else if (dest in trashCardIds) {
                        node.put("parentId", dest)
                    } else {
                        if (dest == DEFAULT_TODO_FOLDER) needDefaultTodo = true
                        node.put("parentId", JSONObject.NULL)
                        node.put("folderId", dest)
                    }
                } else {
                    node.put("parentId", target ?: JSONObject.NULL)
                }
            }
            if (isCard) {
                val src = optNullableString(node, "sourceId")
                if (src != null && src in actualRemovedCards) {
                    node.remove("sourceId")
                    node.remove("anchor")
                }
                val sysParent = optNullableString(node, "systemParentId")
                if (sysParent != null && sysParent in actualRemovedCards) {
                    node.put("systemParentId", JSONObject.NULL)
                }
            }
            if (node.opt("trashBatchRoot") in removedAll) node.remove("trashBatchRoot")
            val promoted = node.optJSONArray("trashChildren")
            if (promoted != null) {
                val keptPromoted = JSONArray()
                for (i in 0 until promoted.length()) {
                    val item = promoted.getJSONObject(i)
                    if (item.optString("id") !in removedAll) keptPromoted.put(item)
                }
                if (keptPromoted.length() == 0) node.remove("trashChildren") else node.put("trashChildren", keptPromoted)
            }
        }

        // Cascade folderId through trash card subtrees as well.
        if (trashRows.isNotEmpty()) {
            val validFolders = survivingLiveFolderIds + trashFolderIds + setOf(DEFAULT_TODO_FOLDER)
            val resolvedTrashFolder = hashMapOf<String, String>()
            for (start in trashCardIds) {
                if (start in resolvedTrashFolder) continue
                val path = linkedSetOf<String>()
                var id = start
                var folder: String? = null
                while (folder == null) {
                    check(path.add(id)) { "回收站卡片的父子关系存在循环，已取消移动。" }
                    val node = trashById.getValue(id)
                    val parent = optNullableString(node, "parentId")
                    folder = when {
                        parent != null && parent in survivingCardsById -> survivingCardsById.getValue(parent).getString("folderId")
                        parent != null && parent in resolvedTrashFolder -> resolvedTrashFolder.getValue(parent)
                        parent != null && parent in trashCardIds -> { id = parent; continue }
                        parent != null && parent in validFolders -> parent
                        else -> optNullableString(node, "folderId")?.takeIf { it in validFolders }
                            ?: DEFAULT_TODO_FOLDER.also { needDefaultTodo = true }
                    }
                }
                for (cardId in path) {
                    resolvedTrashFolder[cardId] = folder
                    trashById.getValue(cardId).put("folderId", folder)
                }
            }
        }

        // 6. Write pruned arrays back to root.
        val keptFoldersArr = JSONArray()
        var hasDefaultTodo = false
        for (folder in liveFolders) {
            val id = folder.getString("id")
            if (id in actualRemovedFolders) continue
            if (id == DEFAULT_TODO_FOLDER) hasDefaultTodo = true
            keptFoldersArr.put(folder)
        }
        if (needDefaultTodo && !hasDefaultTodo) {
            keptFoldersArr.put(defaultTodoFolderRow())
        }
        if (root.has("folders") || keptFoldersArr.length() > 0) root.put("folders", keptFoldersArr)

        val keptCardsArr = JSONArray()
        for (card in liveCards) {
            if (card.getString("id") !in actualRemovedCards) keptCardsArr.put(card)
        }
        root.put("cards", keptCardsArr)

        fun filterArray(key: String, predicate: (JSONObject) -> Boolean) {
            if (!root.has(key)) return
            val src = root.getJSONArray(key)
            val next = JSONArray()
            for (i in 0 until src.length()) {
                val row = src.getJSONObject(i)
                if (predicate(row)) next.put(row)
            }
            root.put(key, next)
        }

        filterArray("logs") { it.optString("nodeId", "") !in actualRemovedCards }
        filterArray("readingLogs") { it.optString("nodeId", "") !in actualRemovedCards }
        filterArray("relations") { rel ->
            rel.optString("parentId", "") !in actualRemovedCards &&
                rel.optString("childId", "") !in actualRemovedCards &&
                optNullableString(rel, "sourceId") !in actualRemovedCards
        }
        filterArray("prerequisites") { pre ->
            pre.optString("prerequisiteId", "") !in actualRemovedCards &&
                pre.optString("dependentId", "") !in actualRemovedCards
        }

        val laterFolders = root.optJSONObject("settings")?.optJSONObject("laterFolders")
        if (laterFolders != null) {
            for (fid in actualRemovedFolders) laterFolders.remove(fid)
        }

        if (trashRows.isNotEmpty()) {
            val remainingTrash = OfflineTrash.rows(root)
            OfflineTrash.followParents(root, remainingTrash)
            OfflineTrash.checkParents(root, remainingTrash)
        }

        val nextSnapshot = root.toString()
        val survivingAssets = PortableLibrary.cardAssets(nextSnapshot)
        val removedAssetIds = candidateAssets - survivingAssets
        return MoveCleanupResult(
            snapshot = nextSnapshot,
            removedCardIds = actualRemovedCards,
            removedFolderIds = actualRemovedFolders,
            removedAssetIds = removedAssetIds
        )
    }

    fun mergeIntoExisting(
        targetSnapshot: String,
        sourcePlan: PortableLibrary.Plan,
        adoptParameters: Boolean
    ): MergeResult {
        val targetRoot = JSONObject(targetSnapshot)
        val sourceRoot = JSONObject(sourcePlan.snapshot)
        checkReadingBindings(sourceRoot)

        val targetFolders = targetRoot.optJSONArray("folders") ?: JSONArray().also { targetRoot.put("folders", it) }
        val targetDecks = targetRoot.optJSONArray("decks") ?: JSONArray().also { targetRoot.put("decks", it) }
        val targetSystemFolders = targetRoot.optJSONArray("systemFolders")
            ?: JSONArray().also { targetRoot.put("systemFolders", it) }
        val targetCards = targetRoot.optJSONArray("cards") ?: JSONArray().also { targetRoot.put("cards", it) }
        val targetRelations = targetRoot.optJSONArray("relations") ?: JSONArray().also { targetRoot.put("relations", it) }
        val targetPrerequisites = targetRoot.optJSONArray("prerequisites")
            ?: JSONArray().also { targetRoot.put("prerequisites", it) }
        val targetLogs = targetRoot.optJSONArray("logs") ?: JSONArray().also { targetRoot.put("logs", it) }
        val targetReadingLogs = targetRoot.optJSONArray("readingLogs")
            ?: JSONArray().also { targetRoot.put("readingLogs", it) }

        ensureDefaultRow(targetFolders, DEFAULT_TODO_FOLDER, ::defaultTodoFolderRow)
        ensureDefaultRow(targetDecks, DEFAULT_REVIEW_DECK, ::defaultReviewDeckRow)
        ensureDefaultRow(targetSystemFolders, DEFAULT_SYSTEM_FOLDER, ::defaultSystemFolderRow)

        val batchTitle = nextBatchTitle(targetRoot.toString())

        // Active source cards ONLY (ignore offlineTrash & offlineDefaultTrashAt completely).
        val srcCards = rows(sourceRoot.optJSONArray("cards"))
        val srcCardsById = srcCards.associateBy { it.getString("id") }
        val activeSrcCardIds = srcCardsById.keys
        val liveAssets = PortableLibrary.cardAssets(
            JSONObject().put("cards", sourceRoot.optJSONArray("cards") ?: JSONArray()).toString()
        )

        val srcFolders = rows(sourceRoot.optJSONArray("folders"))
        val srcDecks = rows(sourceRoot.optJSONArray("decks"))
        val srcSystemFolders = rows(sourceRoot.optJSONArray("systemFolders"))

        // 1. Todo batch root (ALWAYS created) + Todo folder remapping.
        val todoContainerId = "folder:" + UUID.randomUUID().toString()
        targetFolders.put(
            JSONObject()
                .put("id", todoContainerId)
                .put("parentId", DEFAULT_TODO_FOLDER)
                .put("title", batchTitle)
                .put("position", nextPosition(targetFolders, DEFAULT_TODO_FOLDER))
        )

        val srcFoldersToImport = mutableListOf<JSONObject>()
        var srcHasDefaultTodo = false
        for (f in srcFolders) {
            if (f.getString("id") == DEFAULT_TODO_FOLDER) srcHasDefaultTodo = true
            srcFoldersToImport.add(f)
        }
        val anyCardUsesDefaultTodo = srcCards.any { (optNullableString(it, "folderId") ?: DEFAULT_TODO_FOLDER) == DEFAULT_TODO_FOLDER }
        val anyFolderUsesDefaultTodo = srcFolders.any { optNullableString(it, "parentId") == DEFAULT_TODO_FOLDER }
        if (!srcHasDefaultTodo && (anyCardUsesDefaultTodo || anyFolderUsesDefaultTodo)) {
            srcFoldersToImport.add(0, defaultTodoFolderRow())
        }

        val (folderIdMap, importedTodoRootIds) = importContainerTree(
            srcRows = srcFoldersToImport,
            targetArray = targetFolders,
            batchRootId = todoContainerId,
            idPrefix = "folder:"
        )

        // 2. Review batch root (created if any cloze/review card OR any custom deck).
        val hasReviewCards = srcCards.any(::isReviewCard)
        val hasCustomDecks = srcDecks.any { it.getString("id") != DEFAULT_REVIEW_DECK }
        val needsReviewZone = hasReviewCards || hasCustomDecks
        var reviewContainerId: String? = null
        val deckIdMap: Map<String, String>
        val importedReviewRootIds: List<String>

        if (needsReviewZone) {
            reviewContainerId = "review-deck:" + UUID.randomUUID().toString()
            targetDecks.put(
                JSONObject()
                    .put("id", reviewContainerId)
                    .put("parentId", DEFAULT_REVIEW_DECK)
                    .put("title", batchTitle)
                    .put("position", nextPosition(targetDecks, DEFAULT_REVIEW_DECK))
            )
            val srcDecksToImport = mutableListOf<JSONObject>()
            var srcHasDefaultDeck = false
            for (d in srcDecks) {
                if (d.getString("id") == DEFAULT_REVIEW_DECK) srcHasDefaultDeck = true
                srcDecksToImport.add(d)
            }
            val anyCardUsesDefaultDeck = srcCards.any {
                isReviewCard(it) && (optNullableString(it, "deckId") ?: DEFAULT_REVIEW_DECK) == DEFAULT_REVIEW_DECK
            }
            val anyDeckUsesDefaultDeck = srcDecks.any { optNullableString(it, "parentId") == DEFAULT_REVIEW_DECK }
            if (!srcHasDefaultDeck && (anyCardUsesDefaultDeck || anyDeckUsesDefaultDeck)) {
                srcDecksToImport.add(0, defaultReviewDeckRow())
            }
            val imported = importContainerTree(
                srcRows = srcDecksToImport,
                targetArray = targetDecks,
                batchRootId = reviewContainerId,
                idPrefix = "review-deck:"
            )
            deckIdMap = imported.first
            importedReviewRootIds = imported.second
        } else {
            deckIdMap = emptyMap()
            importedReviewRootIds = emptyList()
        }

        // 3. System batch root (created if any system-attached card OR any custom systemFolder).
        val hasSystemCards = srcCards.any { optNullableString(it, "systemFolderId") != null }
        val hasCustomSystemFolders = srcSystemFolders.any { it.getString("id") != DEFAULT_SYSTEM_FOLDER }
        val needsSystemZone = hasSystemCards || hasCustomSystemFolders
        var systemContainerId: String? = null
        val systemFolderIdMap: Map<String, String>

        if (needsSystemZone) {
            systemContainerId = "system-folder:" + UUID.randomUUID().toString()
            targetSystemFolders.put(
                JSONObject()
                    .put("id", systemContainerId)
                    .put("parentId", DEFAULT_SYSTEM_FOLDER)
                    .put("title", batchTitle)
                    .put("position", nextPosition(targetSystemFolders, DEFAULT_SYSTEM_FOLDER))
            )
            val srcSystemToImport = mutableListOf<JSONObject>()
            var srcHasDefaultSystem = false
            for (sf in srcSystemFolders) {
                if (sf.getString("id") == DEFAULT_SYSTEM_FOLDER) srcHasDefaultSystem = true
                srcSystemToImport.add(sf)
            }
            val anyCardUsesDefaultSystem = srcCards.any { optNullableString(it, "systemFolderId") == DEFAULT_SYSTEM_FOLDER }
            val anySysUsesDefaultSystem = srcSystemFolders.any { optNullableString(it, "parentId") == DEFAULT_SYSTEM_FOLDER }
            if (!srcHasDefaultSystem && (anyCardUsesDefaultSystem || anySysUsesDefaultSystem)) {
                srcSystemToImport.add(0, defaultSystemFolderRow())
            }
            systemFolderIdMap = importContainerTree(
                srcRows = srcSystemToImport,
                targetArray = targetSystemFolders,
                batchRootId = systemContainerId,
                idPrefix = "system-folder:"
            ).first
        } else {
            systemFolderIdMap = emptyMap()
        }

        // 4. Cards remapping & live title deduplication.
        val nextSuffix = mutableMapOf<String,Int>()
        val existingLiveTitles = hashSetOf<String>()
        for (i in 0 until targetCards.length()) {
            existingLiveTitles.add(targetCards.getJSONObject(i).optString("title", ""))
        }

        val newCardIds = CoreNative.importCardIds()
        val cardIdMap = srcCards.associate { it.getString("id") to newCardIds.next() }

        val readingByCard = rows(sourceRoot.optJSONArray("readingLogs")).groupBy { it.getString("nodeId") }
        val fallbackTodoFolder = folderIdMap[DEFAULT_TODO_FOLDER] ?: todoContainerId
        val fallbackReviewDeck = deckIdMap[DEFAULT_REVIEW_DECK] ?: reviewContainerId ?: DEFAULT_REVIEW_DECK
        val fallbackSystemFolder = systemFolderIdMap[DEFAULT_SYSTEM_FOLDER] ?: systemContainerId

        for (oldCard in srcCards) {
            val oldId = oldCard.getString("id")
            val newId = cardIdMap.getValue(oldId)
            val clone = JSONObject(oldCard.toString())
            clone.put("id", newId)
            clone.put("title", deduplicateTitle(clone.optString("title", ""), existingLiveTitles, nextSuffix))

            val oldFolderId = optNullableString(clone, "folderId") ?: DEFAULT_TODO_FOLDER
            val newFolderId = folderIdMap[oldFolderId] ?: fallbackTodoFolder
            clone.optJSONObject("readingPointLedger")?.let { DesktopPoints.rebind(oldId,newId,it) }
            clone.optJSONObject("readingExcerpt")?.let { proof ->
                // 新库每个批次使用独立事件号，不与原库或先前导入的同一批次冲突。
                proof.put("event", UUID.randomUUID().toString())
                val pending = proof.getJSONObject("pending")
                val first = cardIdMap.getValue(pending.getString("childId"))
                if (proof.has("history")) ExcerptMerge.replay(oldCard,proof,readingByCard[oldId].orEmpty(),
                    newId,newFolderId,first,todoContainerId)
                pending.put("childId",first)
                proof.optJSONArray("additional")?.let { more ->
                    for (i in 0 until more.length()) more.put(i, cardIdMap.getValue(more.getString(i)))
                }
            }

            clone.put("folderId", newFolderId)

            val oldParentId = optNullableString(clone, "parentId")
            when {
                oldParentId == null -> clone.put("parentId", JSONObject.NULL)
                oldParentId in cardIdMap -> clone.put("parentId", cardIdMap.getValue(oldParentId))
                oldParentId in folderIdMap -> clone.put("parentId", folderIdMap.getValue(oldParentId))
                else -> clone.put("parentId", JSONObject.NULL)
            }

            if (isReviewCard(clone)) {
                val oldDeckId = optNullableString(clone, "deckId") ?: DEFAULT_REVIEW_DECK
                clone.put("deckId", deckIdMap[oldDeckId] ?: fallbackReviewDeck)
            } else {
                clone.put("deckId", DEFAULT_REVIEW_DECK)
            }

            val oldSysFolder = optNullableString(clone, "systemFolderId")
            if (oldSysFolder != null) {
                val newSysFolder = systemFolderIdMap[oldSysFolder] ?: fallbackSystemFolder
                clone.put("systemFolderId", newSysFolder ?: JSONObject.NULL)
                val oldSysParent = optNullableString(clone, "systemParentId")
                if (oldSysParent != null && oldSysParent in cardIdMap) {
                    val parentOldSysFolder = srcCardsById[oldSysParent]?.let { optNullableString(it, "systemFolderId") }
                    val parentNewSysFolder = parentOldSysFolder?.let { systemFolderIdMap[it] ?: fallbackSystemFolder }
                    if (parentNewSysFolder != null && parentNewSysFolder == newSysFolder) {
                        clone.put("systemParentId", cardIdMap.getValue(oldSysParent))
                    } else {
                        clone.put("systemParentId", JSONObject.NULL)
                    }
                } else {
                    clone.put("systemParentId", JSONObject.NULL)
                }
            } else {
                clone.put("systemFolderId", JSONObject.NULL)
                clone.put("systemParentId", JSONObject.NULL)
            }

            val oldSourceId = optNullableString(clone, "sourceId")
            if (oldSourceId != null) {
                val mappedSource = cardIdMap[oldSourceId]
                if (mappedSource != null) {
                    clone.put("sourceId", mappedSource)
                } else {
                    clone.remove("sourceId")
                    clone.remove("anchor")
                }
            }

            val stateObj = clone.optJSONObject("state")
            if (stateObj != null && stateObj.length() > 0 && stateObj.optString("cardId") == oldId) {
                stateObj.put("cardId", newId)
            }

            targetCards.put(clone)
        }

        // 5. Relations (active cards only, canonicalize undirected related edges so parentId < childId).
        val seenRelKeys = hashSetOf<String>()
        for (i in 0 until targetRelations.length()) {
            val r = targetRelations.getJSONObject(i)
            seenRelKeys.add("${r.optString("parentId")}|${r.optString("childId")}|${r.optString("kind")}")
        }
        for (rel in rows(sourceRoot.optJSONArray("relations"))) {
            val oldP = rel.optString("parentId", "")
            val oldC = rel.optString("childId", "")
            if (oldP !in activeSrcCardIds || oldC !in activeSrcCardIds) continue
            var newP = cardIdMap.getValue(oldP)
            var newC = cardIdMap.getValue(oldC)
            if (newP == newC) continue
            val clone = JSONObject(rel.toString())
            val kind = clone.optString("kind", "related")
            val role = optNullableString(clone, "relatedRole")
            if (kind == "related" && (role == null || role == "sibling") && newP > newC) {
                val tmp = newP
                newP = newC
                newC = tmp
            }
            clone.put("parentId", newP).put("childId", newC)
            val oldRelSrc = optNullableString(clone, "sourceId")
            if (oldRelSrc != null) {
                val mapped = cardIdMap[oldRelSrc]
                if (mapped != null && (mapped == newP || mapped == newC)) {
                    clone.put("sourceId", mapped)
                } else {
                    clone.remove("sourceId")
                    clone.remove("anchor")
                }
            }
            val key = "$newP|$newC|$kind"
            if (seenRelKeys.add(key)) targetRelations.put(clone)
        }

        // 6. Prerequisites (active cards only).
        val seenPreKeys = hashSetOf<String>()
        for (i in 0 until targetPrerequisites.length()) {
            val p = targetPrerequisites.getJSONObject(i)
            seenPreKeys.add("${p.optString("prerequisiteId")}|${p.optString("dependentId")}")
        }
        for (pre in rows(sourceRoot.optJSONArray("prerequisites"))) {
            val oldPre = pre.optString("prerequisiteId", "")
            val oldDep = pre.optString("dependentId", "")
            if (oldPre !in activeSrcCardIds || oldDep !in activeSrcCardIds) continue
            val newPre = cardIdMap.getValue(oldPre)
            val newDep = cardIdMap.getValue(oldDep)
            if (newPre == newDep) continue
            val key = "$newPre|$newDep"
            if (seenPreKeys.add(key)) {
                val clone = JSONObject(pre.toString())
                clone.put("prerequisiteId", newPre).put("dependentId", newDep)
                targetPrerequisites.put(clone)
            }
        }

        // 7. Logs & readingLogs (active cards only, deterministic event IDs).
        for (log in rows(sourceRoot.optJSONArray("logs"))) {
            val oldNodeId = log.optString("nodeId", "")
            if (oldNodeId !in activeSrcCardIds) continue
            val clone = JSONObject(log.toString())
            clone.put("nodeId", cardIdMap.getValue(oldNodeId))
            val oldEventId = optNullableString(clone, "eventId")
            if (oldEventId != null) {
                clone.put("eventId", mergedEventId(todoContainerId, oldEventId))
            }
            targetLogs.put(clone)
        }

        for (log in rows(sourceRoot.optJSONArray("readingLogs"))) {
            val oldNodeId = log.optString("nodeId", "")
            if (oldNodeId !in activeSrcCardIds) continue
            val clone = JSONObject(log.toString())
            clone.put("nodeId", cardIdMap.getValue(oldNodeId))
            val oldEventId = optNullableString(clone, "eventId")
            if (oldEventId != null) {
                clone.put("eventId", mergedEventId(todoContainerId, oldEventId))
            }
            targetReadingLogs.put(clone)
        }

        // 8. Review_log grades (active cards only, deterministic event IDs + internal JSON field rewrite).
        val remappedGrades = JSONArray()
        for (i in 0 until sourcePlan.grades.length()) {
            val op = sourcePlan.grades.getJSONObject(i)
            val oldNodeId = op.optString("nodeId", "")
            if (oldNodeId !in activeSrcCardIds) continue
            val newNodeId = cardIdMap.getValue(oldNodeId)
            val oldEventId = op.getString("id")
            val newEventId = mergedEventId(todoContainerId, oldEventId)

            val clone = JSONObject(op.toString())
            clone.put("id", newEventId)
            clone.put("nodeId", newNodeId)
            clone.put("beforeState", rewriteStateJson(op.optString("beforeState", "null"), oldNodeId, newNodeId))
            clone.put("afterState", rewriteStateJson(op.optString("afterState", "null"), oldNodeId, newNodeId))
            clone.put(
                "details",
                rewriteDetailsJson(
                    raw = op.optString("details", "{}"),
                    oldCardId = oldNodeId,
                    newCardId = newNodeId,
                    oldEventId = oldEventId,
                    newEventId = newEventId,
                    todoContainerId = todoContainerId,
                    deckIdMap = deckIdMap,
                    fallbackDeckId = if (needsReviewZone) fallbackReviewDeck else null
                )
            )
            remappedGrades.put(clone)
        }

        // 9. Parameter isolation, Todo laterFolders firewall, and optional adoptParameters.
        applyParameterIsolationAndAdoption(
            targetRoot = targetRoot,
            sourceRoot = sourceRoot,
            todoContainerId = todoContainerId,
            importedTodoRootIds = importedTodoRootIds,
            folderIdMap = folderIdMap,
            reviewContainerId = reviewContainerId,
            importedReviewRootIds = importedReviewRootIds,
            deckIdMap = deckIdMap,
            adoptParameters = adoptParameters
        )

        return MergeResult(
            snapshot = targetRoot.toString(),
            remappedGrades = remappedGrades,
            folderTitle = batchTitle,
            todoContainerId = todoContainerId,
            reviewContainerId = reviewContainerId,
            systemContainerId = systemContainerId,
            importedCards = cardIdMap.size,
            importedFolders = folderIdMap.size,
            importedDecks = deckIdMap.size,
            importedSystemFolders = systemFolderIdMap.size,
            importedAssets = liveAssets,
            importedReviews = remappedGrades.length()
        )
    }

    private fun ensureDefaultRow(array: JSONArray, defaultId: String, factory: () -> JSONObject) {
        for (i in 0 until array.length()) {
            if (array.getJSONObject(i).optString("id") == defaultId) return
        }
        array.put(factory())
    }

    private fun nextPosition(rows: JSONArray, parentId: String?): Long {
        var maxPos = 0L
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (optNullableString(row, "parentId") == parentId) {
                val pos = row.optLong("position", 0L)
                if (pos > maxPos) maxPos = pos
            }
        }
        return maxPos + 1L
    }

    private fun importContainerTree(
        srcRows: List<JSONObject>,
        targetArray: JSONArray,
        batchRootId: String,
        idPrefix: String
    ): Pair<Map<String, String>, List<String>> {
        if (srcRows.isEmpty()) return emptyMap<String, String>() to emptyList()
        val idMap = linkedMapOf<String, String>()
        for (row in srcRows) {
            val oldId = row.getString("id")
            if (oldId !in idMap) {
                idMap[oldId] = idPrefix + UUID.randomUUID().toString()
            }
        }

        // Group by new parentId, sorting siblings by (original position, original id) to preserve order,
        // and assign strictly positive sequential positions >= 1 (NEVER -999999).
        data class MappedRow(val oldRow: JSONObject, val newId: String, val newParentId: String)
        val mapped = srcRows.map { row ->
            val oldId = row.getString("id")
            val oldParent = optNullableString(row, "parentId")
            val newParent = if (oldParent != null && oldParent in idMap) idMap.getValue(oldParent) else batchRootId
            MappedRow(row, idMap.getValue(oldId), newParent)
        }

        val byNewParent = mapped.groupBy { it.newParentId }
        val rootChildren = mutableListOf<String>()

        for ((parentId, group) in byNewParent) {
            val sorted = group.sortedWith(
                compareBy<MappedRow> { it.oldRow.optLong("position", 0L) }
                    .thenBy { it.oldRow.getString("id") }
            )
            sorted.forEachIndexed { idx, item ->
                val pos = (idx + 1).toLong()
                val title = item.oldRow.optString("title", "").ifBlank { "未命名" }
                targetArray.put(
                    JSONObject()
                        .put("id", item.newId)
                        .put("parentId", parentId)
                        .put("title", title)
                        .put("position", pos)
                )
                if (parentId == batchRootId) rootChildren.add(item.newId)
            }
        }

        return idMap to rootChildren
    }

    private fun deduplicateTitle(rawTitle: String, usedTitles: MutableSet<String>, nextSuffix: MutableMap<String,Int>): String {
        if (usedTitles.add(rawTitle)) return rawTitle
        var n = nextSuffix[rawTitle] ?: 2
        while (true) {
            val candidate = "$rawTitle($n)"
            if (usedTitles.add(candidate)) {
                nextSuffix[rawTitle] = n + 1
                return candidate
            }
            n++
        }
    }

    private fun rewriteStateJson(raw: String, oldCardId: String, newCardId: String): String {
        if (raw.isBlank() || raw == "null") return raw
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return raw
        if (obj.optString("cardId") == oldCardId) obj.put("cardId", newCardId)
        return obj.toString()
    }

    private fun rewriteDetailsJson(
        raw: String,
        oldCardId: String,
        newCardId: String,
        oldEventId: String,
        newEventId: String,
        todoContainerId: String,
        deckIdMap: Map<String, String>,
        fallbackDeckId: String?
    ): String {
        if (raw.isBlank() || raw == "null") return raw
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return raw
        obj.optJSONObject("revlog")?.let { revlog ->
            if (revlog.optString("cardId") == oldCardId) revlog.put("cardId", newCardId)
        }
        val oldDeckId = optNullableString(obj, "deckId")
        if (oldDeckId != null) {
            val mappedDeck = deckIdMap[oldDeckId] ?: fallbackDeckId
            if (mappedDeck != null) obj.put("deckId", mappedDeck)
        }
        val oldParentEventId = optNullableString(obj, "parentEventId")
        if (oldParentEventId != null) {
            obj.put("parentEventId", mergedEventId(todoContainerId, oldParentEventId))
        }
        obj.optJSONObject("clearObservation")?.let { obs ->
            if (obs.optString("cardId") == oldCardId) obs.put("cardId", newCardId)
            if (obs.optString("eventId") == oldEventId) obs.put("eventId", newEventId)
            val prev = optNullableString(obs, "previous")
            if (prev != null) obs.put("previous", mergedEventId(todoContainerId, prev))
        }
        return obj.toString()
    }

    private fun sanitizeLaterFolderRule(rule: JSONObject): JSONObject {
        val out = JSONObject()
        if (rule.has("threshold")) {
            val t = rule.opt("threshold")
            if (t is Int && t in 0..1000000) out.put("threshold", t)
            else if (t is Number && t.toInt() in 0..1000000) out.put("threshold", t.toInt())
        }
        if (rule.has("action")) {
            val a = rule.opt("action")
            if (a == "hold" || a == "tag") out.put("action", a)
        }
        return out
    }

    private fun sanitizeDeckOverride(entry: JSONObject): JSONObject {
        val out = JSONObject()
        for (key in DECK_OVERRIDE_KEYS) {
            if (!entry.has(key)) continue
            val v = cloneValue(entry.get(key))
            if (DeckProfiles.valid(key, v)) out.put(key, v)
        }
        if (!out.has("fsrsVersion") && out.optJSONArray("fsrsWeights")?.length() in setOf(17, 19, 21)) {
            out.put("fsrsVersion", "FSRS-6")
        }
        if (out.length() > 0 && runCatching { DeckProfiles.checkModel(out) }.isFailure) {
            out.remove("fsrsWeights")
        }
        return out
    }

    private fun applyParameterIsolationAndAdoption(
        targetRoot: JSONObject,
        sourceRoot: JSONObject,
        todoContainerId: String,
        importedTodoRootIds: List<String>,
        folderIdMap: Map<String, String>,
        reviewContainerId: String?,
        importedReviewRootIds: List<String>,
        deckIdMap: Map<String, String>,
        adoptParameters: Boolean
    ) {
        val existingTargetSettings = targetRoot.optJSONObject("settings")
        val existingTargetLaterFolders = existingTargetSettings?.optJSONObject("laterFolders")
        val targetUnfiledLater = existingTargetLaterFolders?.optJSONObject(DEFAULT_TODO_FOLDER)

        fun ensureTargetLaterFolders(): JSONObject {
            val settings = targetRoot.optJSONObject("settings")
                ?: JSONObject().also { targetRoot.put("settings", it) }
            return settings.optJSONObject("laterFolders")
                ?: JSONObject().also { settings.put("laterFolders", it) }
        }

        // 1. ALWAYS add Todo laterFolders firewall on todoContainerId if target has laterFolders["folder:unfiled"].
        if (targetUnfiledLater != null) {
            val targetGlobalThreshold = existingTargetSettings.optInt("laterThreshold", 8).coerceIn(0, 1000000)
            val targetGlobalAction = existingTargetSettings.optString("laterAction", "hold")
                .takeIf { it == "hold" || it == "tag" } ?: "hold"
            val firewall = JSONObject()
                .put("threshold", targetGlobalThreshold)
                .put("action", targetGlobalAction)
            ensureTargetLaterFolders().put(todoContainerId, firewall)
        }

        if (!adoptParameters) return

        val srcSettings = sourceRoot.optJSONObject("settings")

        // 2. Adopt Todo laterFolders + source global later defaults onto imported root folders.
        if (srcSettings != null) {
            val srcLaterFolders = srcSettings.optJSONObject("laterFolders")
            if (srcLaterFolders != null && srcLaterFolders.length() > 0) {
                val targetLf = ensureTargetLaterFolders()
                for (rawKey in srcLaterFolders.keys()) {
                    val oldFolderId = rawKey as String
                    val newFolderId = folderIdMap[oldFolderId] ?: continue
                    val rule = srcLaterFolders.optJSONObject(oldFolderId) ?: continue
                    val clean = sanitizeLaterFolderRule(rule)
                    if (clean.length() > 0) targetLf.put(newFolderId, clean)
                }
            }

            if (srcSettings.has("laterThreshold") || srcSettings.has("laterAction")) {
                val srcThreshold = if (srcSettings.has("laterThreshold")) {
                    srcSettings.optInt("laterThreshold", 8).coerceIn(0, 1000000)
                } else 8
                val srcAction = srcSettings.optString("laterAction", "hold")
                    .takeIf { it == "hold" || it == "tag" } ?: "hold"
                val targetLf = ensureTargetLaterFolders()
                val roots = if (importedTodoRootIds.isNotEmpty()) importedTodoRootIds else listOf(todoContainerId)
                for (rootId in roots) {
                    val mergedRule = targetLf.optJSONObject(rootId)?.let { JSONObject(it.toString()) } ?: JSONObject()
                    if (!mergedRule.has("threshold")) mergedRule.put("threshold", srcThreshold)
                    if (!mergedRule.has("action")) mergedRule.put("action", srcAction)
                    targetLf.put(rootId, mergedRule)
                }
            }
        }

        // 3. Adopt Review deckSettings + normalized source review settings onto imported root decks.
        if (reviewContainerId != null) {
            val normalizedSourceReview = if (srcSettings != null) sanitizeDeckOverride(srcSettings) else JSONObject()
            val srcDeckSettings = sourceRoot.optJSONObject("deckSettings")

            val hasAnything = normalizedSourceReview.length() > 0 ||
                (srcDeckSettings != null && srcDeckSettings.length() > 0)
            if (hasAnything) {
                val targetDeckSettings = targetRoot.optJSONObject("deckSettings")
                    ?: JSONObject().also { targetRoot.put("deckSettings", it) }

                // First copy explicit source per-deck settings.
                if (srcDeckSettings != null) {
                    for (rawKey in srcDeckSettings.keys()) {
                        val oldDeckId = rawKey as String
                        val newDeckId = deckIdMap[oldDeckId] ?: continue
                        val entry = srcDeckSettings.optJSONObject(oldDeckId) ?: continue
                        val clean = sanitizeDeckOverride(entry)
                        if (clean.length() > 0) targetDeckSettings.put(newDeckId, clean)
                    }
                }

                // Then apply normalized source global review settings as base on imported root decks.
                if (normalizedSourceReview.length() > 0) {
                    val roots = if (importedReviewRootIds.isNotEmpty()) importedReviewRootIds else listOf(reviewContainerId)
                    for (rootDeckId in roots) {
                        val combined = JSONObject(normalizedSourceReview.toString())
                        val specific = targetDeckSettings.optJSONObject(rootDeckId)
                        if (specific != null) {
                            for (kRaw in specific.keys()) {
                                val k = kRaw as String
                                combined.put(k, cloneValue(specific.get(k)))
                            }
                            if (runCatching { DeckProfiles.checkModel(combined) }.isFailure) {
                                combined.remove("fsrsWeights")
                            }
                        }
                        if (combined.length() > 0) targetDeckSettings.put(rootDeckId, combined)
                    }
                }
            }
        }
    }
}
