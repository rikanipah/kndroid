package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.math.max

/** 将 Anki 压缩包（.apkg / .colpkg）导入复习区（严格 FSRS-6，支持保留记忆数据与包含媒体独立开关）。 */
internal object AnkiImportCodec {
    private const val DAY_MS = 86_400_000L
    private const val DEFAULT_REVIEW_DECK_ID = "review-deck:default"
    private const val DEFAULT_TODO_FOLDER_ID = "folder:unfiled"
    private val imgSrcRegex = Regex("""<img\b[^>]*\bsrc\s*=\s*["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE)
    private val soundTagRegex = Regex("""\[sound:([^\]]+)\]""")
    private val clozeMarkupRegex = Regex("""\{\{c(\d+)::([\s\S]*?)(?:::([\s\S]*?))?\}\}""")
    private val htmlTagRegex = Regex("""<[^>]+>""")

    data class ImportResult(val decks: Int, val cards: Int, val history: Int, val media: Int, val batchTitle: String)

    fun importPackage(
        zipFile: File,
        root: JSONObject,
        db: Db,
        cacheDir: File,
        originalsDir: File,
        includeMemory: Boolean,
        includeMedia: Boolean,
        onAssetImported: (String) -> Unit,
    ): ImportResult {
        val tempDb = File.createTempFile("kn-anki-imp-", ".anki2", cacheDir)
        val mediaNameToAsset = HashMap<String, String>()
        var importedMedia = 0
        var importedDecks = 0
        var importedCards = 0
        var importedHistory = 0

        try {
            val mediaIndex = HashMap<String, String>()
            ZipFile(zipFile).use { zip ->
                val sqliteEntry = zip.getEntry("collection.anki21") ?: zip.getEntry("collection.anki2")
                if (sqliteEntry == null) {
                    if (zip.getEntry("collection.anki21b") != null) {
                        error("该 Anki 包采用新格式 Zstd 压缩（collection.anki21b），请在 Anki 导出时勾选「兼容旧版 Anki」或使用桌面端导入。")
                    }
                    error("所选 Anki 压缩包中缺少 collection.anki2 / collection.anki21 数据库。")
                }
                zip.getInputStream(sqliteEntry).use { input ->
                    tempDb.outputStream().use { out -> input.copyTo(out) }
                }
                if (includeMedia) {
                    zip.getEntry("media")?.let { mEntry ->
                        val rawMedia = zip.getInputStream(mEntry).bufferedReader(Charsets.UTF_8).readText().trim()
                        if (rawMedia.startsWith("{")) {
                            val obj = runCatching { JSONObject(rawMedia) }.getOrNull()
                            if (obj != null) {
                                val keys = obj.keys()
                                while (keys.hasNext()) {
                                    val k = keys.next()
                                    val name = obj.optString(k, "")
                                    if (name.isNotBlank()) mediaIndex[name] = k
                                }
                            }
                        }
                    }
                }

                fun installMedia(name: String): String? {
                    if (!includeMedia) return null
                    mediaNameToAsset[name]?.let { return it }
                    val key = mediaIndex[name] ?: return null
                    val entry = zip.getEntry(key) ?: return null
                    if (!originalsDir.isDirectory) originalsDir.mkdirs()
                    val part = File.createTempFile("anki-media-", ".part", originalsDir)
                    val digest = MessageDigest.getInstance("SHA-256")
                    try {
                        zip.getInputStream(entry).use { input ->
                            part.outputStream().use { out ->
                                val buf = ByteArray(16384)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    digest.update(buf, 0, n)
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                        val hex = digest.digest().joinToString("") { "%02x".format(it) }
                        val dest = File(originalsDir, hex)
                        if (!dest.exists()) {
                            check(part.renameTo(dest)) { "保存媒体附件失败。" }
                            importedMedia++
                            onAssetImported(hex)
                        } else {
                            part.delete()
                        }
                        mediaNameToAsset[name] = hex
                        return hex
                    } catch (e: Exception) {
                        part.delete()
                        throw e
                    }
                }

                val ankiDb = SQLiteDatabase.openDatabase(tempDb.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                try {
                    var crtSec = System.currentTimeMillis() / 1000L
                    var decksJson = JSONObject()
                    var modelsJson = JSONObject()
                    ankiDb.rawQuery("SELECT crt, decks, models FROM col LIMIT 1", null).use { c ->
                        if (c.moveToFirst()) {
                            crtSec = c.getLong(0)
                            decksJson = runCatching { JSONObject(c.getString(1) ?: "{}") }.getOrDefault(JSONObject())
                            modelsJson = runCatching { JSONObject(c.getString(2) ?: "{}") }.getOrDefault(JSONObject())
                        }
                    }

                    val settings = root.optJSONObject("settings") ?: JSONObject()
                    val defaultReviewEnabled = settings.optBoolean("defaultReviewEnabled", true)
                    val defaultTodoEnabled = settings.optBoolean("defaultTodoEnabled", true)
                    val decksArr = root.optJSONArray("decks") ?: JSONArray().also { root.put("decks", it) }
                    val foldersArr = root.optJSONArray("folders") ?: JSONArray().also { root.put("folders", it) }
                    val cardsArr = root.optJSONArray("cards") ?: JSONArray().also { root.put("cards", it) }
                    val logsArr = root.optJSONArray("logs") ?: JSONArray().also { root.put("logs", it) }

                    val batchTitle = nextBatchTitle(decksArr, if (defaultReviewEnabled) DEFAULT_REVIEW_DECK_ID else null)
                    val newCardIds = CoreNative.importCardIds()
                    val batchDeckId = "review-deck:anki-${UUID.randomUUID()}"
                    decksArr.put(
                        JSONObject().put("id", batchDeckId)
                            .put("parentId", if (defaultReviewEnabled) DEFAULT_REVIEW_DECK_ID else JSONObject.NULL)
                            .put("title", batchTitle).put("position", decksArr.length() + 1),
                    )
                    importedDecks++

                    val batchFolderId = "folder:anki-${UUID.randomUUID()}"
                    foldersArr.put(
                        JSONObject().put("id", batchFolderId)
                            .put("parentId", if (defaultTodoEnabled) DEFAULT_TODO_FOLDER_ID else JSONObject.NULL)
                            .put("title", batchTitle).put("position", foldersArr.length() + 1),
                    )

                    val deckPathCache = HashMap<String, String>()
                    fun resolveAnkiDeck(ankiDeckId: Long): String {
                        val rawName = decksJson.optJSONObject(ankiDeckId.toString())?.optString("name", "Default") ?: "Default"
                        val segs = rawName.split("::").map { it.trim() }.filter { it.isNotEmpty() }
                        if (segs.isEmpty() || (segs.size == 1 && segs[0].equals("Default", ignoreCase = true))) return batchDeckId
                        var parentId = batchDeckId
                        val acc = StringBuilder()
                        for (seg in segs) {
                            if (acc.isNotEmpty()) acc.append("::")
                            acc.append(seg)
                            parentId = deckPathCache.getOrPut(acc.toString()) {
                                val newId = "review-deck:anki-${UUID.randomUUID()}"
                                decksArr.put(
                                    JSONObject().put("id", newId).put("parentId", parentId)
                                        .put("title", seg).put("position", decksArr.length() + 1),
                                )
                                importedDecks++
                                newId
                            }
                        }
                        return parentId
                    }

                    val notesById = HashMap<Long, Triple<Long, String, String>>()
                    ankiDb.rawQuery("SELECT id, mid, flds, tags FROM notes", null).use { c ->
                        while (c.moveToNext()) notesById[c.getLong(0)] = Triple(c.getLong(1), c.getString(2) ?: "", c.getString(3) ?: "")
                    }

                    val revlogsByCid = HashMap<Long, MutableList<IntArray>>()
                    val revlogTimes = HashMap<Long, MutableList<Long>>()
                    if (includeMemory) {
                        runCatching {
                            ankiDb.rawQuery("SELECT id, cid, ease, ivl FROM revlog ORDER BY id ASC", null).use { c ->
                                while (c.moveToNext()) {
                                    val cid = c.getLong(1)
                                    revlogsByCid.getOrPut(cid) { ArrayList() }.add(intArrayOf(c.getInt(2).coerceIn(1, 4), c.getInt(3)))
                                    revlogTimes.getOrPut(cid) { ArrayList() }.add(c.getLong(0))
                                }
                            }
                        }
                    }

                    val nowMs = System.currentTimeMillis()
                    ankiDb.rawQuery("SELECT id, nid, did, ord, type, queue, due, ivl, reps, lapses, data FROM cards", null).use { c ->
                        while (c.moveToNext()) {
                            val cid = c.getLong(0)
                            val note = notesById[c.getLong(1)] ?: continue
                            val did = c.getLong(2)
                            val ord = c.getInt(3)
                            val cType = c.getInt(4)
                            val cQueue = c.getInt(5)
                            val cDue = c.getLong(6)
                            val cIvl = c.getInt(7)
                            val cReps = c.getInt(8)
                            val cLapses = c.getInt(9)
                            val cDataRaw = c.getString(10) ?: "{}"

                            val (mid, flds, rawTags) = note
                            val parts = flds.split('\u001f')
                            val isClozeModel = modelsJson.optJSONObject(mid.toString())?.optInt("type", 0) == 1
                            val rawFront = parts.getOrElse(0) { "" }
                            val rawBack = parts.getOrElse(1) { "" }
                            val frontMd = ankiHtmlToMd(if (isClozeModel) renderClozeText(rawFront, ord + 1, false) else rawFront, ::installMedia)
                            val backMd = if (isClozeModel) {
                                val revealed = ankiHtmlToMd(renderClozeText(rawFront, ord + 1, true), ::installMedia)
                                val extra = ankiHtmlToMd(rawBack, ::installMedia)
                                if (extra.isNotBlank()) "$revealed\n\n$extra" else revealed
                            } else ankiHtmlToMd(rawBack, ::installMedia)
                            val title = parts.getOrNull(2)?.trim().orEmpty().ifBlank {
                                frontMd.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(40) ?: "Anki 卡片"
                            }

                            val cardId = newCardIds.next()
                            val tags = JSONArray()
                            rawTags.trim().split(Regex("\\s+")).filter { it.isNotBlank() && it != "hold" && it != "buried" }.forEach { tags.put(it) }

                            val stage = if (!includeMemory) 0 else when (cType) { 1 -> 1; 2 -> 2; 3 -> 3; else -> 0 }
                            val dueAtMs = if (!includeMemory || stage == 0) nowMs else when (cQueue) {
                                2, 3 -> (crtSec + max(0L, cDue) * 86400L) * 1000L
                                1 -> if (cDue > 1_000_000_000L) cDue * 1000L else nowMs
                                else -> nowMs
                            }
                            val stateObj = JSONObject()
                            if (includeMemory && stage > 0) {
                                val dataObj = runCatching { JSONObject(cDataRaw) }.getOrDefault(JSONObject())
                                val stability = dataObj.optDouble("s", max(1.0, cIvl.toDouble()))
                                val difficulty = dataObj.optDouble("d", 5.0).coerceIn(1.0, 10.0)
                                val lastRevMs = revlogTimes[cid]?.lastOrNull() ?: (dueAtMs - max(1, cIvl) * DAY_MS)
                                stateObj
                                    .put("cardId", cardId).put("state", stage).put("reps", max(cReps, 1))
                                    .put("lapses", max(cLapses, 0)).put("learningStep", 0)
                                    .put("scheduledDays", max(0, cIvl)).put("finalIntervalDays", max(0, cIvl))
                                    .put("stability", stability).put("difficulty", difficulty)
                                    .put("dueAt", java.time.Instant.ofEpochMilli(dueAtMs).toString())
                                    .put("lastReviewAt", java.time.Instant.ofEpochMilli(lastRevMs).toString())
                                    .put("scheduleStatus", if (stage == 2) "review" else "learning")
                                    .put("dayLearning", if (cQueue == 3) 1 else 0)
                            }
                            val isSuspended = includeMemory && cQueue == -1
                            cardsArr.put(
                                JSONObject()
                                    .put("id", cardId).put("kind", "cloze")
                                    .put("parentId", batchFolderId).put("folderId", batchFolderId)
                                    .put("deckId", resolveAnkiDeck(did)).put("systemFolderId", JSONObject.NULL)
                                    .put("title", title).put("content", frontMd).put("answer", backMd)
                                    .put("revision", 1).put("enabled", !isSuspended).put("stage", stage)
                                    .put("dueAt", dueAtMs).put("buriedUntil", 0)
                                    .put("readingEnabled", isSuspended).put("readingDueAt", nowMs)
                                    .put("readingIntervalMs", DAY_MS).put("readingReps", 0).put("readingBuriedUntil", 0)
                                    .put("state", stateObj).put("tags", tags)
                                    .put("lapses", if (includeMemory) max(0, cLapses) else 0)
                                    .put("priority", settings.optInt("defaultPriority", 5))
                                    .put("algorithmVersion", "ts-fsrs/6.0.0:FSRS-6")
                                    .put("contentUpdatedAt", nowMs)
                                    .put("createdAt", java.time.Instant.ofEpochMilli(nowMs).toString()),
                            )
                            importedCards++

                            if (includeMemory) {
                                val rList = revlogsByCid[cid]
                                val tList = revlogTimes[cid]
                                if (rList != null && tList != null) {
                                    for (idx in rList.indices) {
                                        val atMs = tList[idx]
                                        val ease = rList[idx][0]
                                        val ivl = rList[idx][1]
                                        val evId = "anki-rev:$cardId:$atMs:$idx"
                                        val ivlDays = if (ivl < 0) -ivl / 86400.0 else ivl.toDouble()
                                        logsArr.put(JSONObject().put("eventId", evId).put("nodeId", cardId).put("reviewedAt", atMs).put("rating", ease).put("ivl", ivlDays))
                                        db.recordReviewOp(
                                            JSONObject().put("id", evId).put("kind", "fsrs").put("nodeId", cardId)
                                                .put("reviewedAt", atMs).put("rating", ease)
                                                .put("algorithmVersion", "ts-fsrs/6.0.0:FSRS-6")
                                                .put("beforeState", "null")
                                                .put("afterState", JSONObject().put("finalIntervalDays", ivlDays).toString())
                                                .put("details", JSONObject().put("anki", JSONObject().put("ivl", ivl)).toString()),
                                        )
                                        importedHistory++
                                    }
                                }
                            }
                        }
                    }
                    return ImportResult(importedDecks, importedCards, importedHistory, importedMedia, batchTitle)
                } finally {
                    ankiDb.close()
                }
            }
        } finally {
            tempDb.delete()
        }
    }

    private fun nextBatchTitle(arr: JSONArray, parentId: String?): String {
        val existing = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val p = o.optString("parentId", "").takeIf { it.isNotBlank() && it != "null" }
            if (p == parentId) existing.add(o.optString("title", ""))
        }
        var n = 1
        while (existing.contains("导入($n)")) n++
        return "导入($n)"
    }

    private fun renderClozeText(raw: String, ord: Int, reveal: Boolean): String =
        clozeMarkupRegex.replace(raw) { m ->
            val num = m.groupValues[1].toIntOrNull() ?: 1
            val answer = m.groupValues[2]
            val hint = m.groupValues[3]
            if (num != ord) answer
            else if (reveal) "**$answer**"
            else if (hint.isNotBlank()) "[$hint]" else "[...]"
        }

    private fun ankiHtmlToMd(html: String, installMedia: (String) -> String?): String {
        var text = imgSrcRegex.replace(html) { m ->
            val name = m.groupValues[1].trim()
            val aid = installMedia(name) ?: return@replace ""
            val enc = runCatching { URLEncoder.encode(name, "UTF-8") }.getOrDefault(name)
            "![[asset:$aid|ir-name=$enc]]"
        }
        text = soundTagRegex.replace(text) { m ->
            val name = m.groupValues[1].trim()
            val aid = installMedia(name) ?: return@replace ""
            val enc = runCatching { URLEncoder.encode(name, "UTF-8") }.getOrDefault(name)
            "![[asset:$aid|ir-name=$enc]]"
        }
        return text
            .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""</(?:div|p|li|h[1-6])>""", RegexOption.IGNORE_CASE), "\n")
            .replace(htmlTagRegex, "")
            .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").replace("&quot;", "\"")
            .replace(Regex("""\n{3,}"""), "\n\n").trim()
    }
}
