package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 安卓端全局设备身份与已配对设备表（对齐 PC 端 state/sync-device-id + sync-devices.json）：
 * - 一台设备仅保留 1 个全局 deviceId、1 套本机设备名/口令/监听端口与 1 张全局已配对设备表；
 * - 单库仅保存 librarySyncEnabled / libraryPaused / connected / lastOk / pulled / pushed / restoreBlockedAddress；
 * - sessionEnabled 仅驻留内存，冷启动、切库与回溯后默认关闭（等待用户主动点击「恢复同步」）。
 */
internal object GlobalSyncIdentity {
    private val lock = Any()
    private val sessionEnabled = AtomicBoolean(false)
    @Volatile private var rootDir: File? = null
    @Volatile private var cached: JSONObject? = null

    fun init(noBackupFilesDir: File) {
        synchronized(lock) {
            rootDir = noBackupFilesDir
            cached = null
            sessionEnabled.set(false)
        }
    }

    fun pauseSession() {
        sessionEnabled.set(false)
    }

    private fun storeFile(): File? = rootDir?.let { File(it, "sync-global.json") }

    private fun isUuid(value: String): Boolean =
        runCatching { UUID.fromString(value).toString().equals(value, ignoreCase = true) }.getOrDefault(false)

    private fun loadOrMigrateLocked(seedCfg: JSONObject?): JSONObject {
        cached?.let { return JSONObject(it.toString()) }
        val file = storeFile()
        if (file != null && file.isFile) {
            val parsed = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
            if (parsed != null && isUuid(parsed.optString("deviceId", ""))) {
                // 只迁移旧测试包的默认端口，保留自定义端口和升级后的显式选择。
                if (SyncCategory.name == "test" && !parsed.has("appCategory")) {
                    if (parsed.optInt("port") == 38641) parsed.put("port", SyncCategory.port)
                    saveLocked(parsed.put("appCategory", SyncCategory.name))
                }
                cached = parsed
                return JSONObject(parsed.toString())
            }
        }
        val seedId = seedCfg?.let {
            val pid = it.optString("pairingId", "").trim().lowercase()
            val did = it.optString("deviceId", "").trim().lowercase()
            when {
                isUuid(pid) -> pid
                isUuid(did) -> did
                else -> UUID.randomUUID().toString()
            }
        } ?: UUID.randomUUID().toString()
        val migrated = JSONObject().apply {
            put("schemaVersion", 1)
            put("appCategory", SyncCategory.name)
            put("deviceId", seedId)
            put("deviceName", seedCfg?.optString("deviceName", "").orEmpty().ifBlank { "安卓手机" })
            put("port", seedCfg?.optInt("port", SyncCategory.port)?.takeUnless { it == 38641 }?.coerceIn(1024, 65535) ?: SyncCategory.port)
            put("passphrase", seedCfg?.optString("passphrase", "") ?: "")
            put("peers", seedCfg?.optJSONArray("peers")?.let { JSONArray(it.toString()) } ?: JSONArray())
        }
        saveLocked(migrated)
        return JSONObject(migrated.toString())
    }

    private fun saveLocked(global: JSONObject) {
        cached = JSONObject(global.toString())
        val file = storeFile() ?: return
        runCatching {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tmp = File.createTempFile("sync-global-", ".tmp", parent)
            try {
                tmp.writeText(global.toString(2), Charsets.UTF_8)
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    fun overlay(dbCfg: JSONObject): JSONObject = synchronized(lock) {
        if (rootDir == null) return@synchronized dbCfg
        val g = loadOrMigrateLocked(dbCfg)
        val out = JSONObject(dbCfg.toString())
        val id = g.getString("deviceId")
        out.put("deviceId", id)
        out.put("pairingId", id)
        out.put("deviceName", g.optString("deviceName", "安卓手机").ifBlank { "安卓手机" })
        out.put("port", g.optInt("port", SyncCategory.port).coerceIn(1024, 65535))
        out.put("passphrase", g.optString("passphrase", ""))
        out.put("peers", JSONArray((g.optJSONArray("peers") ?: JSONArray()).toString()))
        out.put("enabled", sessionEnabled.get())
        out
    }

    fun persist(cfg: JSONObject): JSONObject = synchronized(lock) {
        if (rootDir == null) return@synchronized cfg
        val en = cfg.optBoolean("enabled", false)
        sessionEnabled.set(en)
        val g = loadOrMigrateLocked(cfg)
        val existingId = g.optString("deviceId", "").trim().lowercase()
        val pid = cfg.optString("pairingId", "").trim().lowercase()
        val did = cfg.optString("deviceId", "").trim().lowercase()
        val effectiveId = when {
            isUuid(existingId) -> existingId
            isUuid(pid) -> pid
            isUuid(did) -> did
            else -> g.getString("deviceId")
        }
        g.put("deviceId", effectiveId)
        g.put("deviceName", cfg.optString("deviceName", g.optString("deviceName", "安卓手机")).ifBlank { "安卓手机" })
        g.put("port", cfg.optInt("port", g.optInt("port", SyncCategory.port)).coerceIn(1024, 65535))
        g.put("passphrase", cfg.optString("passphrase", ""))
        g.put("peers", JSONArray((cfg.optJSONArray("peers") ?: JSONArray()).toString()))
        saveLocked(g)
        // 写入单库 kv 时始终落 enabled=false，确保冷启动与切库后不会自动开启同步。
        JSONObject(cfg.toString()).put("enabled", false)
    }
}
