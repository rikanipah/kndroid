package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** 桌面全局学习参数按字段版本同步。只在非默认值或已有版本时保存该字段。 */
internal object StudyProfiles {
    // 仅识别桌面旧库中的兼容字段，传输版本仍按有效字段严格校验。
    internal val retired = setOf("prerequisiteReadingDays", "masteryReps", "priorityRatio",
        "studyMode", "fsrsPerCycle", "readingPerCycle")
    private val defaults = JSONObject("""
        {"desiredRetention":0.9,"maximumInterval":36500,"enableShortTerm":true,"fsrsVersion":"FSRS-6",
        "fsrsWeights":[],"learningSteps":["1m","10m"],"relearningSteps":["10m"],"easyDays":[1,1,1,1,1,1,1],
        "ignoreRevlogsBefore":"","leechThreshold":8,"leechAction":"suspend","prerequisiteReviewDays":4,
        "newPerDay":null,"reviewPerDay":null,"readingPerDay":null,"dayStartHour":4,"actualDayStartHour":0,"readingInitialDays":1,
        "readingLaterDays":1,"laterThreshold":8,"laterAction":"hold","laterFolders":{},"readingPendingDays":1,"readingEasyDays":[1,1,1,1,1,1,1],"shareEasyDays":true,
        "readingFuzz":false,"newCardWaitDays":0,"newCardSortBaseDays":1,"defaultPriority":5,"learnAheadMinutes":20,
        "newReviewOrder":"mixed","newOrder":"position","reviewOrder":"forgetting","newCardsIgnoreReviewLimit":false,
        "newCardGatherOrder":"position","learningStepFuzz":true,"directoryDispersion":true,"loadBalance":true,
        "reviewFuzz":true,"interdayLearningMix":"mixed","defaultTodoEnabled":true,"defaultReviewEnabled":true,"defaultSystemEnabled":true}
    """)
    internal val local = setOf("showHardRating","showEasyRating","buryNew","buryReview","buryLearning",
        "rescheduleOnChange","trashRetentionDays","todayExtraNew","todayExtraReview","todayExtraDay",
        "fontSize","fontFamily","letterSpacing","theme","audioAutoplay","confirmDelete","confirmZoneDelete",
        "confirmTodoReset","confirmBatchTodoReset","customCss","defaultFolderName")
    private fun keys(row: JSONObject) = row.keys().asSequence().map { it as String }.toSet()

    internal fun localEntries(root: JSONObject): JSONObject {
        val out = JSONObject()
        val values = root.optJSONObject("settings") ?: return out
        for (key in keys(values)) if (key in local) out.put(key, values.get(key))
        return out
    }

    private fun valid(name: String, v: Any): Boolean = when (name) {
        "readingPerDay" -> DeckProfiles.valid("newPerDay", v)
        "readingEasyDays" -> DeckProfiles.valid("easyDays", v)
        "dayStartHour", "actualDayStartHour" -> v is Int && v in 0..23
        "readingInitialDays" -> v is Number && v.toDouble() in 0.0..3650.0
        "readingLaterDays", "newCardSortBaseDays" -> v is Int && v in 1..36500
        "laterThreshold" -> v is Int && v in 0..1000000
        "laterAction" -> v in setOf("hold", "tag")
        "laterFolders" -> v is JSONObject && keys(v).all { folderId ->
            folderId.isNotEmpty() && (v.opt(folderId) as? JSONObject)?.let { entry ->
                val ks = keys(entry)
                ks.isNotEmpty() && ks.all { it == "threshold" || it == "action" } &&
                    (!entry.has("threshold") || (entry.get("threshold") is Int && (entry.get("threshold") as Int) in 0..1000000)) &&
                    (!entry.has("action") || entry.get("action") in setOf("hold", "tag"))
            } == true
        }
        "readingPendingDays" -> v is Int && v in 1..3650
        "newCardWaitDays" -> v is Int && v in 0..3650
        "defaultPriority" -> v is Int && v in 1..10
        "learnAheadMinutes" -> v is Int && v in 0..1440
        "shareEasyDays","readingFuzz","newCardsIgnoreReviewLimit","learningStepFuzz",
        "directoryDispersion","loadBalance","reviewFuzz",
        "defaultTodoEnabled","defaultReviewEnabled","defaultSystemEnabled" -> v is Boolean
        "newReviewOrder" -> v in setOf("mixed","newFirst","reviewFirst")
        "newOrder" -> v in setOf("position","random")
        "interdayLearningMix" -> v in setOf("mixed","after","before")
        "newCardGatherOrder" -> v in setOf("position","deck","deckThenRandom","lowest","highest","random")
        "reviewOrder" -> v in setOf("forgetting","due","dueThenDeck","deckThenDue","intervals","intervalsDesc",
            "ease","easeDesc","retrievability","retrievabilityDesc","relative","random","added","addedDesc")
        else -> DeckProfiles.valid(name, v)
    }

