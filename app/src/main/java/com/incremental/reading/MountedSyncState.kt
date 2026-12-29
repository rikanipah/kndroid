package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 挂载库同步状态与事件日志：按资料库编号保存在应用私有目录的独立文件。
 * 不写库内设置、不触碰旧同步表与 SharedPreferences，失败时保留原文件。
 */
internal class MountedSyncState(private val file: File) {
    private val lock = Any()

    private fun blank(): JSONObject = JSONObject()
        .put("lastOk", 0L)
        .put("lastOkPeer", "")
        .put("pulled", 0)
        .put("pushed", 0)
        .put("connected", false)
        .put("failures", 0)
        .put("error", "")
        .put("restoreBlocked", false)
        .put("group", "")
        .put("logs", JSONArray())

    private fun load(): JSONObject {
        if (!file.isFile) return JSONObject().put("schema", 1).put("libraries", JSONObject())
        val parsed = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrElse { return JSONObject().put("schema", 1).put("libraries", JSONObject()) }
        if (parsed.optInt("schema", 0) != 1 || parsed.optJSONObject("libraries") == null) {
            return JSONObject().put("schema", 1).put("libraries", JSONObject())
        }
        return parsed
    }

    private fun save(root: JSONObject) {
        val parent = file.parentFile ?: return
        check(parent.isDirectory || parent.mkdirs()) { "无法保存挂载库同步状态。" }
        val tmp = File.createTempFile("mounted-sync-", ".tmp", parent)
        try {
            tmp.writeText(root.toString(), Charsets.UTF_8)
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun entry(root: JSONObject, libraryId: String): JSONObject {
        val libraries = root.optJSONObject("libraries") ?: JSONObject().also { root.put("libraries", it) }
        val existing = libraries.optJSONObject(libraryId)
        if (existing == null) {
            val fresh = blank()
            libraries.put(libraryId, fresh)
            return fresh
        }
        val defaults = blank()
        for (key in defaults.keys()) {
            if (!existing.has(key) || existing.isNull(key)) existing.put(key, defaults.get(key))
        }
        return existing
    }

    fun read(libraryId: String): JSONObject = synchronized(lock) {
        val root = load()
        val entry = entry(root, libraryId)
        JSONObject(entry.toString())
    }

    fun update(libraryId: String, action: (JSONObject) -> Unit): JSONObject = synchronized(lock) {
        val root = load()
        val entry = entry(root, libraryId)
        action(entry)
        save(root)
        JSONObject(entry.toString())
    }

    /** 记录一次同步结果；日志最多保留最近 100 条，按时间倒序。counts 可选，用于保留内容与阅读点结构化计数。 */
    fun record(
        libraryId: String,
        peer: String,
        error: String?,
        changed: Boolean,
        message: String,
        pulled: Int,
        pushed: Int,
        elapsedMs: Long,
        at: Long,
        counts: JSONObject? = null,
    ): JSONObject = update(libraryId) { entry ->
        val logs = entry.optJSONArray("logs") ?: JSONArray().also { entry.put("logs", it) }
        val log = JSONObject()
            .put("at", at)
            .put("peer", peer)
            .put("ok", error == null)
            .put("changed", changed)
            .put("pulled", pulled)
            .put("pushed", pushed)
            .put("ms", elapsedMs)
            .put("message", (error ?: message).take(500))
        if (counts != null) log.put("counts", JSONObject(counts.toString()))
        val next = JSONArray().put(log)
        for (i in 0 until minOf(99, logs.length())) next.put(logs.get(i))
        entry.put("logs", next)
    }
}
