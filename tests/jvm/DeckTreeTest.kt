package com.incremental.reading

import java.security.MessageDigest
import org.json.JSONObject

fun main() {
    val standard = "review-deck:default"
    val a = "review-deck:a"
    val b = "review-deck:b"
    val root = JSONObject("""{"decks":[{"id":"$standard","title":"默认","parentId":null,"position":-999999}]}""")
    val binding = JSONObject("""{"deckTitles":{"$standard":{"title":"默认","parentId":null,"position":-999999,"time":-1}},"deckEvents":[]}""")
    fun change(id: String, parent: String?, time: Long, pos: Long = 1, state: String = "on"): JSONObject {
        val up = parent?.let { ContentChecks.quote(it) } ?: "null"
        val payload = """{"title":"组$time","parentId":$up,"position":$pos}"""
        val raw = """["review_deck","$id","__container__","$state",$payload,$time]"""
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val edge = """{"scope":"review_deck","a":"$id","b":"__container__","state":"$state","payload":$payload}"""
        return JSONObject().put("kind","memory").put("action","review_deck").put("nodeId",id)
            .put("id","memory:$digest").put("reviewedAt",time).put("undoneAt",JSONObject.NULL)
            .put("beforeState","{}").put("afterState",edge).put("details","{}")
    }
    fun rejects(vararg ops: JSONObject) {
        val before = root.toString() to binding.toString()
        check(runCatching { DeckRename.apply(ops.toList(),root,binding) }.isFailure)
        check(root.toString() to binding.toString() == before)
    }
    check(DeckRename.apply(listOf(change(b,a,5), change(a,null,10)),root,binding))
    val titles = binding.getJSONObject("deckTitles")
    check(titles.getJSONObject(b).get("parentId") == a)
    rejects(change(a,b,13))
    rejects(change(a,a,13))
    rejects(change(b,"review-deck:missing",13))
    rejects(change(b,null,13), change(a,null,14,state="off"))
    rejects(change(a,null,10))
    rejects(change(a,null,9))
    rejects(change(a,null,14).put("id","memory:" + "0".repeat(64)))
    rejects(change(a,null,14,-999999))
    rejects(change(a,null,14,9007199254740992L))
    rejects(change(standard,a,14,-999999))
    rejects(change("other",null,14))
    val local = root.getJSONArray("decks").getJSONObject(1)
    check(local.get("id") == a)
    local.put("position",2)
    rejects(change(b,null,14))
    local.put("position",1)
    // 第一条移动暂时形成环，整批完成后父子翻转，最终树合法。
    check(DeckRename.apply(listOf(change(b,null,21,0), change(a,b,20)),root,binding))
    check(titles.getJSONObject(a).get("parentId") == b && titles.getJSONObject(b).isNull("parentId"))
    val sameTime = listOf(change(a,b,30,0),change(a,b,30,1)).sortedBy { it.getString("id") }
    check(DeckRename.apply(sameTime.reversed(),root,binding))
    check(titles.getJSONObject(a).get("event") == sameTime.last().get("id"))
    rejects(sameTime.first())
    check(binding.getJSONArray("deckEvents").length() == 6)
    check(DeckRename.apply(listOf(change(standard,null,40,-999999)),root,binding))
    DeckRename.checkLocal(root,binding)
    check(root.getJSONArray("decks").getJSONObject(0).get("title") == "组40")
    println("PASS deck ancestry, parent reversal, same-time order, invalid batches, local drift and default deck")
}
