package com.incremental.reading

import java.security.MessageDigest
import org.json.JSONObject

fun main() {
    val deck = "review-deck:child"
    val standard = DeckTree.standard
    fun snapshot() = JSONObject("""{"decks":[{"id":"$standard","title":"默认","position":-999999,"parentId":null},
        {"id":"$deck","title":"原组","position":1,"parentId":null}],"cards":[{"id":"c","kind":"cloze","deckId":"$deck"}]}""")
    fun proof() = JSONObject("""{"deckTitles":{"$deck":{"title":"原组","position":1,"parentId":null,"time":1}},
        "deckMemberships":{"c":{"deck":"$deck","at":2,"event":"x"}},"deckEvents":[]}""")
    fun remove(id: String, time: Long): JSONObject {
        val raw = """["review_deck","$id","__container__","off",{},$time]"""
        val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val edge = """{"scope":"review_deck","a":"$id","b":"__container__","state":"off","payload":{}}"""
        return JSONObject().put("id","memory:$hash").put("kind","memory").put("nodeId",id)
            .put("action","review_deck").put("afterState",edge).put("beforeState","{}").put("details","{}")
            .put("reviewedAt",time).put("undoneAt",JSONObject.NULL)
    }
    fun refused(root: JSONObject, binding: JSONObject, op: JSONObject, reason: String? = null) {
        val error = runCatching { DeckTree.merge(listOf(op),root,binding) }.exceptionOrNull()
        check(error != null && (reason == null || error.message == reason)) { error.toString() }
    }
    val missing = "删除牌组缺少卡片移出记录。"
    refused(snapshot(),proof(),remove(deck,3),missing)
    refused(snapshot().put("cards",org.json.JSONArray()),proof(),remove(deck,3),missing)
    refused(snapshot(),proof().put("deckMemberships",JSONObject()),remove(deck,3),missing)
    refused(snapshot(),proof(),remove(deck,0),"牌组事件已过期。")
    refused(snapshot(),proof(),remove(deck,3).put("id","memory:invalid"),"牌组事件摘要不一致。")
    refused(snapshot(),proof(),remove(standard,3))
    refused(snapshot(),proof(),remove("review-deck:unknown",3))
    val root = snapshot().put("cards",org.json.JSONArray())
    val binding = proof().put("deckMemberships",JSONObject())
    check(DeckTree.merge(listOf(remove(deck,3)),root,binding))
    check(root.getJSONArray("decks").length() == 1)
    check(binding.getJSONObject("deckTitles").getJSONObject(deck).getBoolean("deleted"))
    refused(root,binding,remove(deck,3),"牌组事件已过期。")
    refused(root,binding,remove(deck,4),"缺少删除前的牌组凭据。")
    println("PASS missing membership changes, stale and forged deletions, protected default and repeated removal")
}