    internal fun digest(key: String, value: Any): String {
        check(defaults.has(key) && valid(key, value)) { "全局学习设置不兼容：$key" }
        // validateLaterFolders 始终先写阈值再写处理方式，不能依赖 JSONObject 的字段遍历顺序。
        if (key == "laterFolders" && value is JSONObject) {
            val raw = keys(value).joinToString(",", "{", "}") { id ->
                val rule = value.getJSONObject(id)
                val fields = listOf("threshold", "action").filter { rule.has(it) }
                ContentChecks.quote(id) + ":" + fields.joinToString(",", "{", "}") { field ->
                    ContentChecks.quote(field) + ":" + DeckProfiles.encode(rule.get(field))
                }
            }
            return DeckProfiles.hash(raw)
        }
        return DeckProfiles.hash(DeckProfiles.encode(value))
    }

    internal fun proof(snap: JSONObject): JSONObject {
        val key = snap.get("key") as String
        val hash = digest(key, snap.get("value"))
        val at = snap.get("updatedAt")
        val dev = snap.get("deviceId") as String
        val chain = snap.getJSONArray("ancestors")
        check(snap.length() == 6 && hash == snap.get("valueHash") && dev.isNotBlank() && dev.length <= 128 &&
            (at is Long || at is Int) && snap.getLong("updatedAt") in 1L..9007199254740991L && chain.length() <= 32) {
            "全局学习设置与版本不一致。"
        }
        // 桌面全局设置沿用时间、设备和摘要前缀组成的版本号，另存完整摘要核对内容。
        val version = "$at:$dev:" + hash.take(16)
        val seen = hashSetOf(version)
        for (i in 0 until chain.length()) {
            val ancestor = chain.get(i) as String
            check(ancestor.length in 1..200 && seen.add(ancestor)) { "全局学习设置版本链无效。" }
        }
        return JSONObject().put("valueHash", hash).put("version", version).put("updatedAt", at)
    }

    fun restore(db: SQLiteDatabase, root: JSONObject): JSONObject {
        val source = db.rawQuery("SELECT value FROM settings WHERE key='studySettings'", null).use {
            if (it.moveToFirst()) JSONObject(it.getString(0)) else JSONObject()
        }
        val values = JSONObject()
        val heads = JSONObject()
        for (key in keys(source) - local - retired) {
            val value = source.get(key)
            val hash = digest(key, value)
            if (hash != digest(key, defaults.get(key))) {
                heads.put(key, JSONObject().put("valueHash", hash))
                values.put(key, value)
            }
        }
        db.rawQuery("SELECT key,updated_at,device_id,value_hash,ancestors FROM settings_meta", null).use { rows ->
            while (rows.moveToNext()) {
                val key = rows.getString(0)
                if (key in retired) continue
                check(source.has(key)) { "全局学习设置缺少对应值。" }
                val snap = JSONObject().put("key", key).put("value", source.get(key))
                    .put("updatedAt", rows.getString(1).toLong()).put("deviceId", rows.getString(2))
                    .put("valueHash", rows.getString(3)).put("ancestors", JSONArray(rows.getString(4)))
                heads.put(key, proof(snap))
                values.put(key, source.get(key))
            }
        }
        DeckProfiles.checkModel(values, "FSRS-6")
        if (values.length() > 0) root.put("settings", values)
        return heads
    }

    fun checkLocal(root: JSONObject, heads: JSONObject) {
        val values = if (root.has("settings")) root.getJSONObject("settings") else JSONObject()
        val synced = keys(values) - local
        check(keys(heads) == synced && synced.all {
            heads.getJSONObject(it).get("valueHash") == digest(it, values.get(it))
        }) { "本机全局学习设置已变化，保留双方设置。" }
    }

