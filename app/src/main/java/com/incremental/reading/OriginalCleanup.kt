package com.incremental.reading

import org.json.JSONObject

/** 本机回收意图与快照同事务提交，绝不从备份导入。文件身份发生变化时旧意图即作废。 */
internal const val RETIRE_PREFIX = "assetCleanup:"
private val assetKey = Regex("[a-f0-9]{64}")

private val stampPattern = Regex("-?[0-9]+(:-?[0-9]+){6}")

internal fun validRetirement(key: String, value: String) =
    key.startsWith(RETIRE_PREFIX) && assetKey.matches(key.removePrefix(RETIRE_PREFIX)) && stampPattern.matches(value)

internal fun Db.captureOriginals(assets: PrivateAssets, ids: Set<String>) {
    for (id in ids) {
        require(assetKey.matches(id))
        val stamp = assets.originalStamp(id) ?: continue
        check(stampPattern.matches(stamp))
        setKv(RETIRE_PREFIX + id, stamp)
    }
}

// 只在 LibraryPage.access 内调用。登记不全、恢复未完成或写入受阻时保留待办，下一次开库或清理再核对。
// 游标越过本批保留的任务，避免损坏文件阻塞后续任务。每批重新核对引用。
internal fun Db.retryOriginals(assets: PrivateAssets, after: String = ""): String? {
    try {
        val jobs = linkedMapOf<String, String>()
        readableDatabase.rawQuery("SELECT key,value FROM kv_store WHERE key GLOB '${RETIRE_PREFIX}*' AND key>? " +
            "ORDER BY key LIMIT 128", arrayOf(after)).use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getString(0).removePrefix(RETIRE_PREFIX)
                check(validRetirement(rows.getString(0), rows.getString(1)))
                jobs[id] = rows.getString(1)
            }
        }
        if (jobs.isEmpty()) return null
        if (getKv("desktop_restore") != null || getKv("content_heads") != null ||
            getKv("sync_config")?.let { GlobalSyncIdentity.overlay(JSONObject(it)).optBoolean("enabled") } == true) return null
        val protected = readableDatabase.localAssetIds() + assets.otherReferences()
        for ((id, stamp) in jobs) {
            if (id !in protected) {
                try {
                    if (stamp == assets.originalStamp(id) && !assets.retireOriginal(id, protected)) continue
                } catch (_: Exception) {
                    continue
                }
            }
            writableDatabase.delete("kv_store", "key=? AND value=?", arrayOf(RETIRE_PREFIX + id, stamp))
        }
        return if (jobs.size == 128) RETIRE_PREFIX + jobs.keys.last() else null
    } catch (_: Exception) {
        // 卡片事务已经提交，文件错误不应触发重复删除。
        return null
    }
}

// 合并仍在进行，不能调用要求传输空闲的 otherReferences。先收齐全部保护信息再回滚。
internal fun PrivateAssets.rollbackMergeOriginals(
    installed: Set<String>, recovery: RecoveryStore,
    drafts: () -> Set<String>, libraryReferences: () -> Set<String>
) {
    if (installed.isEmpty()) return
    runCatching {
        val protected = libraryReferences() + drafts()
        recovery.checkDrafts()
        for (id in installed) if (id !in protected) retireOriginal(id, protected)
    }
}
