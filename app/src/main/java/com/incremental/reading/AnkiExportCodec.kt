package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** 将当前资料库检测卡、牌组与可选 FSRS-6 记忆历史及媒体导出为 Anki 集合包（.colpkg）。 */
internal object AnkiExportCodec {
    private const val DEFAULT_REVIEW_DECK_ID = "review-deck:default"
    private val assetRefRegex = Regex("""!\[\[asset:([a-f0-9]{64})(?:\|([^\]]*))?\]\]""")
    private val htmlTagRegex = Regex("""<[^>]+>""")

    data class ExportResult(val decks: Int, val cards: Int, val reviews: Int, val media: Int)

    private val ANKI_SCHEMA = listOf(
        "CREATE TABLE col(id integer primary key,crt integer,mod integer,scm integer,ver integer,dty integer,usn integer,ls integer,conf text,models text,decks text,dconf text,tags text)",
        "CREATE TABLE notes(id integer primary key,guid text,mid integer,mod integer,usn integer,tags text,flds text,sfld integer,csum integer,flags integer,data text)",
        "CREATE TABLE cards(id integer primary key,nid integer,did integer,ord integer,mod integer,usn integer,type integer,queue integer,due integer,ivl integer,factor integer,reps integer,lapses integer,left integer,odue integer,odid integer,flags integer,data text)",
        "CREATE TABLE revlog(id integer primary key,cid integer,usn integer,ease integer,ivl integer,lastIvl integer,factor integer,time integer,type integer)",
        "CREATE TABLE graves(usn integer,oid integer,type integer)",
        "CREATE INDEX ix_notes_usn ON notes(usn)",
        "CREATE INDEX ix_cards_usn ON cards(usn)",
        "CREATE INDEX ix_revlog_usn ON revlog(usn)",
        "CREATE INDEX ix_cards_nid ON cards(nid)",
        "CREATE INDEX ix_cards_sched ON cards(did,queue,due)",
        "CREATE INDEX ix_revlog_cid ON revlog(cid)",
        "CREATE INDEX ix_notes_csum ON notes(csum)",
    )

