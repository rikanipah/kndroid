package com.incremental.reading

import java.security.MessageDigest
import org.json.JSONObject

fun main() {
    val root = JSONObject("""{"cards":[{"id":"c","kind":"cloze","deckId":"review-deck:default"}],
        "decks":[{"id":"review-deck:default"},{"id":"a"},{"id":"b"},{"id":"local"}]}""")
    val binding = JSONObject("""{"deckTitles":{"a":{},"b":{}},"deckEvents":[],
        "deckMemberships":{"c":{"deck":"review-deck:default","at":-1,"event":""}}}""")
    fun move(at: Long, target: String): JSONObject {
        val payload = """{"containerId":"$target"}"""
        val body = """["review_deck_card","c","__membership__","on",$payload,$at]"""
        val hash = MessageDigest.getInstance("SHA-256").digest(body.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val edge = """{"scope":"review_deck_card","a":"c","b":"__membership__","state":"on","payload":$payload}"""
        return JSONObject().put("kind","memory").put("action","review_deck_card").put("id","memory:$hash")
            .put("nodeId","c").put("reviewedAt",at).put("undoneAt",JSONObject.NULL)
            .put("beforeState","{}").put("afterState",edge).put("details","{}")
    }
    val card = root.getJSONArray("cards").getJSONObject(0)
    check(DeckMembership.apply(listOf(move(30,"b"),move(20,"a")),root,binding))
    check(card.get("deckId") == "b" && binding.getJSONArray("deckEvents").length() == 2)
    val saved = root.toString() to binding.toString()
    for (op in listOf(move(20,"a"),move(30,"b"),move(40,"local"),move(40,"missing"),
        move(40,"a").put("id","memory:" + "0".repeat(64)),move(40,"a").put("undoneAt",41),
        move(40,"a").put("nodeId","other"),move(40,"a").put("reviewedAt","40"))) {
        check(runCatching { DeckMembership.apply(listOf(op),root,binding) }.isFailure)
        check(root.toString() to binding.toString() == saved)
    }
    val legacy = JSONObject(binding.toString())
    legacy.remove("deckMemberships")
    check(runCatching { DeckMembership.apply(listOf(move(40,"a")),root,legacy) }.isFailure)
    check(DeckMembership.apply(listOf(move(40,"review-deck:default")),root,binding))
    check(card.get("deckId") == "review-deck:default")
    println("PASS out-of-order deck moves, stale or invalid events, unknown decks, missing proof and default deck")
}
