package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import java.math.BigDecimal
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** 牌组覆盖按模型核对参数数量。保持桌面字段顺序和显式空额度。 */
internal object DeckProfiles {
    private const val key = "deckOverrides:"
    private val fields = listOf("desiredRetention", "maximumInterval", "enableShortTerm", "fsrsVersion",
        "fsrsWeights", "learningSteps", "relearningSteps", "easyDays", "ignoreRevlogsBefore", "leechThreshold",
        "leechAction", "prerequisiteReviewDays", "newPerDay", "reviewPerDay")
    private val digest = Regex("[a-f0-9]{64}")
    private val step = Regex("""[0-9]+(?:\.[0-9]+)?[smhd]""")
    internal fun hash(raw: String) = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun keys(row: JSONObject) = row.keys().asSequence().map { it as String }.toSet()
    private fun integer(v: Any, low: Int, high: Int) = v is Int && v in low..high
    private fun number(v: Any, lo: Double, hi: Double) = v is Number && v.toDouble() in lo..hi
    private fun array(v: Any, sizes: IntRange, valid: (Any) -> Boolean) =
        v is JSONArray && v.length() in sizes && (0 until v.length()).all { valid(v.get(it)) }

    internal fun valid(name: String, v: Any) = when (name) {
        "desiredRetention" -> number(v, 0.7, 0.99)
        "maximumInterval", "prerequisiteReviewDays" -> integer(v, 1, 36500)
        "newPerDay", "reviewPerDay" -> v === JSONObject.NULL || integer(v, 0, 10000)
        "enableShortTerm" -> v is Boolean
        "leechThreshold" -> integer(v, 0, 1000000)
        "leechAction" -> v in setOf("tag", "suspend")
        "learningSteps", "relearningSteps" -> array(v, 0..20) { it is String && step.matches(it) }
        "easyDays" -> array(v, 7..7) { number(it, 0.0001, 1.0) }
        "fsrsVersion" -> v == "FSRS-6" || v == "FSRS-7"
        "fsrsWeights" -> v is JSONArray && v.length() in setOf(0,17,19,21,34) &&
            array(v, 0..34) { it is Number && it.toDouble().isFinite() }
        "ignoreRevlogsBefore" -> v == "" || v is String && Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(v) &&
            runCatching { java.time.LocalDate.parse(v).year > 0 }.getOrDefault(false)
        else -> false
    }

    internal fun encode(v: Any): String = when (v) {
        is String -> ContentChecks.quote(v)
        is Number -> {
            val n = v.toDouble()
            check(n.isFinite() && kotlin.math.abs(n) <= 9007199254740991.0)
            if (n == 0.0) "0"
            else if (kotlin.math.abs(n) < 1e-6) BigDecimal.valueOf(n).stripTrailingZeros().toString().lowercase()
            else rustShortest(n)
        }
        is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { encode(v.get(it)) }
        else -> v.toString()
    }

    fun checkModel(value: JSONObject, defaultModel: String? = null) {
        val model = if (value.has("fsrsVersion")) value.getString("fsrsVersion") else defaultModel ?: return
        val count = value.optJSONArray("fsrsWeights")?.length() ?: 0
        check(count == 0 || (model == "FSRS-7" && count == 34) ||
            (model == "FSRS-6" && count in setOf(17,19,21))) { "模型和参数数量不一致。" }
    }

    // 与桌面 Rust f64 最短表示一致：相同的最短位数下按 HALF_UP 取尾数，避免 1.8722000122070312/313 这类并列尾差。
    private fun rustShortest(n: Double): String {
        val exact = BigDecimal(n)
        for (digits in 1..17) {
            val cand = exact.round(java.math.MathContext(digits, java.math.RoundingMode.HALF_UP)).stripTrailingZeros()
            if (cand.toDouble() == n) return cand.toPlainString()
        }
        return BigDecimal.valueOf(n).stripTrailingZeros().toPlainString()
    }

    internal fun valueHash(value: Any): String {
        if (value === JSONObject.NULL) return hash("null")
        check(value is JSONObject && value.length() > 0)
        checkModel(value)
        val names = fields.filter { value.has(it) }
        check(names.size == value.length()) { "牌组含未支持的排程字段。" }
        return hash(names.joinToString(",", "{", "}") { name ->
            val v = value.get(name)
            check(valid(name, v)) { "牌组排程参数不兼容：$name" }
            ContentChecks.quote(name) + ":" + encode(v)
        })
    }

    internal fun head(id: String, snap: JSONObject): JSONObject {
        val name = key + id
        val dev = snap.get("deviceId") as String
        val at = snap.get("updatedAt")
        val ancestors = snap.getJSONArray("ancestors")
        val value = valueHash(snap.get("value"))
        check(snap.length() == 6 && snap.get("key") == name && name.length <= 230 &&
            dev.isNotBlank() && dev.length <= 128 && (at is Int || at is Long) &&
            snap.getLong("updatedAt") in 1L..9007199254740989L && snap.get("valueHash") == value &&
            ancestors.length() <= 32) { "牌组设置版本与参数不一致。" }
        val version = hash(listOf(name, dev, at, value).joinToString(",", "[", "]") { encode(it) })
        val seen = hashSetOf(version)
        for (i in 0 until ancestors.length()) {
            val ancestor = ancestors.get(i) as String
            check(digest.matches(ancestor) && seen.add(ancestor)) { "牌组设置版本链无效。" }
        }
        return JSONObject().put("valueHash", value).put("version", version).put("updatedAt", at)
    }

    private fun deckIds(root: JSONObject): Set<String> {
        val decks = root.getJSONArray("decks")
        return (0 until decks.length()).mapTo(hashSetOf()) { decks.getJSONObject(it).getString("id") }
    }

