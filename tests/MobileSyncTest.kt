package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 合成库联测。第二个对端出现恢复代次，备用地址指向未回溯服务，重开仍须保护待发。 */
internal fun checkRestoreBarrier(db: Db, dir: File, first: String, second: String, step: String) {
    if (step == "normal") db.saveSyncConfig(db.loadSyncConfig().put("deviceId", "android-12345678"))
    val cfg = db.loadSyncConfig()
    fun group(vararg addresses: String) = JSONObject().put("addresses", JSONArray(addresses.toList()))
    fun run(full: Boolean) = db.runMobileSync(cfg, "test", full, PrivateAssets(dir), null, {})
    if (step == "first" || step == "during") {
        cfg.put("enabled", true).put("connected", true).put("passphrase", "synthetic-attachment")
        val peers = JSONArray()
        if (step == "first") peers.put(group(first))
        peers.put(group(second, first))
        cfg.put("peers", peers)
        db.saveSyncConfig(cfg)
        db.saveSnapshot(JSONObject(db.loadSnapshot()).put("localDraft", "本机改文").toString())
        db.queueOp(JSONObject().put("id", "pending").put("kind", "reading").toString())
    }
    if (step == "removed") cfg.put("peers", JSONArray().put(group(first)))
    if (step == "normal") {
        cfg.put("enabled", true).put("passphrase", "synthetic-attachment")
            .put("peers", JSONArray().put(group("http://127.0.0.1:1", first)))
        val client = SyncClient(first, "synthetic-attachment", "test", cfg.getString("deviceId"), SyncProtocol.ASCENDING)
        val heads = ContentChecks.heads(client.pullContentVersions())
        val cards = JSONArray()
        val folders = JSONArray()
        for (h in heads) {
            val item = JSONObject(h.value).put("id", h.node).put("revision", 1)
            if (item.getString("kind") == "folder") folders.put(item) else cards.put(item)
        }
        db.saveSnapshot(JSONObject().put("cards", cards).put("folders", folders).toString())
        db.setKv("content_heads", JSONObject(heads.associate { it.node to it.id }).toString())
        repeat(2) {
            val error = run(it == 1)
            check(error == null && db.loadSyncConfig().getBoolean("connected")) { error ?: "未连接" }
        }
        return
    }
    val before = db.loadSnapshot()
    val error = run(step != "first")
    check(error?.contains("回溯") == true) { error ?: "错误地继续同步" }
    val saved = db.loadSyncConfig()
    check(!saved.getBoolean("connected") && saved.getString("restoreBlockedAddress") == second)
    check(before == db.loadSnapshot() && JSONObject(before).getString("localDraft") == "本机改文")
    check(db.pendingOps().single().first == "pending" && db.getKv("content_heads") == null)
}
