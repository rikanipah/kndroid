package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 按 sharedId 持久化的轻量强制同步历史（每库一个 JSON 数组文件）。
 * 仅记录真实发生的事实（发起时间、发起设备、方向、结果与真实备份名），不推测对端完成状态。
 * 所有读写失败均静默降级，不影响强制同步主流程。
 */
internal object ForceHistory {
    private const val MAX_ENTRIES = 200
    private const val DIR_NAME = "force-history"
    private val DECISION_ID = Regex("^[A-Za-z0-9_-]{1,120}$")

    private fun dir(root: File): File = File(root, DIR_NAME)
    private fun fileFor(root: File, sharedId: String): File {
        val safe = sharedId.trim().replace(Regex("[^A-Za-z0-9_-]"), "_").take(120)
        val name = if (safe.isNotEmpty()) safe else "shared"
        return File(dir(root), "$name.json")
    }

    private fun sanitize(raw: JSONObject): JSONObject? {
        val at = raw.optLong("at", 0L)
        val device = raw.optString("device", "").trim()
        val direction = raw.optString("direction", "").trim()
        val result = raw.optString("result", "").trim()
        if (at <= 0L || device.isEmpty() || direction.isEmpty() || result.isEmpty()) return null
        val entry = JSONObject()
            .put("at", at)
            .put("device", device)
            .put("direction", direction)
            .put("result", result)
        val backup = raw.optString("backup", "").trim()
        if (backup.isNotEmpty()) entry.put("backup", backup)
        val decisionId = raw.optString("decisionId", "")
        if (DECISION_ID.matches(decisionId)) entry.put("decisionId", decisionId)
        return entry
    }

    /** 读取某库全部历史（按时间倒序，最新在前）。失败返回空数组。 */
    fun read(root: File, sharedId: String): JSONArray {
        val out = JSONArray()
        return runCatching {
            synchronized(ForceHistory) {
                val f = fileFor(root, sharedId)
                if (f.isFile) {
                    val arr = JSONArray(f.readText())
                    val rows = mutableListOf<JSONObject>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        sanitize(obj)?.let { rows.add(it) }
                    }
                    rows.sortByDescending { it.optLong("at", 0L) }
                    for (row in rows) out.put(row)
                }
                out
            }
            out
        }.getOrDefault(out)
    }

    /**
     * 追加一条历史记录。参数：
     * - root：应用数据根目录（与 force-offers 同级）
     * - sharedId：资料库共享标识
     * - at：真实发生时间（毫秒）
     * - device：发起/记录设备名称
     * - direction：方向中文文案，含「源 → 目标」
     * - result：中文结果文案（只陈述已发生事实）
     * - backup：真实备份文件名，没有则 null
     * - decisionId：裁决标识（仅接受 ^[A-Za-z0-9_-]{1,120}$），相同标识更新已有条目而不追加
     * 任何失败都被吞掉，不影响主流程。
     */
    fun record(
        root: File,
        sharedId: String,
        at: Long,
        device: String,
        direction: String,
        result: String,
        backup: String? = null,
        decisionId: String? = null,
    ) {
        runCatching {
            if (sharedId.isBlank() || at <= 0L) return@runCatching
            val entry = sanitize(
                JSONObject()
                    .put("at", at)
                    .put("device", device)
                    .put("direction", direction)
                    .put("result", result)
                    .apply {
                        if (!backup.isNullOrBlank()) put("backup", backup)
                        if (!decisionId.isNullOrEmpty()) put("decisionId", decisionId)
                    },
            ) ?: return@runCatching
            synchronized(ForceHistory) {
                val d = dir(root).apply { mkdirs() }
                val f = fileFor(root, sharedId)
                val rows = mutableListOf<JSONObject>()
                if (f.isFile) {
                    runCatching {
                        val arr = JSONArray(f.readText())
                        for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.let { sanitize(it) }?.let { rows.add(it) }
                        }
                    }
                }
                val id = entry.optString("decisionId", "")
                if (id.isNotEmpty()) {
                    val index = rows.indexOfFirst { it.optString("decisionId", "") == id }
                    if (index >= 0) rows[index] = entry else rows.add(entry)
                } else {
                    val duplicate = rows.any {
                        it.optLong("at", 0L) == entry.optLong("at", 0L) &&
                            it.optString("device") == entry.optString("device") &&
                            it.optString("direction") == entry.optString("direction") &&
                            it.optString("result") == entry.optString("result") &&
                            it.optString("backup") == entry.optString("backup")
                    }
                    if (duplicate) return@synchronized
                    rows.add(entry)
                }
                val kept = rows.sortedBy { it.optLong("at", 0L) }.takeLast(MAX_ENTRIES)
                val out = JSONArray()
                for (row in kept) out.put(row)
                val tmp = File.createTempFile("history-", ".tmp", d)
                try {
                    tmp.writeText(out.toString())
                    Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    tmp.delete()
                }
            }
        }
    }
}
