package com.incremental.reading

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** 仅用于合成库。调用前预置一个没有桌面引用且可从签名服务重新读取的附件。 */
internal fun checkCacheCleanup(db: Db, dir: File, client: SyncClient, id: String) {
    val store = PrivateAssets(dir)
    store.receive(id, client::readAssetChunk)
    val cache = dir.resolve("attachments").resolve(id)
    val draft = dir.resolve("attachment-drafts").resolve(id)
    draft.parentFile.mkdirs()
    cache.copyTo(draft)
    val initial = db.loadSnapshot()
    val one = JSONObject().put("content", "![[asset:$id]]")
    val two = JSONObject().put("answer", "![[asset:$id]]")
    fun keep() {
        db.cleanDownloadedAssets(store, listOf(client::unusedCache))
        check(cache.isFile)
    }
    fun snapshot(field: String, records: JSONArray) {
        db.saveSnapshot(JSONObject(initial).put(field, records).toString())
        keep()
    }
    snapshot("cards", JSONArray().put(one).put(two))
    snapshot("cards", JSONArray().put(two))
    for (field in listOf("trash", "conflicts", "recovery")) snapshot(field, JSONArray().put(one))
    db.saveSnapshot(initial)
    db.cleanDownloadedAssets(store, listOf(client::unusedCache, { emptySet() }))
    check(cache.isFile)
    db.cleanDownloadedAssets(store, listOf(client::unusedCache, { error("offline") }))
    check(cache.isFile)
    db.cleanDownloadedAssets(store, listOf({ ids ->
        db.saveSnapshot(JSONObject(initial).put("cards", JSONArray().put(two)).toString())
        client.unusedCache(ids)
    }))
    check(cache.isFile)
    db.saveSnapshot(initial)
    val sql = db.writableDatabase
    sql.execSQL("INSERT INTO sync_pending VALUES ('test','$one')")
    keep()
    sql.execSQL("DELETE FROM sync_pending WHERE event_id='test'")
    sql.execSQL("INSERT INTO review_log(event_id,before_state,after_state,details) VALUES ('test','null','{}','$two')")
    keep()
    sql.execSQL("DELETE FROM review_log WHERE event_id='test'")
    db.setKv("unknown", "1")
    keep()
    sql.execSQL("DELETE FROM kv_store WHERE key='unknown'")
    val original = dir.resolve("originals").resolve("a".repeat(64))
    original.parentFile.mkdirs()
    original.writeText("keep")
    db.cleanDownloadedAssets(store, listOf(client::unusedCache))
    check(!cache.exists() && original.readText() == "keep" && draft.isFile)
}
