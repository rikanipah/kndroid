package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

fun main() {
    val id = "review-deck:a"
    fun reject(block: () -> Unit) = check(runCatching(block).isFailure)
    fun settings(raw: String) = DeckProfiles.valueHash(JSONObject(raw))
    for (raw in listOf("""{"desiredRetention":0.69}""","""{"maximumInterval":36501}""",
        """{"fsrsVersion":"FSRS-8"}""","""{"fsrsWeights":[0.2]}""","""{"newPerDay":1.5}""",
        """{"reviewPerDay":"1"}""","""{"enableShortTerm":0}""","""{"learningSteps":["2x"]}""",
        """{"readingPerDay":1}""","""{"easyDays":[1]}""","""{"ignoreRevlogsBefore":"2025-02-29"}""",
        """{"leechAction":"other"}""","""{"notASetting":true}""","{}")) reject { settings(raw) }
    check(settings("""{"reviewPerDay":null,"newPerDay":0}""") ==
        settings("""{"newPerDay":0,"reviewPerDay":null}"""))
    check(settings("""{"newPerDay":null}""") != DeckProfiles.valueHash(JSONObject.NULL))
    val weights = JSONArray(List(34) { 0.5 })
    val v7 = JSONObject().put("fsrsVersion","FSRS-7").put("fsrsWeights",weights)
    check(DeckProfiles.valueHash(v7).length == 64)
    reject { DeckProfiles.valueHash(v7.put("fsrsVersion","FSRS-6")) }
    reject { DeckProfiles.valueHash(v7.put("fsrsVersion","FSRS-7").put("fsrsWeights",JSONArray(List(21) { 1 }))) }
    val root = JSONObject("""{"decks":[{"id":"$id"}]}""")
    val binding = JSONObject().put("deckProfiles",JSONObject())
    fun change(time: Long, value: Any, prior: String? = null) = JSONObject()
        .put("key","deckOverrides:$id").put("deviceId","desktop").put("updatedAt",time)
        .put("value",value).put("valueHash",DeckProfiles.valueHash(value))
        .put("ancestors",JSONArray().apply { if (prior != null) put(prior) })
    val value = JSONObject("""{"desiredRetention":0.9,"newPerDay":0}""")
    val first = change(5,value)
    fun apply(vararg values: JSONObject) = DeckProfiles.apply(root,binding,JSONArray(values.toList()))
    check(apply(first) && !apply(first))
    val version = binding.getJSONObject("deckProfiles").getJSONObject(id).getString("version")
    val saved = root.toString() to binding.toString()
    for (key in StudyProfiles.retired + setOf("readingPerDay", "buryNew", "buryReview", "buryLearning")) {
        val mixed = JSONObject(value.toString()).put(key, 1)
        reject { apply(JSONObject(first.toString()).put("value", mixed)
            .put("valueHash", DeckProfiles.hash(mixed.toString()))) }
    }
    reject { apply() }
    reject { apply(first,first) }
    reject { apply(change(6,JSONObject.NULL)) }
    reject { apply(change(4,JSONObject.NULL,version)) }
    reject { apply(change(6,JSONObject.NULL,version).put("valueHash","0".repeat(64))) }
    reject { apply(change(6,JSONObject.NULL,version).put("key","deckOverrides:review-deck:missing")) }
    reject { apply(change(6,JSONObject.NULL,version).put("ancestors",JSONArray().put(version).put(version))) }
    check(root.toString() to binding.toString() == saved)
    root.put("deckEdited",JSONObject().put(id,true))
    reject { apply(change(6,JSONObject.NULL,version)) }
    root.remove("deckEdited")
    check(apply(change(6,JSONObject.NULL,version)))
    check(!root.getJSONObject("deckSettings").has(id))
    println("PASS inherited settings, invalid values, explicit null, duplicate, missing, stale, divergent and local edits")
}