    // JSONObject 不保证遍历顺序。按原文逐项核对，避免重复键在过滤时被覆盖。
    private fun checkLegacyRow(raw: String, value: JSONObject) {
        val source = JSONTokener(raw)
        source.next('{')
        val names = linkedSetOf<String>()
        repeat(value.length()) { index ->
            if (index > 0) source.next(',')
            val name = source.nextValue() as String
            check(names.add(name)) { "旧牌组设置字段重复。" }
            source.next(':')
            source.nextValue()
        }
        source.next('}')
        check(raw == names.joinToString(",", "{", "}") {
            ContentChecks.quote(it) + ":" + encode(value.get(it))
        }) { "旧牌组设置原文与规范值不一致。" }
    }

    fun restore(db: SQLiteDatabase, root: JSONObject): JSONObject {
        val ids = deckIds(root)
        val folders = root.optJSONArray("folders") ?: JSONArray()
        val todo = (0 until folders.length()).mapTo(hashSetOf()) { folders.getJSONObject(it).getString("id") }
        val legacy = StudyProfiles.retired + setOf("readingPerDay", "buryNew", "buryReview", "buryLearning")
        val inactive = hashSetOf<String>()
        val values = JSONObject()
        val heads = JSONObject()
        db.rawQuery("SELECT folder_id,overrides,updated_at FROM deck_settings", null).use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getString(0)
                check((id in ids || id in todo) && !heads.has(id) && id !in inactive &&
                    rows.getString(2).toLong() in 1L..9007199254740991L)
                val raw = rows.getString(1)
                val value = JSONObject(raw)
                val removed = keys(value).intersect(legacy)
                if (removed.isNotEmpty()) {
                    checkLegacyRow(raw, value)
                    for (name in removed) value.remove(name)
                    // 仅有旧字段且没有版本的行不代表用户请求清空覆盖。
                    if (value.length() == 0) {
                        inactive.add(id)
                        continue
                    }
                }
                val digest = valueHash(value)
                if (removed.isEmpty()) check(hash(raw) == digest) { "牌组设置原文与规范值不一致。" }
                if (id !in ids) {
                    inactive.add(id)
                    continue
                }
                values.put(id, value)
                heads.put(id, JSONObject().put("valueHash", digest))
            }
        }
        val resets = hashSetOf<String>()
        db.rawQuery("SELECT key,value FROM settings WHERE key GLOB 'deckSyncReset:*'", null).use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getString(0).removePrefix("deckSyncReset:")
                check(id in ids && id !in inactive && !values.has(id) && rows.getString(1) == "true" && resets.add(id)) {
                    "牌组恢复继承标记与现有设置不一致。"
                }
                heads.put(id, JSONObject().put("valueHash", valueHash(JSONObject.NULL)))
            }
        }
        db.rawQuery("SELECT key,value FROM settings WHERE key GLOB 'deckSyncMeta:*'", null).use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getString(0).removePrefix("deckSyncMeta:")
                check(id !in inactive) { "旧牌组残留设置与已有版本冲突。" }
                val proof = head(id, JSONObject(rows.getString(1)))
                // 取消覆盖后、桌面首次导出前，历史版本仍指向上一次显式配置。
                if (id in resets) continue
                check(id in ids && proof.get("valueHash") == valueHash(values.opt(id) ?: JSONObject.NULL)) {
                    "牌组设置与桌面版本未对齐。"
                }
                heads.put(id, proof)
            }
        }
        if (heads.length() > 0) root.put("deckSettings", values).put("deckVersions", JSONObject(heads.toString()))
        return heads
    }

    fun checkLocal(root: JSONObject, heads: JSONObject) {
        val values = if (root.has("deckSettings")) root.getJSONObject("deckSettings") else JSONObject()
        check((!root.has("deckEdited") || root.getJSONObject("deckEdited").length() == 0) &&
            keys(values).all { heads.has(it) } && keys(heads).all { id ->
                heads.getJSONObject(id).get("valueHash") == valueHash(values.opt(id) ?: JSONObject.NULL)
            }) { "本机牌组排程已变化，保留双方设置。" }
    }

    /** 只接收值相同的首次登记或已有共同版本的后继。缺项不能当作恢复继承。 */
    fun apply(root: JSONObject, binding: JSONObject, incoming: JSONArray): Boolean {
        val prior = binding.getJSONObject("deckProfiles")
        checkLocal(root, prior)
        val ids = deckIds(root)
        val values = JSONObject()
        val next = JSONObject()
        var changed = false
        for (i in 0 until incoming.length()) {
            val snap = incoming.getJSONObject(i)
            val id = (snap.get("key") as String).removePrefix(key)
            check(id in ids && !next.has(id)) { "牌组设置重复或目标不存在。" }
            val proof = head(id, snap)
            val old = prior.optJSONObject(id)
            val same = old?.opt("version") == proof.get("version")
            if (old != null && !same) {
                val chain = snap.getJSONArray("ancestors")
                check(if (!old.has("version")) old.get("valueHash") == proof.get("valueHash")
                    else proof.getLong("updatedAt") > old.getLong("updatedAt") &&
                        (0 until chain.length()).any { chain.get(it) == old.get("version") }) {
                    "牌组排程没有可核对的共同版本。"
                }
            }
            if (!same) changed = true
            next.put(id, proof)
            if (!snap.isNull("value")) values.put(id, snap.getJSONObject("value"))
        }
        check(keys(prior).all { next.has(it) }) { "桌面缺少已确认的牌组排程。" }
        if (changed) {
            root.put("deckSettings", values).put("deckVersions", JSONObject(next.toString()))
            binding.put("deckProfiles", next)
        }
        return changed
    }
}