    fun apply(root: JSONObject, binding: JSONObject, incoming: JSONArray): Boolean {
        val prior = binding.getJSONObject("studyProfiles")
        checkLocal(root, prior)
        check(incoming.length() <= defaults.length())
        val values = JSONObject()
        val next = JSONObject()
        var changed = false
        for (i in 0 until incoming.length()) {
            val snap = incoming.getJSONObject(i)
            val key = snap.get("key") as String
            check(!next.has(key)) { "桌面重复发送全局学习设置。" }
            val head = proof(snap)
            val old = prior.optJSONObject(key)
            val same = old?.opt("version") == head.get("version")
            if (old != null) {
                val chain = snap.getJSONArray("ancestors")
                check(if (same || !old.has("version")) old.get("valueHash") == head.get("valueHash")
                    else head.getLong("updatedAt") > old.getLong("updatedAt") &&
                        (0 until chain.length()).any { chain.get(it) == old.get("version") }) {
                    "全局学习设置没有可核对的共同版本。"
                }
            }
            if (!same) changed = true
            next.put(key, head)
            values.put(key, snap.get("value"))
        }
        check(keys(prior).all { next.has(it) }) { "桌面缺少已确认的全局学习设置。" }
        DeckProfiles.checkModel(values, "FSRS-6")
        if (changed) {
            val merged = localEntries(root)
            for (key in keys(values)) merged.put(key, values.get(key))
            root.put("settings", merged)
            binding.put("studyProfiles", next)
        }
        return changed
    }
}

/** 两类设置一同预检、在业务事务内复核。旧回溯记录没有全局基线时沿用原行为。 */
internal class RestoredSettings(private val decks: JSONArray, private val study: JSONArray?,
                                private val deckWrites: List<JSONObject> = emptyList(),
                                private val studyWrites: List<JSONObject> = emptyList(),
                                val localOnly: Boolean = false,
                                val hasChanges: Boolean = true) {
    val writing get() = deckWrites.isNotEmpty() || studyWrites.isNotEmpty()

    fun merge(root: JSONObject, binding: JSONObject): Boolean {
        val edited = binding.has(ProfileEdits.DRAFT)
        ProfileEdits.baseline(root, binding)
        val deckChanged = DeckProfiles.apply(root, binding, decks)
        val studyChanged = study != null && StudyProfiles.apply(root, binding, study)
        if (deckWrites.isNotEmpty())
            check(DeckProfiles.apply(root, binding, ProfileEdits.replace(decks, deckWrites)))
        if (studyWrites.isNotEmpty())
            check(StudyProfiles.apply(root, binding, ProfileEdits.replace(checkNotNull(study), studyWrites)))
        if (edited) binding.remove(ProfileEdits.DRAFT)
        return edited || deckChanged || studyChanged
    }

    fun flush(client: SyncClient) {
        if (studyWrites.isNotEmpty()) client.sendProfiles(false, studyWrites)
        if (deckWrites.isNotEmpty()) client.sendProfiles(true, deckWrites)
    }

    companion object {
        fun pull(client: SyncClient, root: JSONObject, binding: JSONObject): RestoredSettings? {
            val base = if (binding.has(ProfileEdits.DRAFT)) JSONObject(root.toString()) else root
            ProfileEdits.baseline(base, binding)
            val decks = binding.getJSONObject("deckProfiles")
            DeckProfiles.checkLocal(base, decks)
            val study = if (binding.has("studyProfiles")) binding.getJSONObject("studyProfiles") else null
            if (study != null) StudyProfiles.checkLocal(base, study)
            val deckRows = client.pullSettings(true)
            val studyRows = study?.let { client.pullSettings(false) }
            if (!binding.has(ProfileEdits.DRAFT) && decks.length() == 0 && deckRows.length() == 0 &&
                (study?.length() ?: 0) == 0 && (studyRows?.length() ?: 0) == 0) return null
            val hasDraft = binding.has(ProfileEdits.DRAFT)
            val deckRemote = ProfileEdits.remoteChange(root, binding, deckRows, true)
            val studyRemote = studyRows != null && ProfileEdits.remoteChange(root, binding, studyRows, false)
            val deckW = ProfileEdits.plan(root, binding, deckRows, true)
            val studyW = studyRows?.let { ProfileEdits.plan(root, binding, it, false) } ?: emptyList()
            val anyChange = hasDraft || deckRemote || studyRemote || deckW.isNotEmpty() || studyW.isNotEmpty()
            return RestoredSettings(deckRows, studyRows, deckW, studyW,
                hasDraft && !deckRemote && !studyRemote, anyChange)
        }
    }
}
