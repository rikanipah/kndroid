package com.incremental.reading

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 安卓端 Rust Schema 48 存储薄宿主：
 * 为每个资料库在 `filesDir/kn-v48/<libraryId>/` 维护与桌面端 100% 同构的
 * `library.sqlite + history.sqlite + fts.sqlite`（内置现代 SQLite + FTS5 trigram），
 * 仅预演旧快照，未接管 ScaleStore 主库或同步写入。
 */
internal class RustStorageHost(private val context: Context) {
    private data class Preview(val handle: Long, val status: String)
    private val handles = ConcurrentHashMap<String, Preview>()
    private val lock = Any()

    private fun libraryDir(libraryId: String): File {
        val safe = libraryId.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "default" }
        return File(File(context.filesDir, "kn-v48"), safe)
    }

    private fun invokeRaw(op: String, handle: Long? = null, args: JSONObject = JSONObject()): JSONObject {
        val req = JSONObject().put("op", op).put("args", args)
        if (handle != null) req.put("handle", handle)
        return checked(CoreNative.storageCallJson(req.toString()))
    }

    private fun checked(responseJson: String): JSONObject {
        val parsed = JSONObject(responseJson)
        if (!parsed.optBoolean("ok", false)) {
            val err = parsed.optJSONObject("error")
            throw IllegalStateException(err?.optString("message", "Rust 存储调用失败") ?: "Rust 存储调用失败")
        }
        return parsed
    }

    /** 仅处理独立接收目录中的 PC 三库副本，绝不从 ScaleStore 重新初始化。 */
    fun <T> withPcTransfer(dir: File, action: (Long) -> T): T = synchronized(lock) {
        val handle = invokeRaw("openPcTransfer", args = JSONObject().put("dataDir", dir.absolutePath))
            .getJSONObject("data").getLong("handle")
        try {
            action(handle)
        } finally {
            invokeRaw("close", handle)
        }
    }

    /** 打开（或复用）指定资料库的 Schema 48 Rust 句柄，预演通过后才缓存。 */
    fun ensureHandle(libraryId: String, legacyDb: Db): Long = synchronized(lock) {
        handles[libraryId]?.let { return it.handle }
        val dir = libraryDir(libraryId)
        dir.mkdirs()
        val opened = invokeRaw(
            "open",
            args = JSONObject().put("dataDir", dir.absolutePath).put("initIfEmpty", true),
        ).getJSONObject("data")
        val handle = opened.getLong("handle")
        try {
            // 旧库关闭 WAL。持有 RESERVED 锁，允许 Rust 只读连接，阻止并发写入。
            val sql = legacyDb.writableDatabase
            check(!sql.inTransaction()) { "旧库事务进行中，请稍后重试" }
            sql.beginTransactionNonExclusive()
            val status = try {
                checked(CoreNative.previewAndroidSnapshot(handle, checkNotNull(sql.path))).getString("data")
            } finally {
                sql.endTransaction()
            }
            if (status != "cached") {
                val inv = invokeRaw("assertInvariants", handle).getJSONObject("data")
                check(inv.optBoolean("ok", false)) { "Rust Schema 48 预演校验失败：${inv.optJSONArray("violations")}" }
            }
            handles[libraryId] = Preview(handle, status)
            handle
        } catch (failure: Throwable) {
            runCatching { invokeRaw("close", handle) }
            throw failure
        }
    }

    /** 面向当前活跃资料库的通用 Rust Schema 48 操作转发（JSON 封包）。 */
    fun callActive(libraryId: String, legacyDb: Db, op: String, argsJson: String): String {
        val handle = ensureHandle(libraryId, legacyDb)
        val parsedArgs = if (argsJson.isBlank()) JSONObject() else JSONObject(argsJson)
        val req = JSONObject().put("op", op).put("handle", handle).put("args", parsedArgs)
        return CoreNative.storageCallJson(req.toString())
    }

    fun infoJson(libraryId: String, legacyDb: Db): String {
        val handle = ensureHandle(libraryId, legacyDb)
        val data = invokeRaw("info", handle).getJSONObject("data")
        return data
            .put("engine", "kn-storage-v48")
            .put("snapshotPreview", handles[libraryId]?.status)
            .put("dataDir", libraryDir(libraryId).absolutePath)
            .toString()
    }

    fun assertInvariantsJson(libraryId: String, legacyDb: Db): String {
        val handle = ensureHandle(libraryId, legacyDb)
        return invokeRaw("assertInvariants", handle).getJSONObject("data").toString()
    }

    fun auditPlansJson(libraryId: String, legacyDb: Db): String {
        val handle = ensureHandle(libraryId, legacyDb)
        val plans = invokeRaw("auditPlans", handle).getJSONArray("data")
        var allIndexed = true
        for (i in 0 until plans.length()) {
            if (!plans.getJSONObject(i).optBoolean("usesIndex", false)) {
                allIndexed = false
                break
            }
        }
        return JSONObject()
            .put("ok", allIndexed)
            .put("engine", "kn-storage-v48")
            .put("plans", plans)
            .toString()
    }

    fun closeLibrary(libraryId: String) {
        synchronized(lock) {
            val handle = handles.remove(libraryId)?.handle ?: return
            runCatching { invokeRaw("close", handle) }
        }
    }

    fun closeAll() {
        synchronized(lock) {
            for ((_, preview) in handles) {
                runCatching { invokeRaw("close", preview.handle) }
            }
            handles.clear()
        }
    }
}
