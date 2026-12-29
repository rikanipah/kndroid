package com.incremental.reading

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.json.JSONArray
import org.json.JSONObject

/** 仅供 JVM 适配器在随机临时目录测试。每步在独立进程执行。 */
fun main(args: Array<String>) {
    val db = syntheticDb(File(args[0]))
    val root = File(args[0])
    val recovery = MobileRecovery(db, root)
    val archive = root.resolve("pre-restore")
    val first = root.resolve("first.txt")
    val second = root.resolve("second.txt")
    val original = ByteArray(710000) { (it % 251).toByte() }
    val download = "缓存内容".toByteArray()
    fun id(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    val saved = root.resolve("originals").resolve(id(original))
    val cache = root.resolve("attachments").resolve(id(download))
    fun snapshot(key: String): String {
        val card = JSONObject().put("id", "topic").put("content", key + "\n中文😀".repeat(230000))
            .put("answer", if (key == "A") "![[asset:${saved.name}]] ![[asset:${cache.name}]]" else "")
        return JSONObject().put("cards", JSONArray().put(card)).put("settings", JSONObject().put("value", key))
            .put("readingLogs", JSONArray().put(JSONObject().put("eventId", key))).toString()
    }
    fun seed(key: String) {
        check(db.getKv("missing-key") == null)
        db.saveSnapshot(snapshot(key))
        db.setKv("content_heads", JSONObject().put("topic", key).toString())
        db.setKv("readingFact:" + key, key)
        db.setKv("seen:" + key, "1")
        db.queueOp(JSONObject().put("id", key).put("kind", "fsrs").put("rating", 3)
            .put("nodeId", "topic").put("reviewedAt", 1734567890123L).toString())
        db.recordReviewOp(JSONObject().put("id", "undo" + key).put("kind", "fsrs").put("undoneAt", 1734567890124L))
    }
    fun verify(key: String) {
        check(db.loadSnapshot() == snapshot(key))
        check(db.getKv("content_heads") == JSONObject().put("topic", key).toString())
        check(db.getKv("readingFact:" + key) == key && db.getKv("seen:" + key) == "1")
        check(db.pendingOps().single().first == key)
        db.readableDatabase.rawQuery("SELECT event_id,reviewed_at,undone_at FROM review_log ORDER BY rowid", null).use {
            check(it.moveToNext() && it.getString(0) == key && it.getString(1) == "1734567890123" && it.isNull(2))
            check(it.moveToNext() && it.getString(0) == "undo" + key && it.getString(2) == "1734567890124")
            check(!it.moveToNext())
        }
        check(db.loadSyncConfig().getString("passphrase") == "secret-B")
    }
    fun reject(action: () -> Unit) {
        check(runCatching { action() }.isFailure)
        verify("B")
        check(db.getKv("local_recovery_hold") == null)
    }
    when (args[1]) {
        "seed" -> {
            seed("A")
            db.saveSyncConfig(db.loadSyncConfig().put("enabled", true).put("passphrase", "secret-A"))
            check(runCatching { recovery.capture { true } }.isFailure)
            saved.parentFile!!.mkdirs()
            cache.parentFile!!.mkdirs()
            saved.writeBytes(original)
            cache.writeBytes(download)
            val name = recovery.capture { true }
            first.writeText(name)
            val assets = PrivateAssets(root)
            var calls = 0
            fun clean(during: () -> Unit = {}) {
                db.cleanDownloadedAssets(assets, listOf({ ids ->
                    calls++
                    check(ids == listOf(cache.name))
                    during()
                    ids.toSet()
                }))
            }
            clean()
            check(calls == 0 && cache.readBytes().contentEquals(download))
            ZipFile(archive.resolve(name)).use { zip ->
                val raw = zip.getInputStream(zip.getEntry("mobile-v2/kv_store.jsonl")).bufferedReader().readText()
                check("sync_config" !in raw && "secret-A" !in raw)
            }
            db.writableDatabase.execSQL("DELETE FROM sync_pending")
            db.writableDatabase.execSQL("DELETE FROM review_log")
            db.writableDatabase.execSQL("DELETE FROM kv_store WHERE key <> 'sync_config'")
            seed("B")
            db.saveSyncConfig(db.loadSyncConfig().put("passphrase", "secret-B"))
            // 对端核查期间新增待发引用，提交前必须重查。解除后仅删除可回填副本。
            val proof = archive.resolve(name).readBytes()
            clean {
                db.queueOp(JSONObject().put("id", "late").put("kind", "reading")
                    .put("details", JSONObject().put("answer", "![[asset:${cache.name}]]").toString()).toString())
            }
            check(calls == 1 && cache.readBytes().contentEquals(download))
            check(db.pendingOps().any { it.first == "late" })
            clean()
            check(calls == 1 && cache.isFile)
            db.writableDatabase.execSQL("DELETE FROM sync_pending WHERE event_id='late'")
            clean()
            check(calls == 2 && !cache.exists() && saved.readBytes().contentEquals(original))
            check(archive.resolve(name).readBytes().contentEquals(proof))
            System.err.println("PASS late pending reference, cache cleanup and intact backup")
            verify("B")
            val draft = root.resolve("attachment-drafts")
            draft.mkdir()
            val pending = draft.resolve("file-1.part")
            pending.writeText("未保存")
            reject { recovery.recover(name) { true } }
            check(pending.readText() == "未保存" && pending.delete())
            reject { recovery.recover(name) { false } }
            val file = archive.resolve(name)
            val pristine = file.readBytes()
            file.writeBytes(pristine.copyOf(pristine.size - 5))
            reject { recovery.recover(name) { true } }
            file.writeBytes(pristine)
            saved.writeText("坏原件")
            reject { recovery.recover(name) { true } }
            check(saved.readText() == "坏原件")
            saved.writeBytes(original)
            check(archive.list()!!.size == 1)
            var count = 0
            reject { recovery.recover(name) { ++count < 4 } }
            check(count == 4)
            check(cache.isFile && cache.delete())
        }
        "crash" -> {
            verify("B")
            var count = 0
            recovery.recover(first.readText()) {
                if (++count == 4) interruptSynthetic(db)
                true
            }
            error("未触发预期中断")
        }
        "restore" -> {
            verify("B")
            check(db.getKv("local_recovery_hold") == null)
            second.writeText(recovery.recover(first.readText()) { true })
            verify("A")
            check(saved.readBytes().contentEquals(original) && cache.readBytes().contentEquals(download))
            check(db.getKv("readingFact:B") == null)
            check(db.getKv("local_recovery_hold") == second.readText())
        }
        "reverse" -> {
            verify("A")
            val cfg = db.loadSyncConfig()
            check(!cfg.getBoolean("enabled") && !cfg.getBoolean("connected"))
            cfg.put("enabled", true)
            check(db.runMobileSync(cfg, "test", false, PrivateAssets(root), null, {})?.contains("未发送") == true)
            recovery.recover(second.readText()) { true }
            verify("B")
            check(db.getKv("readingFact:A") == null)
        }
        "reopen" -> {
            verify("B")
            check(archive.list()!!.size == 5)
            for (name in archive.list()!!) RecoveryStore(root).open(name) {}
        }
        else -> error("未知步骤")
    }
    System.err.println("PASS " + args[1])
}

/** 在合成库最后写快照时模拟写入失败。此时内容版本和体系凭据均已进入事务。 */
internal fun checkSystemRollback(db: Db, assets: PrivateAssets, folderChange: Boolean = false) {
    val snapshot = db.loadSnapshot()
    val heads = db.getKv("content_heads")
    val binding = db.getKv("desktop_restore")
    val sql = db.writableDatabase
    val marker = if (folderChange) "重连新文" else "戊正文"
    check(marker !in snapshot)
    sql.execSQL("""CREATE TEMP TRIGGER stop_system_write BEFORE INSERT ON kv_store
        WHEN NEW.key='library_snapshot' AND NEW.value LIKE '%$marker%'
        BEGIN SELECT RAISE(IGNORE); END""")
    try {
        val issue = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
        check(issue?.contains("Check failed") == true) { issue.toString() }
        check(db.loadSnapshot() == snapshot && db.getKv("content_heads") == heads)
        check(db.getKv("desktop_restore") == binding && db.pendingOps().isEmpty())
    } finally {
        sql.execSQL("DROP TRIGGER stop_system_write")
    }
    val change = if (folderChange) "folder change" else "new material"
    System.err.println("PASS rollback of $change, content heads and system proof")
}

internal fun verifySystemHistory(snapshot: JSONObject, stored: JSONObject, mode: String, renamed: Boolean) {
    val addOnly = mode == "体系新增提取卡默认"
    val addNested = mode == "体系新增提取卡嵌套"
    val removal = mode in setOf("体系目录删除", "体系已删再恢复", "体系目录删除后撤销")
    val deleted = if (renamed) mode == "体系目录删除" else mode == "体系已删再恢复"
    val plain = mode == "体系默认归属"
    val items = snapshot.getJSONArray("cards")
    val rows = (1 until items.length()).map { items.getJSONObject(it) }
    val extra = if (!renamed) 0 else if (addOnly) 1 else if (addNested) 2 else 0
    check(rows.size == 4 + extra && rows.take(4).map { it.get("title") } == listOf("甲", "乙", "丙", "丁"))
    if (extra > 0) {
        val e = rows.single { it.get("title") == "戊" }
        check(e.get("content") == "戊正文" && e.getBoolean("readingEnabled"))
        if (addOnly) check(e.get("systemFolderId") == SystemTree.standard && e.isNull("systemParentId") &&
            e.getLong("systemPosition") == e.getLong("position"))
        else {
            val f = rows.single { it.get("title") == "己" }
            check(e.get("systemParentId") == rows[1].get("id") && f.get("systemParentId") == e.get("id"))
            check(listOf(e,f).all { it.get("systemFolderId") == rows[1].get("systemFolderId") })
        }
    }
    check(rows.all { it.isNull("parentId") && it.get("folderId") == items.getJSONObject(0).get("folderId") })
    val (a,b,c,d) = rows
    val count = if (removal) (if (deleted) 1 else 3) else (if (plain) 1 else 3) + (if (renamed && !addOnly) 1 else 0)
    check(snapshot.getJSONArray("systemFolders").length() == count)
    if (removal) {
        val folders = stored.getJSONObject("systemTree").getJSONObject("system_folder")
        check(folders.length() == 3)
        check(folders.keys().asSequence().count { folders.getJSONObject(it as String).optBoolean("deleted") } == if (deleted) 2 else 0)
        if (!deleted) check(rows.all { it.get("systemFolderId") != SystemTree.standard })
    }
    if (deleted || plain && !renamed) check(rows.all { it.get("systemFolderId") == SystemTree.standard && it.isNull("systemParentId") })
    else {
        check(a.isNull("systemParentId") && c.get("systemParentId") == a.get("id") && d.get("systemParentId") == b.get("id"))
        check(c.get("systemFolderId") == a.get("systemFolderId") && d.get("systemFolderId") == b.get("systemFolderId"))
        if (!removal && !plain && renamed && !addOnly) check(b.isNull("systemParentId") && b.get("systemFolderId") != a.get("systemFolderId"))
        else check(b.get("systemParentId") == a.get("id") && c.getInt("systemPosition") < b.getInt("systemPosition"))
    }
    SystemTree.checkLocal(snapshot, stored)
}

internal fun verifyTodoHistory(snapshot: JSONObject, stored: JSONObject, mode: String, renamed: Boolean) {
    val cards = snapshot.getJSONArray("cards")
    val rows = (0 until cards.length()).map { cards.getJSONObject(it) }
    val chain = listOf("合成") + (if (mode == "待办父子换入") listOf("甲","乙","丙") else emptyList()) +
        (if (renamed) listOf("丁","戊") else emptyList())
    val byName = rows.associateBy { it.getString("title") }
    check(rows.size == chain.size && byName.keys == chain.toSet())
    val folder = byName.getValue("合成").getString("folderId")
    for ((i,title) in chain.withIndex()) {
        val card = byName.getValue(title)
        check(card.get("folderId") == folder && card.getBoolean("readingEnabled"))
        if (i == 0) check(card.isNull("parentId"))
        else check(card.get("parentId") == byName.getValue(chain[i-1]).get("id") && card.get("content") == title + "正文")
        if (title == "丙") check(card.get("systemParentId") == byName.getValue("甲").get("id"))
        else check(card.isNull("systemParentId"))
    }
    SystemTree.checkLocal(snapshot, stored)
}

internal fun verifyExcerpt(snapshot: JSONObject, mode: String, reconnected: Boolean) {
    val cards = snapshot.getJSONArray("cards")
    val rows = (0 until cards.length()).map { cards.getJSONObject(it) }.associateBy { it.getString("title") }
    val original = rows.getValue("原文")
    val answer = mode == "来源单选答案"
    val section = when (mode) {
        "来源单选答案" -> "answer"
        "来源单选问题" -> "question"
        else -> null
    }
    val parent = if (answer) rows.getValue("合成") else original
    val text = original.getString(if (answer) "answer" else "content")
    val titles = mutableListOf<String>()
    if (mode != "来源单选新增") titles.add("摘录")
    if (reconnected) titles.add("摘录主题")
    check(cards.length() == titles.size + 2)
    for (title in titles) {
        val card = rows.getValue(title)
        check(card.get("sourceId") == original.get("id") && card.get("parentId") == parent.get("id"))
        val anchor = card.getJSONObject("anchor")
        check(card.get("content") == "短句/😀" && anchor.get("quote") == card.get("content"))
        val multi = (mode == "来源单选多段" || (mode == "来源单选改原文" && reconnected)) && title == "摘录"
        val expectedStart = if (multi) text.indexOf("短X句/😀") else text.lastIndexOf("短句/😀")
        check(anchor.getInt("start") == expectedStart) { "start=" + anchor.getInt("start") + " expected=" + expectedStart + " ranges=" + anchor.getJSONArray("ranges") }
        check(anchor.opt("section") == section)
        check(anchor.get("highlight") == if (title == "摘录") "extract" else "topic")
        check(anchor.getJSONArray("ranges").length() == if (multi) 2 else 1)
        val parsed = SourceAnchor.parse(card.get("kind"), card.get("sourceId"), anchor)!!
        check(parsed.matches(text, RelationAnchor.documentStamp(text)))
    }
}
