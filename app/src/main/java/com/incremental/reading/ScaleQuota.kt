package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** 牌组每日配额计算：解析预设参数、统计当日新卡/复习用量并推导有效剩余额度。 */

internal data class QuotaConfig(
    val newPerDay: Long?,
    val reviewPerDay: Long?,
    val extraNew: Long,
    val extraReview: Long,
    val ignoreReviewLimit: Boolean,
    val dayStart: Long,
    val horizon: Long,
    val deckNew: Map<String, Long?>,
    val deckReview: Map<String, Long?>,
    val dayStartHour: Int = 4,
    val actualDayStartHour: Int = 0,
    val learnAheadMinutes: Int = 20,
    val todayExtraDay: Long = 0L,
    val todayExtraNew: Long = 0L,
    val todayExtraReview: Long = 0L,
    val readingPerDay: Long? = null,
    val reviewOrder: String = "forgetting",
    val newOrder: String = "position",
    val newCardGatherOrder: String = "position",
    val newReviewOrder: String = "mixed",
    val interdayLearningMix: String = "mixed",
    val disperse: Boolean = true,
    val globalW20: Double = 0.1542,
    val deckW20: Map<String, Double> = emptyMap(),
    val globalPrereqDays: Int = 4,
    val deckPrereqDays: Map<String, Int> = emptyMap(),
    val buryNew: Boolean = true,
    val buryReview: Boolean = true,
    val buryLearning: Boolean = true,
    val newCardWaitDays: Int = 0,
    val newCardSortBaseDays: Int = 1,
    val readingInitialDays: Double = 1.0,
    val readingLaterDays: Int = 1,
    val readingPendingDays: Int = 1,
)

internal data class SlotState(val slotNew: HashMap<String, Long>, val slotReview: HashMap<String, Long>)

/** 学习日起点（UTC，对齐桌面 dayStartMs）。 */
internal fun ScaleStore.studyDate(now: Long, dayStartHour: Int): java.time.LocalDate {
    val zone = java.time.ZoneId.of("UTC")
    val instant = java.time.Instant.ofEpochMilli(now)
    val local = instant.atZone(zone).toLocalDate()
    val boundary = local.atTime(dayStartHour.coerceIn(0, 23), 0).atZone(zone).toInstant()
    return if (instant < boundary) local.minusDays(1) else local
}

internal fun ScaleStore.dayStartMs(now: Long, dayStartHour: Int): Long =
    offsetStudyDayStartMs(now, dayStartHour, 0)

