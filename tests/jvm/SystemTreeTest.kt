package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

fun main() {
    val standard = SystemTree.standard
    val dir = "system-folder:custom"
    val root = JSONObject("""{"cards":[],"systemFolders":[
        {"id":"$standard","title":"默认","position":-999999,"parentId":null}]}""")
    val proof = JSONObject("""{"system_folder":{"$standard":{"title":"默认","position":-999999,
        "parentId":null,"at":-1,"event":""}},"system_card":{},"system_card_parent":{}}""")
    val binding = JSONObject().put("systemTree", proof).put("deckEvents", JSONArray())
    for (id in listOf("a","b","c")) {
        root.getJSONArray("cards").put(JSONObject("""{"id":"$id","kind":"material","systemPosition":1,
            "systemFolderId":"$standard","systemParentId":null}"""))
        proof.getJSONObject("system_card").put(id, JSONObject("""{"containerId":"$standard","position":1,"at":-1,"event":""}"""))
    }

    fun op(scope: String, a: String, b: String, payload: String, time: Int, state: String = "on"): JSONObject {
        val raw = """["$scope","$a","$b","$state",$payload,$time]"""
        val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        val id = "memory:" + bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        val edge = """{"scope":"$scope","a":"$a","b":"$b","state":"$state","payload":$payload}"""
        return JSONObject().put("id", id).put("kind","memory").put("nodeId",a).put("action",scope)
            .put("afterState",edge).put("reviewedAt",time).put("beforeState","{}")
            .put("details","{}").put("undoneAt",JSONObject.NULL)
    }
    fun move(id: String, target: String, at: Int) =
        op("system_card", id, "__membership__", """{"containerId":"$target","position":2}""", at)
    fun folder(id: String, parent: String) =
        op("system_folder", id, "__container__", """{"title":"分组","parentId":$parent,"position":1}""", 3)
    fun attach(id: String, parent: String, at: Int, state: String = "on") =
        op("system_card_parent", id, parent, "{}", at, state)
    fun reject(vararg changes: JSONObject) {
        val before = root.toString() to binding.toString()
        check(runCatching { SystemTree.merge(changes.toList(), root, binding) }.isFailure)
        check(before == root.toString() to binding.toString())
    }

    SystemTree.checkLocal(root, binding)
    reject(move("a",dir,2))
    reject(move("x",standard,2))
    reject(move("a",standard,2).put("id","memory:"+"0".repeat(64)))
    reject(attach("a","b",1),attach("b","a",2))
    reject(attach("a","x",1))
    reject(folder(dir,"null"),folder(dir,"null"))
    reject(folder(dir,"\"system-folder:b\""),folder("system-folder:b","\"$dir\""))
    reject(op("system_folder",dir,"__container__","{}",1,"off"))
    val changes = listOf(attach("c","b",6), move("a",dir,4), attach("b","a",5), folder(dir,"null"))
    check(SystemTree.merge(changes, root, binding))
    val rows = root.getJSONArray("cards")
    check((0..2).all { rows.getJSONObject(it).get("systemFolderId") == dir })
    reject(attach("b","c",4))
    reject(attach("a","c",7))
    val drop = op("system_folder",dir,"__container__","{}",10,"off")
    val moved = listOf("a","b","c").map { move(it,standard,10) }
    val detached = listOf(attach("b","a",10,"off"),attach("c","b",10,"off"))
    reject(op("system_folder",standard,"__container__","{}",10,"off"))
    reject(drop)
    reject(drop,*moved.toTypedArray())
    reject(drop,*moved.drop(1).toTypedArray(),*detached.toTypedArray())
    reject(drop,*moved.take(2).toTypedArray(),*detached.toTypedArray())
    val copy = JSONObject(root.toString())
    val saved = JSONObject(binding.toString())
    check(SystemTree.merge((moved + detached + drop).reversed(),copy,saved))
    check(copy.getJSONArray("systemFolders").length() == 1)
    SystemTree.checkLocal(copy, saved)
    val before = copy.toString() to saved.toString()
    val revive = op("system_folder",dir,"__container__","""{"title":"分组","parentId":null,"position":1}""",15)
    check(runCatching { SystemTree.merge(listOf(folder(dir,"null")),copy,saved) }.isFailure)
    check(runCatching { SystemTree.merge(listOf(revive,move("a",dir,12)),copy,saved) }.isFailure)
    check(before == copy.toString() to saved.toString())
    check(SystemTree.merge(listOf(revive,move("a",dir,15)),copy,saved))
    SystemTree.checkLocal(copy, saved)
    println("PASS system folder removal, missing move, missing detachment, stale replay and restore")
    check(SystemTree.merge(listOf(attach("b","a",8,"off")), root, binding))
    check(rows.getJSONObject(0).get("systemFolderId") == dir)
    check((1..2).all { rows.getJSONObject(it).get("systemFolderId") == standard })
    SystemTree.checkLocal(root, binding)
    val origin = mapOf("sort" to 4, "pending" to 3, "read" to 1, "paused" to false, "later" to 2)
    fun insert(id: String, kind: String = "material"): ContentChecks.Plan {
        val value = mapOf("kind" to kind, "position" to -15, "parentId" to "folder:unfiled",
            "todoStart" to mapOf("origin" to origin, "due" to 1700000000000L))
        return ContentChecks.Plan(ContentChecks.Version("v$id", id, emptyList(), value), false, true)
    }
    val batch = listOf(insert("new"), insert("topic", "topic"))
    val legacy = JSONObject(root.toString())
    check(!NewCards.stage(legacy, batch, JSONObject()))
    check(legacy.getJSONArray("cards").getJSONObject(3).isNull("systemFolderId"))
    check(NewCards.stage(root, batch, binding))
    check(rows.length() == 5 && rows.getJSONObject(4).isNull("systemFolderId"))
    check(rows.getJSONObject(3).getLong("systemPosition") == -15L)
    check(rows.getJSONObject(3).getString("systemFolderId") == standard)
    check(runCatching { NewCards.stage(root, batch, binding) }.isFailure)
    check(runCatching { NewCards.stage(root, listOf(insert(dir)), binding) }.isFailure)
    check(SystemTree.merge(listOf(attach("new","a",9)), root, binding))
    check(rows.getJSONObject(3).getString("systemFolderId") == dir)
    check(rows.getJSONObject(3).isNull("parentId") && rows.getJSONObject(3).getString("folderId") == "folder:unfiled")
    SystemTree.checkLocal(root, binding)
    println("PASS new material defaults, mixed topic, legacy, duplicate, folder collision and new parent")
    rows.getJSONObject(1).put("systemPosition",9)
    reject(attach("b","a",9))
    println("PASS independent system positions, parent projection, detachment, cycle, digest, stale and local protection")
}