    fun exportColpkg(
        root: JSONObject,
        db: Db,
        cacheDir: File,
        outZipFile: File,
        includeMemory: Boolean,
        includeMedia: Boolean,
        resolveAssetFile: (String) -> File?,
        resolveAssetKind: (String) -> String,
    ): ExportResult {
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val settings = root.optJSONObject("settings") ?: JSONObject()
        val dayStartHour = settings.optInt("dayStartHour", 4).coerceIn(0, 23)
        val crtSec = dayStartSec(nowMs, dayStartHour)

        val tempSqlite = File.createTempFile("kn-anki-exp-", ".anki2", cacheDir)
        val mediaManifest = JSONObject()
        val mediaFiles = LinkedHashMap<String, File>()
        val assetToMediaName = LinkedHashMap<String, String>()
        var exportedCards = 0
        var exportedReviews = 0
        var exportedDecks = 0

        try {
            val ankiDb = SQLiteDatabase.openOrCreateDatabase(tempSqlite, null)
            try {
                ankiDb.beginTransaction()
                for (ddl in ANKI_SCHEMA) ankiDb.execSQL(ddl)

                val decksArr = root.optJSONArray("decks") ?: JSONArray()
                val deckById = LinkedHashMap<String, JSONObject>()
                for (i in 0 until decksArr.length()) {
                    val d = decksArr.getJSONObject(i)
                    deckById[d.getString("id")] = d
                }
                val ankiDecks = JSONObject()
                val deckIdMap = LinkedHashMap<String, Long>()
                val usedNames = HashSet<String>()
                var nextDeckNum = 1L

                fun ensureDeck(id: String, visiting: MutableSet<String> = HashSet()): Pair<Long, String> {
                    deckIdMap[id]?.let { mapped ->
                        return mapped to ankiDecks.getJSONObject(mapped.toString()).getString("name")
                    }
                    if (!visiting.add(id)) return 1L to "Default"
                    val obj = deckById[id]
                    val parentId = obj?.optString("parentId", "")?.takeIf { it.isNotBlank() && it != "null" }
                    val parentName = if (parentId != null && deckById.containsKey(parentId)) ensureDeck(parentId, visiting).second else null
                    val rawTitle = if (id == DEFAULT_REVIEW_DECK_ID) "Default"
                    else (obj?.optString("title", "未命名") ?: "未命名").replace("::", "：").trim().ifBlank { "未命名" }
                    val base = if (parentName != null && parentName != "Default") "$parentName::$rawTitle" else rawTitle
                    var name = base
                    var seq = 1
                    while (!usedNames.add(name.lowercase())) name = "$base (${++seq})"
                    val numId = if (id == DEFAULT_REVIEW_DECK_ID && !ankiDecks.has("1")) 1L else ++nextDeckNum
                    deckIdMap[id] = numId
                    ankiDecks.put(
                        numId.toString(),
                        JSONObject()
                            .put("id", numId).put("name", name).put("mod", nowSec).put("usn", 0)
                            .put("lrnToday", JSONArray("[0,0]")).put("revToday", JSONArray("[0,0]"))
                            .put("newToday", JSONArray("[0,0]")).put("timeToday", JSONArray("[0,0]"))
                            .put("collapsed", false).put("browserCollapsed", false).put("desc", "")
                            .put("dyn", 0).put("conf", 1),
                    )
                    exportedDecks++
                    return numId to name
                }

                ensureDeck(DEFAULT_REVIEW_DECK_ID)
                for (id in deckById.keys) ensureDeck(id)

                val modelId = 1_700_000_000_001L
                val models = JSONObject().put(modelId.toString(), buildAnkiModel(modelId))
                val dconf = JSONObject().put("1", buildDeckConf(settings, includeMemory))
                val conf = JSONObject()
                    .put("activeDecks", JSONArray().put(1)).put("curDeck", 1)
                    .put("newSpread", 0).put("collapseTime", 1200).put("timeLim", 0)
                    .put("estTimes", true).put("dueCounts", true).put("curModel", modelId)
                    .put("nextPos", 1).put("sortType", "noteFld").put("sortBackwards", false)
                    .put("addToCur", true).put("schedVer", 2)

                ankiDb.execSQL(
                    "INSERT INTO col(id,crt,mod,scm,ver,dty,usn,ls,conf,models,decks,dconf,tags) VALUES(1,?,?,?,?,0,0,0,?,?,?,?,?)",
                    arrayOf<Any>(crtSec, nowSec, nowMs, 11, conf.toString(), models.toString(), ankiDecks.toString(), dconf.toString(), "{}"),
                )

                fun rewriteAssets(text: String): String = assetRefRegex.replace(text) { m ->
                    val aid = m.groupValues[1]
                    val file = resolveAssetFile(aid)
                    if (file == null || !file.isFile) return@replace m.value
                    val mediaName = assetToMediaName.getOrPut(aid) {
                        val idx = mediaFiles.size
                        val kind = resolveAssetKind(aid)
                        val name = "${idx + 1}-${aid.take(12)}${guessExtension(file, kind)}"
                        if (includeMedia) {
                            mediaManifest.put(idx.toString(), name)
                            mediaFiles[idx.toString()] = file
                        }
                        name
                    }
                    if (!includeMedia) return@replace ""
                    val kind = resolveAssetKind(aid)
                    if (kind == "audio" || kind == "video") "[sound:$mediaName]" else "<img src=\"$mediaName\">"
                }

                val revlogsByCard = HashMap<String, MutableList<JSONObject>>()
                if (includeMemory) collectReviewLogs(root, db, revlogsByCard)

                val cardsArr = root.optJSONArray("cards") ?: JSONArray()
                var baseId = max(nowMs, 1_700_000_000_000L)
                var newPos = 1L
                for (i in 0 until cardsArr.length()) {
                    val c = cardsArr.getJSONObject(i)
                    if (c.optString("kind") != "cloze") continue
                    val cardUid = c.getString("id")
                    val nid = ++baseId
                    val cid = ++baseId
                    val deckKey = c.optString("deckId", DEFAULT_REVIEW_DECK_ID).ifBlank { DEFAULT_REVIEW_DECK_ID }
                    val ankiDeckId = deckIdMap[deckKey] ?: 1L
                    val frontHtml = markdownToBasicHtml(rewriteAssets(c.optString("content", "")))
                    val backHtml = markdownToBasicHtml(rewriteAssets(c.optString("answer", "")))
                    val title = c.optString("title", "")
                    val tagsArr = c.optJSONArray("tags") ?: JSONArray()
                    val cleanTags = ArrayList<String>()
                    for (t in 0 until tagsArr.length()) {
                        val tag = tagsArr.optString(t, "").trim()
                        if (tag.isNotBlank() && tag != "hold" && tag != "buried") cleanTags.add(tag.replace(Regex("\\s+"), "_"))
                    }
                    val tagsStr = if (cleanTags.isEmpty()) "" else " ${cleanTags.joinToString(" ")} "
                    val flds = "$frontHtml\u001f$backHtml\u001f$title"
                    val sfld = title.ifBlank { frontHtml.replace(htmlTagRegex, "").take(64) }

                    ankiDb.execSQL(
                        "INSERT INTO notes(id,guid,mid,mod,usn,tags,flds,sfld,csum,flags,data) VALUES(?,?,?,?,0,?,?,?,?,0,'')",
                        arrayOf(nid, cardUid.take(10) + nid.toString(36), modelId, nowSec, tagsStr, flds, sfld, sha1Checksum(sfld)),
                    )

                    val isHold = (0 until tagsArr.length()).any { tagsArr.optString(it) == "hold" }
                    val enabled = c.optBoolean("enabled", true)
                    val stage = c.optInt("stage", 0)
                    val st = c.optJSONObject("state") ?: JSONObject()
                    val reps = if (includeMemory) st.optInt("reps", 0) else 0
                    val lapses = if (includeMemory) c.optInt("lapses", st.optInt("lapses", 0)) else 0
                    val ankiType = if (!includeMemory) 0 else when (stage) { 1 -> 1; 2 -> 2; 3 -> 3; else -> 0 }
                    val ankiQueue = if (!includeMemory) 0 else when {
                        isHold || !enabled -> -1
                        stage == 1 || stage == 3 -> if (st.optInt("dayLearning", 0) == 1) 3 else 1
                        stage == 2 -> 2
                        else -> 0
                    }
                    val dueAtMs = c.optLong("dueAt", nowMs)
                    val ivlDays = if (!includeMemory || stage != 2) 0 else max(1, st.optDouble("finalIntervalDays", st.optDouble("scheduledDays", 1.0)).roundToInt())
                    val ankiDue = when {
                        !includeMemory || stage == 0 -> newPos++
                        stage == 1 || stage == 3 -> if (ankiQueue == 3) max(0L, (dueAtMs / 1000L - crtSec) / 86400L) else dueAtMs / 1000L
                        else -> max(0L, (dueAtMs / 1000L - crtSec) / 86400L)
                    }
                    val cardData = JSONObject()
                    if (includeMemory && stage > 0) {
                        val sVal = st.optDouble("stability", Double.NaN)
                        val dVal = st.optDouble("difficulty", Double.NaN)
                        if (!sVal.isNaN() && sVal > 0.0) cardData.put("s", sVal)
                        if (!dVal.isNaN() && dVal > 0.0) cardData.put("d", dVal)
                    }
                    ankiDb.execSQL(
                        "INSERT INTO cards(id,nid,did,ord,mod,usn,type,queue,due,ivl,factor,reps,lapses,left,odue,odid,flags,data) VALUES(?,?,?,0,?,0,?,?,?,?,2500,?,?,0,0,0,0,?)",
                        arrayOf<Any>(cid, nid, ankiDeckId, nowSec, ankiType, ankiQueue, ankiDue, ivlDays, reps, lapses, cardData.toString()),
                    )
                    exportedCards++

                    if (includeMemory) {
                        val logs = revlogsByCard[cardUid].orEmpty().sortedBy { it.optLong("at", 0L) }
                        var lastRevId = 0L
                        for (lg in logs) {
                            val revId = max(lg.optLong("at", nowMs), lastRevId + 1L)
                            lastRevId = revId
                            ankiDb.execSQL(
                                "INSERT INTO revlog(id,cid,usn,ease,ivl,lastIvl,factor,time,type) VALUES(?,?,0,?,?,0,2500,0,1)",
                                arrayOf<Any>(revId, cid, lg.optInt("rating", 3).coerceIn(1, 4), lg.optInt("ivl", 1)),
                            )
                            exportedReviews++
                        }
                    }
                }
                ankiDb.setTransactionSuccessful()
            } finally {
                if (ankiDb.inTransaction()) ankiDb.endTransaction()
                ankiDb.close()
            }

            ZipOutputStream(BufferedOutputStream(FileOutputStream(outZipFile))).use { zip ->
                zip.putNextEntry(ZipEntry("collection.anki2"))
                tempSqlite.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("media"))
                zip.write(mediaManifest.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                for ((numKey, file) in mediaFiles) {
                    if (!file.isFile) continue
                    zip.putNextEntry(ZipEntry(numKey))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            return ExportResult(exportedDecks, exportedCards, exportedReviews, mediaFiles.size)
        } finally {
            tempSqlite.delete()
        }
    }

    private fun markdownToBasicHtml(md: String): String =
        md.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace(Regex("""&lt;img src="([^"]+)"&gt;"""), """<img src="$1">""")
            .replace("\r\n", "\n").replace("\n", "<br>")

    private fun collectReviewLogs(root: JSONObject, db: Db, out: HashMap<String, MutableList<JSONObject>>) {
        val seen = HashSet<String>()
        val logs = root.optJSONArray("logs")
        if (logs != null) {
            for (i in 0 until logs.length()) {
                val r = logs.optJSONObject(i) ?: continue
                if (!r.isNull("undoneAt")) continue
                val nid = r.optString("nodeId", "")
                val eid = r.optString("eventId", "s:$i")
                if (nid.isBlank() || !seen.add(eid)) continue
                out.getOrPut(nid) { ArrayList() }.add(
                    JSONObject().put("at", r.optLong("reviewedAt", 0L)).put("rating", r.optInt("rating", 3)).put("ivl", r.optInt("ivl", 1)),
                )
            }
        }
        runCatching {
            db.readableDatabase.rawQuery("SELECT event_id, node_id, reviewed_at, rating FROM review_log WHERE undone_at IS NULL", null).use { c ->
                while (c.moveToNext()) {
                    val eid = c.getString(0) ?: continue
                    val nid = c.getString(1) ?: continue
                    if (!seen.add(eid)) continue
                    out.getOrPut(nid) { ArrayList() }.add(
                        JSONObject().put("at", c.getLong(2)).put("rating", c.getInt(3)).put("ivl", 1),
                    )
                }
            }
        }
    }

    private fun buildAnkiModel(id: Long): JSONObject = JSONObject()
        .put("id", id).put("name", "Kasaneri").put("type", 0).put("mod", 0).put("usn", 0)
        .put("sortf", 0).put("did", JSONObject.NULL)
        .put("flds", JSONArray(listOf("Front", "Back", "Title").mapIndexed { ord, name ->
            JSONObject().put("name", name).put("ord", ord).put("sticky", false).put("rtl", false).put("font", "Arial").put("size", 20)
        }))
        .put("tmpls", JSONArray().put(
            JSONObject().put("name", "Card").put("ord", 0)
                .put("qfmt", "{{Front}}").put("afmt", "{{FrontSide}}<hr id=answer>{{Back}}")
                .put("bqfmt", "").put("bafmt", "").put("did", JSONObject.NULL),
        ))
        .put("css", ".card {font:20px sans-serif;text-align:left;overflow-wrap:anywhere} img {max-width:100%}")
        .put("latexPre", "").put("latexPost", "").put("latexsvg", false)
        .put("req", JSONArray("[[0,\"all\",[0]]]"))

    private fun buildDeckConf(settings: JSONObject, includeMemory: Boolean): JSONObject {
        val weights = JSONArray()
        if (includeMemory) {
            val raw = settings.optJSONArray("fsrsWeights")
            if (raw != null && raw.length() == 21) for (i in 0 until 21) weights.put(raw.optDouble(i, 0.0))
        }
        return JSONObject()
            .put("id", 1).put("mod", 0).put("name", "Default").put("usn", 0)
            .put("maxTaken", 60).put("autoplay", true).put("timer", 0).put("replayq", true).put("dyn", false)
            .put("new", JSONObject().put("bury", false).put("delays", JSONArray("[1,10]")).put("initialFactor", 2500).put("ints", JSONArray("[1,4,0]")).put("order", 1).put("perDay", settings.optInt("newPerDay", 20)))
            .put("rev", JSONObject().put("bury", false).put("ease4", 1.3).put("ivlFct", 1).put("maxIvl", settings.optInt("maximumInterval", 36500)).put("perDay", settings.optInt("reviewPerDay", 200)).put("hardFactor", 1.2))
            .put("lapse", JSONObject().put("delays", JSONArray("[10]")).put("leechAction", 0).put("leechFails", settings.optInt("leechThreshold", 8)).put("minInt", 1).put("mult", 0))
            .put("fsrsParams6", weights)
            .put("desiredRetention", settings.optDouble("desiredRetention", 0.9))
    }

    private fun dayStartSec(nowMs: Long, hour: Int): Long {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = nowMs }
        if (cal.get(java.util.Calendar.HOUR_OF_DAY) < hour) cal.add(java.util.Calendar.DAY_OF_MONTH, -1)
        cal.set(java.util.Calendar.HOUR_OF_DAY, hour)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        return cal.timeInMillis / 1000L
    }

    private fun sha1Checksum(text: String): Long {
        val bytes = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
        var v = 0L
        for (i in 0 until 4) v = (v shl 8) or (bytes[i].toLong() and 0xffL)
        return v
    }

    private fun guessExtension(file: File, kind: String): String {
        val head = ByteArray(12)
        val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (n >= 4 && head[0] == 0x89.toByte() && head[1] == 0x50.toByte()) return ".png"
        if (n >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()) return ".jpg"
        if (n >= 4 && head[0] == 0x47.toByte() && head[1] == 0x49.toByte()) return ".gif"
        if (n >= 12 && String(head, 0, 4) == "RIFF" && String(head, 8, 4) == "WEBP") return ".webp"
        if (n >= 12 && String(head, 0, 4) == "RIFF" && String(head, 8, 4) == "WAVE") return ".wav"
        if (n >= 4 && String(head, 0, 4) == "%PDF") return ".pdf"
        return when (kind) { "audio" -> ".mp3"; "video" -> ".mp4"; "image" -> ".png"; else -> ".bin" }
    }
}