/** 从整库快照读取全局学习设置与牌组覆盖（带内存缓存），对齐桌面 dailySlots 参数。 */
internal fun ScaleStore.quotaConfig(db: Db, sql: SQLiteDatabase, now: Long): QuotaConfig {
    val dbKey = sql.path ?: db.databaseName ?: ""
    // 设置只在快照写入时变化（setKv 会清缓存）；此处仅缓存设置与配额参数，学习日/提前窗口每次按当前时间计算
    val cached = quotaByPath[dbKey]
    val base = cached ?: run {
        val snapProbe = sql.rawQuery(
            "SELECT length(value), substr(value, 1, 64), substr(value, -64) FROM main.kv_store WHERE key='library_snapshot'",
            null,
        ).use { c ->
            if (!c.moveToFirst() || c.isNull(0)) ""
            else "${c.getLong(0)}:${c.getString(1) ?: ""}:${c.getString(2) ?: ""}"
        }
        var s: JSONObject? = null
        var ds: JSONObject? = null
        var hitDiskCache = false
        if (snapProbe.isNotEmpty()) {
            val cachedRaw = runCatching {
                sql.rawQuery("SELECT value FROM main.scale_meta WHERE key='quota_settings_cache' LIMIT 1", null).use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
            if (!cachedRaw.isNullOrBlank()) {
                val obj = runCatching { JSONObject(cachedRaw) }.getOrNull()
                if (obj != null && obj.optString("probe", "") == snapProbe) {
                    s = obj.optJSONObject("settings")
                    ds = obj.optJSONObject("deckSettings")
                    hitDiskCache = true
                }
            }
        }
        if (!hitDiskCache) {
            val raw = db.getKv("library_snapshot") ?: ""
            s = extractJsonObject(raw, "settings")
            ds = extractJsonObject(raw, "deckSettings")
            if (snapProbe.isNotEmpty()) {
                runCatching {
                    val packed = JSONObject().put("probe", snapProbe)
                    if (s != null) packed.put("settings", s)
                    if (ds != null) packed.put("deckSettings", ds)
                    sql.execSQL(
                        "INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES('quota_settings_cache',?)",
                        arrayOf(packed.toString()),
                    )
                }
            }
        }
        var newPerDay: Long? = null
        var reviewPerDay: Long? = null
        var dayStartHour = 4
        var actualDayStartHour = 0
        var learnAhead = 20
        var ignore = false
        var extraNew = 0L
        var extraReview = 0L
        var readingPerDay: Long? = null
        var reviewOrder = "forgetting"
        var newOrder = "position"
        var gatherOrder = "position"
        var newReviewOrder = "mixed"
        var interdayMix = "mixed"
        var disperse = true
        var globalW20 = 0.1542
        val deckW20 = HashMap<String, Double>()
        var globalPrereqDays = 4
        val deckPrereqDays = HashMap<String, Int>()
        var buryNew = true
        var buryReview = true
        var buryLearning = true
        var newCardWaitDays = 0
        var newCardSortBaseDays = 1
        var readingInitialDays = 1.0
        var readingLaterDays = 1
        var readingPendingDays = 1
        val deckNew = HashMap<String, Long?>()
        val deckReview = HashMap<String, Long?>()
        if (s != null) {
            if (s.has("newPerDay") && !s.isNull("newPerDay")) newPerDay = s.optLong("newPerDay", 0L)
            if (s.has("reviewPerDay") && !s.isNull("reviewPerDay")) reviewPerDay = s.optLong("reviewPerDay", 0L)
            if (s.has("readingPerDay") && !s.isNull("readingPerDay")) readingPerDay = s.optLong("readingPerDay", 0L)
            dayStartHour = s.optInt("dayStartHour", 4)
            actualDayStartHour = s.optInt("actualDayStartHour", 0)
            learnAhead = s.optInt("learnAheadMinutes", 20)
            ignore = s.optBoolean("newCardsIgnoreReviewLimit", false)
            extraNew = s.optLong("todayExtraNew", 0L)
            extraReview = s.optLong("todayExtraReview", 0L)
            reviewOrder = s.optString("reviewOrder", "forgetting")
            newOrder = s.optString("newOrder", "position")
            gatherOrder = s.optString("newCardGatherOrder", "position")
            newReviewOrder = s.optString("newReviewOrder", "mixed")
            interdayMix = s.optString("interdayLearningMix", "mixed")
            disperse = s.optBoolean("directoryDispersion", true)
            globalPrereqDays = s.optInt("prerequisiteReviewDays", 4).coerceAtLeast(1)
            buryNew = s.optBoolean("buryNew", true)
            buryReview = s.optBoolean("buryReview", true)
            buryLearning = s.optBoolean("buryLearning", true)
            newCardWaitDays = s.optInt("newCardWaitDays", 0).coerceAtLeast(0)
            newCardSortBaseDays = s.optInt("newCardSortBaseDays", 1).coerceAtLeast(1)
            readingInitialDays = s.optDouble("readingInitialDays", 1.0).let { if (it.isFinite() && it >= 1.0) it else 1.0 }
            readingLaterDays = s.optInt("readingLaterDays", 1).coerceAtLeast(1)
            readingPendingDays = s.optInt("readingPendingDays", 1).coerceIn(1, 3650)
            s.optJSONArray("fsrsWeights")?.let { w -> if (w.length() == 21) globalW20 = w.optDouble(20, 0.1542) }
        }
        if (ds != null) {
            val keys = ds.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val o = ds.optJSONObject(id) ?: continue
                if (o.has("newPerDay")) deckNew[id] = if (o.isNull("newPerDay")) null else o.optLong("newPerDay", 0L)
                if (o.has("reviewPerDay")) deckReview[id] = if (o.isNull("reviewPerDay")) null else o.optLong("reviewPerDay", 0L)
                if (o.has("prerequisiteReviewDays") && !o.isNull("prerequisiteReviewDays")) {
                    deckPrereqDays[id] = o.optInt("prerequisiteReviewDays", 4).coerceAtLeast(1)
                }
                o.optJSONArray("fsrsWeights")?.let { w -> if (w.length() == 21) deckW20[id] = w.optDouble(20, 0.1542) }
            }
        }
        val baseCfg = QuotaConfig(
            newPerDay = newPerDay,
            reviewPerDay = reviewPerDay,
            extraNew = 0L,
            extraReview = 0L,
            ignoreReviewLimit = ignore,
            dayStart = 0L,
            horizon = 0L,
            deckNew = deckNew,
            deckReview = deckReview,
            dayStartHour = dayStartHour,
            actualDayStartHour = actualDayStartHour,
            learnAheadMinutes = learnAhead,
            todayExtraDay = s?.optLong("todayExtraDay", 0L) ?: 0L,
            todayExtraNew = extraNew,
            todayExtraReview = extraReview,
            readingPerDay = readingPerDay,
            reviewOrder = reviewOrder,
            newOrder = newOrder,
            newCardGatherOrder = gatherOrder,
            newReviewOrder = newReviewOrder,
            interdayLearningMix = interdayMix,
            disperse = disperse,
            globalW20 = globalW20,
            deckW20 = deckW20,
            globalPrereqDays = globalPrereqDays,
            deckPrereqDays = deckPrereqDays,
            buryNew = buryNew,
            buryReview = buryReview,
            buryLearning = buryLearning,
            newCardWaitDays = newCardWaitDays,
            newCardSortBaseDays = newCardSortBaseDays,
            readingInitialDays = readingInitialDays,
            readingLaterDays = readingLaterDays,
            readingPendingDays = readingPendingDays,
        )
        quotaByPath[dbKey] = baseCfg
        baseCfg
    }
    val dayStart = dayStartMs(now, base.dayStartHour)
    val applyExtra = base.todayExtraDay == dayStart
    return base.copy(
        extraNew = if (applyExtra) base.todayExtraNew else 0L,
        extraReview = if (applyExtra) base.todayExtraReview else 0L,
        dayStart = dayStart,
        horizon = now + base.learnAheadMinutes.coerceAtLeast(0) * 60_000L,
    )
}

