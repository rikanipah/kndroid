package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 只登记经编辑入口保存的参数，保留共同基线，回执丢失后复用同一设备和时间。 */
internal object ProfileEdits {
    const val DRAFT = "profileDraft"
    private const val PREFIX = "deckOverrides:"
    private fun names(o: JSONObject) = o.keys().asSequence().map { it as String }.toSet()
    private fun values(root: JSONObject, decks: Boolean): JSONObject =
        root.optJSONObject(if (decks) "deckSettings" else "settings") ?: JSONObject()

    private fun hashes(root: JSONObject): JSONObject {
        val out = JSONObject()
        for (deck in listOf(false, true)) {
            val fields = values(root, deck)
            val keys = if (deck) names(fields) else names(fields) - StudyProfiles.local
            for (name in keys) {
                val v = fields.get(name)
                if (deck) out.put(PREFIX + name, DeckProfiles.valueHash(v))
                else out.put(name, StudyProfiles.digest(name, v))
            }
        }
        return out
    }

    fun baseline(root: JSONObject, binding: JSONObject) {
        val draft = binding.optJSONObject(DRAFT) ?: return
        check(hashes(root).contentFields() == draft.getJSONObject("hashes").contentFields()) {
            "本机学习参数在保存后又有变化，已停止同步。"
        }
        val merged = StudyProfiles.localEntries(root)
        val saved = draft.getJSONObject("settings")
        for (name in names(saved) - StudyProfiles.local) merged.put(name, saved.get(name))
        root.put("settings", merged)
        root.put("deckSettings", JSONObject(draft.getJSONObject("deckSettings").toString()))
        root.remove("deckEdited")
    }

    fun stage(old: JSONObject, next: JSONObject, binding: JSONObject) {
        val previous = binding.optJSONObject(DRAFT)
        baseline(old, binding)
        DeckProfiles.checkLocal(old, binding.getJSONObject("deckProfiles"))
        StudyProfiles.checkLocal(old, binding.getJSONObject("studyProfiles"))
        DeckProfiles.checkModel(values(next, false), "FSRS-6")
        val target = hashes(next)
        val base = hashes(old)
        val at = maxOf(System.currentTimeMillis(), (previous?.optLong("time") ?: 0L) + 1)
        if (base.contentFields() == target.contentFields()) {
            binding.remove(DRAFT)
            next.remove("deckEdited")
            return
        }
        val oldSynced = names(values(old, false)) - StudyProfiles.local
        val nextSynced = names(values(next, false)) - StudyProfiles.local
        check(nextSynced.containsAll(oldSynced)) { "学习参数缺失，请显式恢复默认值。" }
        val savedSettings = JSONObject()
        val oldSettings = values(old, false)
        for (name in oldSynced) savedSettings.put(name, oldSettings.get(name))
        binding.put(DRAFT, JSONObject().put("settings", savedSettings).put("deckSettings", values(old, true))
            .put("hashes", target).put("time", at))
    }

    // 对每个修改项先检查共同版本。相同值可幂等确认，不以时间强行覆盖另一端。
    fun plan(local: JSONObject, binding: JSONObject, remote: JSONArray, decks: Boolean): List<JSONObject> {
        val draft = binding.optJSONObject(DRAFT) ?: return emptyList()
        val heads = binding.getJSONObject(if (decks) "deckProfiles" else "studyProfiles")
        val old = values(draft, decks)
        val next = values(local, decks)
        val incoming = (0 until remote.length()).map { remote.getJSONObject(it) }.associateBy { it.getString("key") }
        val result = mutableListOf<JSONObject>()
        val keys = if (decks) names(next) + names(old) else (names(next) + names(old)) - StudyProfiles.local
        for (name in keys) {
            val key = if (decks) PREFIX + name else name
            val value = next.opt(name) ?: JSONObject.NULL
            val digest = if (decks) DeckProfiles.valueHash(value) else StudyProfiles.digest(name, value)
            val prior = heads.optJSONObject(name)
            if (prior?.opt("valueHash") == digest) continue
            val current = incoming[key]
            if (current?.opt("valueHash") == digest) continue
            val proof = current?.let { if (decks) DeckProfiles.head(name, it) else StudyProfiles.proof(it) }
            check(if (prior == null) current == null else
                proof != null && proof.get("valueHash") == prior.get("valueHash") &&
                    (!prior.has("version") || prior.get("version") == proof.get("version"))) {
                "两端均修改了设置 $key，已保留双方值，请核对。"
            }
            val chain = linkedSetOf<String>()
            if (proof != null) {
                chain.add(proof.getString("version"))
                val older = current.getJSONArray("ancestors")
                for (i in 0 until older.length()) chain.add(older.getString(i))
            }
            val time = maxOf(draft.getLong("time"), (proof?.getLong("updatedAt") ?: 0L) + 1)
            result.add(JSONObject().put("key",key).put("value",value).put("updatedAt",time)
                .put("deviceId",binding.getJSONObject("route").getString("deviceId"))
                .put("valueHash",digest).put("ancestors",JSONArray(chain.take(32))))
        }
        return result
    }

    fun remoteChange(local: JSONObject, binding: JSONObject, rows: JSONArray, deck: Boolean): Boolean {
        val heads = binding.getJSONObject(if (deck) "deckProfiles" else "studyProfiles")
        val fields = values(local, deck)
        return (0 until rows.length()).any { index ->
            val row = rows.getJSONObject(index)
            val key = if (deck) row.getString("key").removePrefix(PREFIX) else row.getString("key")
            val hash = row.getString("valueHash")
            val desired = if (deck) DeckProfiles.valueHash(fields.opt(key) ?: JSONObject.NULL)
                else if (fields.has(key)) StudyProfiles.digest(key, fields.get(key)) else null
            hash != heads.optJSONObject(key)?.opt("valueHash") && hash != desired
        }
    }

    fun replace(remote: JSONArray, writes: List<JSONObject>): JSONArray {
        val changed = writes.map { it.getString("key") }.toSet()
        val rows = (0 until remote.length()).map { remote.getJSONObject(it) }
        return JSONArray(rows.filter { it.getString("key") !in changed } + writes)
    }
}

internal fun Db.commitProfiles(json: String) {
    val db = writableDatabase
    db.beginTransaction()
    try {
        val binding = getKv("desktop_restore")?.let { JSONObject(it) }
        if (binding != null && binding.has("studyProfiles") && binding.has("deckProfiles")) {
            val next = JSONObject(json)
            ProfileEdits.stage(JSONObject(loadSnapshot()), next, binding)
            setKv("desktop_restore", binding.toString())
            saveSnapshot(next.toString())
        } else saveSnapshot(json)
        db.setTransactionSuccessful()
    } finally { db.endTransaction() }
}
