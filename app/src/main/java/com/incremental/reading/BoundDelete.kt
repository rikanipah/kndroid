package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** 共享库单卡删除。先请桌面确认，再原子更新本机快照、版本和回收站。 */
internal object BoundDelete {
    private const val changed = "版本已变化，请同步后重新选择卡片。"
    private const val desktop = "此卡有下级、关联或受保护的内容，请在桌面处理。"
    private const val uncertain = "未核对到桌面删除结果，请重试同一张卡或在桌面核对。"

    private fun card(root: JSONObject, id: String): JSONObject {
        val rows = root.getJSONArray("cards")
        var selected: JSONObject? = null
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            check(listOf("parentId", "sourceId", "systemParentId").none { row.opt(it) == id }) { desktop }
            if (row.getString("id") == id) {
                check(selected == null && row.getString("kind") in setOf("topic", "cloze") &&
                    row.isNull("sourceId") && row.isNull("anchor") && !row.optBoolean("readingPointsProtected") &&
                    (row.contentFields()["tags"] as? List<*>)?.contains("hold") != true) { desktop }
                selected = row
            }
        }
        for (key in listOf("relations", "prerequisites")) {
            check(runCatching { NewCards.checkReferences(root.getJSONArray(key), setOf(id)) }.isSuccess) { desktop }
        }
        return checkNotNull(selected) { changed }
    }

    fun preview(db: Db, id: String): JSONObject {
        if (db.getKv("desktop_restore") == null) return JSONObject().put("bound", false)
        val selected = card(JSONObject(db.loadSnapshot()), id)
        val base = JSONObject(db.getKv("content_heads") ?: "{}").optString(id)
        check(base.matches(Regex("[0-9a-f]{64}"))) { changed }
        return JSONObject().put("bound", true).put("id", id).put("version", base).put("title", selected.getString("title"))
    }

    fun run(db: Db, selection: JSONObject, installedVersion: String, assets: PrivateAssets,
            indexDownloaded: (String) -> Unit) = synchronized(LibraryAccess) {
        val cfg = db.loadSyncConfig()
        val binding = JSONObject(checkNotNull(db.getKv("desktop_restore")) { changed })
        val address = binding.getString("address")
        check(db.getKv("local_recovery_hold") == null && cfg.getBoolean("enabled") &&
            cfg.singleDesktop() == address && cfg.optString("restoreBlockedAddress").isEmpty()) {
            "请先核对共享库连接与回溯状态。"
        }
        val client = SyncClient(address, cfg.optString("passphrase", ""), installedVersion, cfg.pairingId(),
            db.syncPriorityScale(), binding, assets.invites)
        try {
            client.assertClockAligned(requireDeletion = true)
            val receive: (String) -> Unit = { id ->
                assets.receive(id, client::readAssetChunk)
                indexDownloaded(id)
            }
            if (selection.has("batch")) BranchDelete.apply(db, selection, client, client::deleteBranch, receive)
            else apply(db, selection, client, client::deleteCard, receive)
        } catch (err: RestoreRequired) {
            cfg.put("restoreBlockedAddress", err.address).put("connected", false)
            db.saveSyncConfig(cfg)
            throw err
        }
    }

    fun apply(db: Db, selection: JSONObject, client: SyncClient, send: (JSONObject) -> JSONObject,
              ensureAsset: (String) -> Unit) {
        val id = selection.getString("id")
        val base = selection.getString("version")
        val raw = checkNotNull(db.getKv("desktop_restore")) { changed }
        val binding = JSONObject(raw)
        val bases = checkNotNull(db.getKv("content_heads")) { changed }
        val heads = JSONObject(bases)
        check(heads.optString(id) == base && db.pendingOps().isEmpty()) { "请先同步待发记录并核对版本。" }
        val snapshot = db.loadSnapshot()
        val root = JSONObject(snapshot)
        val selected = card(root, id)
        check(selected.getString("title") == selection.getString("title")) { changed }
        val canonical = """["ir-card-content-v1",${ContentChecks.quote(id)},[${ContentChecks.quote(base)}],null]"""
        val version = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()).joinToString("") { "%02x".format(it) }
        val now = System.currentTimeMillis()
        val deletion = JSONObject().put("nodeId", id).put("parents", JSONArray().put(base))
            .put("id", version).put("createdAt", now).put("value", JSONObject.NULL)
        ContentChecks.decode(deletion.contentFields())
        // 回执丢失时只允许重投同一父版本的同一删除，不能覆盖后续编辑或恢复。
        val versions = client.pullContentVersions()
        val current = ContentChecks.heads(versions).singleOrNull { it.node == id }
        check(current?.id == base || current?.id == version) { changed }
        val before = db.prepareContent(versions.filterNot { it.id == version }, false, ensureAsset)
        check(before.snapshot == snapshot && before.bases == bases &&
            before.plans.all { !it.insert && !it.update && heads.optString(it.head.node) == it.head.id }) { changed }
        val old = before.plans.single { it.head.node == id }.head
        val value = checkNotNull(old.value) { changed }
        val seed = checkNotNull(value["todoStart"] as? Map<*, *>) { desktop }
        val row = JSONObject().put("card", selected).put("version", version).put("kind", value["kind"])
            .put("seed", JSONObject(seed)).put("parentId", value["parentId"]).put("deletedAt", now)
        DesktopTrash.recover(old, row, selected.getString("folderId"), emptySet())
        val trash = binding.optJSONObject("trash") ?: JSONObject()
        check(!trash.has(id)) { changed }
        binding.put("trash", trash.put(id, row))
        val cards = root.getJSONArray("cards")
        root.put("cards", JSONArray().apply {
            for (i in 0 until cards.length()) if (cards.getJSONObject(i).getString("id") != id) put(cards.getJSONObject(i))
        })
        heads.remove(id)
        val history = BoundTrash.histories(db, listOf(id)).getValue(id)
        fun unchanged() = db.loadSnapshot() == snapshot && db.getKv("content_heads") == bases &&
            db.getKv("desktop_restore") == raw && db.pendingOps().isEmpty()
        check(unchanged()) { changed }
        val reply = send(JSONObject().put("deletion", deletion).put("restore", false)
            .put("historyDigest", history).put("includeReason", true))
        check(reply.optString("nodeId") == id && reply.optString("deletionId") == version &&
            reply.optString("status") == "applied" && reply.optString("headId") == version &&
            reply.optString("historyDigest") == history) {
            when (reply.optString("reason")) {
                "editing" -> "桌面正在编辑，请结束编辑后重试。"
                "history_changed", "history_undone", "schedule_conflict" -> "请先在桌面核对学习记录。"
                else -> uncertain
            }
        }
        // 重试时保留原始删除时间，避免把网络重连时间当作删除时间。
        val confirmed = client.pullContentVersions { deleted, stamp ->
            if (deleted == version) row.put("deletedAt", stamp)
        }
        val latest = ContentChecks.heads(confirmed).singleOrNull { it.node == id }
        check(latest?.id == version && latest.value == null && latest.parents == listOf(base)) { uncertain }
        client.checkGrant()
        val sql = db.writableDatabase
        sql.beginTransaction()
        try {
            check(unchanged() && BoundTrash.histories(db, listOf(id)).getValue(id) == history) { uncertain }
            db.saveSnapshot(root.toString())
            db.setKv("content_heads", heads.toString())
            db.setKv("desktop_restore", binding.toString())
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
        }
    }
}