/** 计算各牌组（含全局 "" 键）剩余新卡 / 复习额度：单次批量委托共享 Rust `computeDailySlots`。 */
internal fun ScaleStore.computeSlots(cfg: QuotaConfig, deckParents: Map<String, String?>, usage: Map<String, Pair<Long, Long>>): SlotState {
    fun chainKeys(id: String?): List<String> {
        val out = ArrayList<String>()
        var cur = id
        val seen = HashSet<String>()
        while (cur != null && seen.add(cur)) {
            out.add(cur)
            cur = deckParents[cur]
        }
        return out
    }
    fun resolveLimit(id: String, overrides: Map<String, Long?>, globalLimit: Long?): Long? {
        for (k in chainKeys(id)) {
            if (overrides.containsKey(k)) return overrides[k]
        }
        return globalLimit
    }

    val decksArr = org.json.JSONArray()
    for ((id, parentId) in deckParents) {
        val newLim = resolveLimit(id, cfg.deckNew, cfg.newPerDay)
        val revLim = resolveLimit(id, cfg.deckReview, cfg.reviewPerDay)
        decksArr.put(
            JSONObject()
                .put("id", id)
                .put("parentId", parentId ?: JSONObject.NULL)
                .put("newPerDay", newLim ?: JSONObject.NULL)
                .put("reviewPerDay", revLim ?: JSONObject.NULL)
                .put("readingPerDay", JSONObject.NULL)
                .put("hasReadingOverride", false),
        )
    }
    val usageArr = org.json.JSONArray()
    for ((did, u) in usage) {
        usageArr.put(
            JSONObject()
                .put("deckId", did)
                .put("newCount", u.first)
                .put("reviewCount", u.second),
        )
    }
    val args = JSONObject()
        .put("nowMs", cfg.dayStart)
        .put("dayStartHour", cfg.dayStartHour.coerceIn(0, 23))
        .put("tz", java.time.ZoneId.of("UTC").id)
        .put("todayExtraDay", cfg.todayExtraDay)
        .put("todayExtraNew", cfg.todayExtraNew)
        .put("todayExtraReview", cfg.todayExtraReview)
        .put("ignoreReviewLimit", cfg.ignoreReviewLimit)
        .put("mode", "cards")
        .put("globalNewPerDay", cfg.newPerDay ?: JSONObject.NULL)
        .put("globalReviewPerDay", cfg.reviewPerDay ?: JSONObject.NULL)
        .put("globalReadingPerDay", JSONObject.NULL)
        .put("decks", decksArr)
        .put("cardUsage", usageArr)
        .put("readingPushes", org.json.JSONArray())

    val slotNew = HashMap<String, Long>()
    val slotReview = HashMap<String, Long>()
    val entries = CoreNative.callDomain("computeDailySlots", args) as? org.json.JSONArray
    if (entries != null) {
        for (i in 0 until entries.length()) {
            val item = entries.optJSONObject(i) ?: continue
            val key = if (item.isNull("id")) "" else item.optString("id", "")
            slotNew[key] = if (item.isNull("newRemaining")) INF else item.optLong("newRemaining", 0L)
            slotReview[key] = if (item.isNull("reviewRemaining")) INF else item.optLong("reviewRemaining", 0L)
        }
    }
    return SlotState(slotNew, slotReview)
}

