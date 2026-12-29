package com.incremental.reading

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/** 资料库管理、回收站维护、附件占用审计与后台存档清理协调器。 */
internal class NativeLibraryOps(
    private val page: LibraryPage,
    private val currentDb: () -> Db,
    private val libraries: LibraryRegistry,
    private val onSwitchDb: (LibraryRegistry.Entry) -> Unit,
    private val installedVersion: String,
    private val assets: PrivateAssets,
    private val images: CardImages?,
    private val folderWarning: () -> Unit,
) {
    private val db: Db get() = currentDb()
    private var checkedLibrary: Db? = null

    fun publish() {
        // SQLite 已提交。目录失去授权不会让前端误以为本地保存失败并重复评分。
        try {
            libraries.publish(db)
        } catch (_: Exception) {
            folderWarning()
        }
    }

    fun cleanupOriginals(current: Db) {
        val next = current.retryOriginals(assets) ?: return
        Thread {
            var after: String = next
            while (page.alone()) {
                after = try {
                    page.access {
                        if (db === current) current.retryOriginals(assets, after) else null
                    }
                } catch (_: IllegalStateException) {
                    null
                } ?: break
            }
        }.start()
    }

    fun cleanupArchives(current: Db) {
        Thread {
            try {
                page.access {
                    if (db === current && page.alone()) {
                        ArchiveShelf.prune(current, System.currentTimeMillis()) {
                            java.io.File(current.writableDatabase.path).parentFile!!.usableSpace
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("Kasaneri", "存档维护未完成，将在下次打开资料库时重试。", e)
            }
        }.start()
    }

    fun loadSnapshot(): String = page.access {
        val current = db
        val snapshot = current.loadSnapshot()
        publish()
        if (checkedLibrary !== current) {
            FileHistory.expire(current)
            checkedLibrary = current
            cleanupOriginals(current)
            cleanupArchives(current)
        }
        snapshot
    }

    fun manageLibrary(action: String, id: String, value: String): String = page.access {
        try {
            check(page.alone()) { "请先关闭其他资料库窗口。" }
            when (action) {
                "retentionRead", "retentionSave" -> {
                    check(id == libraries.activeEntry().id && db.databaseName == libraries.activeEntry().dbName) { "资料库已切换，请重试。" }
                    if (action == "retentionRead") LocalRetention.read(db.readableDatabase).json()
                    else LocalRetention.parse(value).json().also { db.setKv(LocalRetention.key, it) }
                }
                "fileList", "fileCompare", "fileRestore" -> {
                    check(id == libraries.activeEntry().id && db.databaseName == libraries.activeEntry().dbName) {
                        "资料库已切换，请重试。"
                    }
                    if (action == "fileList") FileHistory.list(db).toString()
                    else {
                        val restore = action == "fileRestore"
                        if (restore) {
                            check(images != null && images.protectedDrafts().isEmpty()) { "请先处理附件草稿。" }
                        }
                        val result = FileHistory.select(db, JSONObject(value), restore, assets::verified)
                        if (result.optBoolean("changed")) publish()
                        result.toString()
                    }
                }
                "assetUsage", "assetRetry" -> handleAssetUsage(action, id)
                "trashDays", "trashPurge", "trashCleanup" -> {
                    check(id == libraries.activeEntry().id) { "资料库已切换，请重试。" }
                    val result = OfflineCleanup.run(db, action, value, System.currentTimeMillis()) { ids ->
                        db.captureOriginals(assets, ids)
                    }
                    if (result.getBoolean("changed")) publish()
                    if (action != "trashDays") cleanupOriginals(db)
                    if (action == "trashCleanup") cleanupArchives(db)
                    result.toString()
                }
                "boundDeletePreview", "boundBranchPreview", "boundBatchPreview", "boundDelete" -> {
                    check(id == libraries.activeEntry().id && db.databaseName == libraries.activeEntry().dbName) {
                        "资料库已切换，请重新选择卡片。"
                    }
                    when (action) {
                        "boundBatchPreview" -> BranchDelete.previewBatch(db, JSONArray(value)).toString()
                        "boundBranchPreview" -> BranchDelete.preview(db, value).toString()
                        "boundDeletePreview" -> BoundDelete.preview(db, value).toString()
                        else -> {
                            check(images != null && images.protectedDrafts().isEmpty()) { "请先处理附件草稿。" }
                            BoundDelete.run(db, JSONObject(value), installedVersion, assets, images::indexDownloaded)
                            publish()
                            "{}"
                        }
                    }
                }
                "boundRestore" -> {
                    check(id == libraries.activeEntry().id && db.databaseName == libraries.activeEntry().dbName) {
                        "资料库已切换，请重新打开回收站。"
                    }
                    check(images != null && images.protectedDrafts().isEmpty()) { "请先处理附件草稿。" }
                    val error = db.runMobileSync(
                        db.loadSyncConfig(), installedVersion, false, assets,
                        null, images::indexDownloaded, JSONObject(value)
                    )
                    publish()
                    check(error == null) { error ?: "还原未完成，请重新同步。" }
                    "{}"
                }
                "trashList", "trashRestore", "trashMove" -> handleTrash(action, id, value)
                else -> libraries.manage(action, id, value).toString()
            }
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "资料库操作失败。").toString()
        }
    }

    private fun handleAssetUsage(action: String, id: String): String {
        check(id == libraries.activeEntry().id) { "资料库已切换，请重试。" }
        val current = db
        val independent = current.isIndependent()
        if (action == "assetRetry") {
            check(independent) { "同步库的下载缓存由同步流程核对。" }
            cleanupOriginals(current)
        }
        val pending = current.readableDatabase.compileStatement(
            "SELECT count(*) FROM kv_store WHERE key GLOB '${RETIRE_PREFIX}*'"
        ).use { it.simpleQueryForLong() }
        val snapshot = current.loadSnapshot()
        val all = PortableLibrary.cardAssets(snapshot)
        val cards = JSONObject(snapshot).getJSONArray("cards")
        val live = PortableLibrary.cardAssets(JSONObject().put("cards", cards).toString())
        val assetRegex = Regex("""!\[\[asset:([a-f0-9]{64})(?:\|[1-9]\d{0,3})?(?:\|ir-name=([^\]|\r\n]{1,255}))?[^\]]*\]\]""")
        val cardRefs = LinkedHashMap<String, MutableList<Pair<String, String>>>()
        val assetNames = LinkedHashMap<String, String>()
        for (i in 0 until cards.length()) {
            val card = cards.optJSONObject(i) ?: continue
            val cid = card.optString("id", "")
            val ctitle = card.optString("title", "").ifBlank { "无标题" }
            val text = card.optString("content", "") + "\n" + card.optString("answer", "")
            val seen = HashSet<String>()
            for (m in assetRegex.findAll(text)) {
                val aid = m.groupValues[1]
                val rawName = m.groupValues[2]
                if (rawName.isNotEmpty() && aid !in assetNames) {
                    assetNames[aid] = try {
                        java.net.URLDecoder.decode(rawName, "UTF-8")
                    } catch (_: Exception) { rawName }
                }
                if (cid.isNotEmpty() && seen.add(aid)) {
                    cardRefs.getOrPut(aid) { ArrayList() }.add(cid to ctitle)
                }
            }
        }
        val itemsList = all.map { aid ->
            val (src, sz) = assets.fileMeta(aid)
            val kind = images?.kind(aid) ?: if (src == "missing") "missing" else "file"
            val refs = cardRefs[aid].orEmpty()
            JSONObject()
                .put("id", aid)
                .put("name", assetNames[aid] ?: aid.take(12))
                .put("kind", kind)
                .put("bytes", sz)
                .put("source", src)
                .put("trashOnly", aid !in live)
                .put("cards", JSONArray().apply {
                    refs.forEach { (cid, ct) -> put(JSONObject().put("id", cid).put("title", ct)) }
                })
        }.sortedByDescending { it.optLong("bytes", 0L) }
        val itemsArr = JSONArray().apply { itemsList.forEach { put(it) } }
        return assets.usage(all, live).put("pending", pending)
            .put("independent", independent)
            .put("items", itemsArr).toString()
    }

    private fun handleTrash(action: String, id: String, value: String): String {
        check(id == libraries.activeEntry().id) { "资料库已切换，请重试。" }
        val info = ScaleStore.info(db)
        val relational = info.optBoolean("streaming") || info.optLong("cardCount") >= 1000
        val raw = if (relational) checkNotNull(ScaleStore.exportDb(db)) else db.loadSnapshot()
        val binding = db.getKv("desktop_restore")
        return if (action == "trashList" && binding != null) BoundTrash.list(JSONObject(binding)).toString()
        else if (action == "trashList" && !db.isIndependent())
            JSONObject().put("bound", true).put("items", JSONArray()).toString()
        else if (action == "trashList") OfflineTrash.list(raw)
            .put("days", OfflineCleanup.retention(JSONObject(raw))).toString()
        else {
            check(db.getKv("desktop_restore") == null && !db.loadSyncConfig().optBoolean("enabled")) {
                "请在未连接同步的独立库中操作回收站。"
            }
            val next = if (action == "trashMove") {
                val request = JSONObject(value)
                if (request.has("ids")) OfflineRemoval.moveCards(raw, request.getJSONArray("ids"), System.currentTimeMillis())
                else OfflineRemoval.move(
                    raw, request.getString("id"), request.getBoolean("single"),
                    request.getBoolean("folder"), System.currentTimeMillis()
                )
            } else OfflineTrash.restore(raw, value, assets::verified)
            if (relational) ScaleSnapshotWrite.commit(db, raw, next, "save", "") else db.saveSnapshot(next)
            publish()
            "{}"
        }
    }

    fun createLibrary(name: String): String = page.access {
        try {
            check(page.alone()) { "请先关闭其他资料库窗口。" }
            val entry = libraries.create(name)
            onSwitchDb(entry)
            libraries.listJson().put("name", entry.name).toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "新建资料库失败。").toString()
        }
    }

    fun switchLibrary(id: String): String = page.access {
        try {
            check(page.alone()) { "请先关闭其他资料库窗口。" }
            val entry = libraries.switchTo(id)
            onSwitchDb(entry)
            libraries.listJson().put("name", entry.name).toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "切换资料库失败。").toString()
        }
    }

    fun renameLibrary(id: String, name: String): String = page.access {
        try {
            val entry = libraries.rename(id, name)
            libraries.listJson().put("name", entry.name).toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "重命名资料库失败。").toString()
        }
    }

    fun deleteLibrary(id: String): String = page.access {
        try {
            check(page.alone()) { "请先关闭其他资料库窗口。" }
            val next = libraries.delete(id)
            libraries.listJson().put("name", next.name).toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "删除资料库失败。").toString()
        }
    }
}
