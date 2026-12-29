package com.incremental.reading

import java.io.File
import org.json.JSONObject

/** 进程内同步与换库互斥，数据库写事务保护所有业务表。调用方还须核对编辑窗口和共享状态。 */
internal object LibraryAccess

internal class MobileRecovery(private val db: Db, privateRoot: File) {
    private val store = RecoveryStore(privateRoot)

    private fun guarded(ready: () -> Boolean) {
        check(ready()) { "请先保存编辑并核对恢复状态。" }
        store.checkDrafts()
    }

    private fun <T> transaction(ready: () -> Boolean, action: () -> T): T {
        val sql = db.writableDatabase
        sql.beginTransaction()
        try {
            guarded(ready)
            val result = action()
            guarded(ready)
            sql.setTransactionSuccessful()
            return result
        } finally {
            sql.endTransaction()
        }
    }

    fun capture(ready: () -> Boolean): String = synchronized(LibraryAccess) {
        transaction(ready) { store.save(db.writableDatabase) }
    }

    internal fun replace(plan: DesktopImport, zip: java.util.zip.ZipFile, binding: JSONObject,
        confirm: () -> Unit, ready: () -> Boolean, onProgress: RecoveryProgress = { _, _, _ -> },
        invalidatePage: Boolean = true): String = synchronized(LibraryAccess) {
        transaction(ready) {
            val sql = db.writableDatabase
            val backup = store.save(sql, onProgress)
            store.fill(zip, plan.files, onProgress)
            onProgress("写入资料库并切换", 0L, 0L)
            confirm()
            guarded(ready)
            sql.execSQL("DELETE FROM kv_store WHERE ${RecoveryRows.replaceable}")
            sql.execSQL("DELETE FROM sync_pending")
            sql.execSQL("DELETE FROM review_log")
            db.saveSnapshot(plan.snapshot.toString())
            db.setKv("content_heads", plan.heads.toString())
            for ((id, receipt) in plan.receipts) db.setKv("readingFact:" + id, receipt)
            for (id in plan.scheduleIds) db.setKv("seen:" + id, "1")
            for (grade in plan.reviews.grades.values) check(db.recordReviewOp(grade))
            check(db.knownOpIds() == plan.receipts.keys + plan.scheduleIds + plan.reviews.grades.keys &&
                db.pendingOps().isEmpty())
            if (plan.trash.rows.length() > 0) binding.put("trash", plan.trash.rows)
            binding.put("deckEvents", org.json.JSONArray(plan.deckHistory.events.toList()))
                .put("retiredMemory", plan.retiredMemory)
                .put("prerequisiteHeads", plan.deckHistory.prerequisiteHeads)
                .put("relationHeads", plan.deckHistory.relationHeads)
                .put("systemTree", plan.deckHistory.systemProof)
                .put("deckTitles", plan.deckHistory.latestTitles)
                .put("studyProfiles", plan.studyProfiles)
                .put("deckProfiles", plan.deckProfiles)
                .put("deckMemberships", plan.deckHistory.memberships)
            db.setKv("desktop_restore", binding.put("backup", backup).toString())
            val cfg = db.loadSyncConfig()
            cfg.remove("restoreBlockedAddress")
            cfg.put("connected", false)
            if (invalidatePage) {
                cfg.put("enabled", false)
                GlobalSyncIdentity.pauseSession()
            }
            db.saveSyncConfig(cfg)
            backup
        }.also { if (invalidatePage) LibraryPage.replaced() }
    }

    /** 仅用于回退本机预备快照。返回换入前的备份编号，允许反向恢复。 */
    fun recover(name: String, ready: () -> Boolean, onProgress: RecoveryProgress = { _, _, _ -> }): String = synchronized(LibraryAccess) {
        guarded(ready)
        store.open(name, onProgress) { zip ->
            transaction(ready) {
                val sql = db.writableDatabase
                val previous = store.save(sql, onProgress)
                guarded(ready)
                store.fill(zip, onProgress = onProgress)
                onProgress("恢复资料库数据", 0L, 0L)
                RecoveryRows.read(zip, sql)
                ScaleStore.invalidateProbeCache(sql.path)
                check(db.pendingOps().all { (id, op) -> id == op.get("id") })
                JSONObject(checkNotNull(db.getKv("library_snapshot"))).getJSONArray("cards")
                val config = db.loadSyncConfig()
                config.put("enabled", false).put("connected", false)
                db.saveSyncConfig(config)
                // 本机回退没有桌面确认的代次，重新打开同步开关也不能发送旧待发记录。
                db.setKv("local_recovery_hold", previous)
                previous
            }
        }.also { LibraryPage.replaced() }
    }
}