internal fun ScaleStore.loadDeckParents(sql: SQLiteDatabase): HashMap<String, String?> {
    val out = HashMap<String, String?>()
    sql.rawQuery("SELECT id,parent_id FROM main.scale_containers WHERE zone='review'", null).use { c ->
        while (c.moveToNext()) {
            out[c.getString(0)] = if (c.isNull(1)) null else c.getString(1)
        }
    }
    return out
}

internal fun ScaleStore.resolveW20(cfg: QuotaConfig, deckParents: Map<String, String?>, deckId: String?): Double {
    var cur = deckId
    val seen = HashSet<String>()
    while (cur != null && seen.add(cur)) {
        cfg.deckW20[cur]?.let { return it }
        cur = deckParents[cur]
    }
    return cfg.globalW20
}

/** 当日已用配额（对齐桌面 queryDailyQuotaUsage）：新卡评价数 / 复习评价数（含跨日学习中）。 */
internal fun ScaleStore.quotaUsage(sql: SQLiteDatabase, dayStart: Long): Map<String, Pair<Long, Long>> {
    val out = HashMap<String, Pair<Long, Long>>()
    sql.rawQuery(
        "SELECT COALESCE(NULLIF(deck_id,''),'review-deck:default'), before_stage, before_state, details FROM hist.hist_review_log WHERE reviewed_at>=? AND undone_at IS NULL",
        arrayOf(dayStart.toString()),
    ).use { c ->
        while (c.moveToNext()) {
            val did = c.getString(0) ?: "review-deck:default"
            if (ReviewMetrics.shortRepeat(c.getString(3))) continue
            val stage = if (c.isNull(1)) -1 else c.getInt(1)
            val beforeRaw = if (c.isNull(2)) null else c.getString(2)
            var newUses = 0L
            var revUses = 0L
            if (stage == 0) newUses = 1L
            if (stage == 2) revUses = 1L
            if (stage == 1 || stage == 3) {
                val dl = runCatching { JSONObject(beforeRaw ?: "{}").optInt("dayLearning", 0) }.getOrDefault(0)
                if (dl == 1) revUses = 1L
            }
            if (newUses == 0L && revUses == 0L) continue
            val cur = out[did] ?: (0L to 0L)
            out[did] = (cur.first + newUses) to (cur.second + revUses)
        }
    }
    return out
}

internal fun ScaleStore.loadDeckTitles(sql: SQLiteDatabase): HashMap<String, String> {
    val out = HashMap<String, String>()
    sql.rawQuery("SELECT id,title FROM main.scale_containers WHERE zone='review'", null).use { c ->
        while (c.moveToNext()) out[c.getString(0)] = c.getString(1) ?: ""
    }
    return out
}
