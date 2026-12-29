package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import android.util.LruCache
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 千万级附件元数据与校验持久化索引（SQLite WITHOUT ROWID + L1 LruCache）：
 * - 彻底替代 SharedPreferences("attachment-types") 全量 XML 加载/重写（避免 10 万+ 附件 OOM 与卡顿）
 * - 持久化 (id -> mime, size, mtime, verified)，重启后仍 O(log N) 命中，免重复 SHA-256 与魔数嗅探
 * - 提供 256 桶两级哈希分片路径兼容层（AssetPaths），平滑兼容既有扁平目录与百万级分片目录
 */
internal class AssetMetaDb private constructor(private val dbFile: File, private val isolated: Boolean = false) {
    data class Meta(val mime: String, val size: Long, val mtime: Long, val verified: Boolean)

    private val lru = LruCache<String, Meta>(16384)
    @Volatile private var db: SQLiteDatabase? = null

    private var closed = false

    @Synchronized
    fun closeIsolated() {
        check(isolated)
        closed = true
        db?.close()
        db = null
    }

    private fun openDb(): SQLiteDatabase {
        db?.let { if (it.isOpen) return it }
        synchronized(this) {
            db?.let { if (it.isOpen) return it }
            check(!closed)
            dbFile.parentFile?.mkdirs()
            val opened = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
            runCatching { opened.rawQuery("PRAGMA journal_mode = WAL", null).use { } }
            runCatching { opened.rawQuery("PRAGMA synchronous = NORMAL", null).use { } }
            runCatching { opened.rawQuery("PRAGMA temp_store = MEMORY", null).use { } }
            runCatching { opened.rawQuery("PRAGMA cache_size = -8000", null).use { } }
            runCatching { opened.rawQuery("PRAGMA mmap_size = 67108864", null).use { } }
            runCatching { opened.rawQuery("PRAGMA busy_timeout = 5000", null).use { } }
            opened.execSQL(
                """
                CREATE TABLE IF NOT EXISTS asset_meta(
                    id TEXT PRIMARY KEY,
                    mime TEXT NOT NULL DEFAULT '',
                    size INTEGER NOT NULL DEFAULT -1,
                    mtime INTEGER NOT NULL DEFAULT 0,
                    verified INTEGER NOT NULL DEFAULT 0
                ) WITHOUT ROWID
                """.trimIndent()
            )
            db = opened
            return opened
        }
    }

    fun get(id: String): Meta? {
        synchronized(lru) { lru.get(id) }?.let { return it }
        val loaded = runCatching {
            openDb().rawQuery(
                "SELECT mime, size, mtime, verified FROM asset_meta WHERE id = ? LIMIT 1",
                arrayOf(id)
            ).use { c ->
                if (!c.moveToFirst()) null
                else Meta(c.getString(0) ?: "", c.getLong(1), c.getLong(2), c.getInt(3) != 0)
            }
        }.getOrNull()
        if (loaded != null) synchronized(lru) { lru.put(id, loaded) }
        return loaded
    }

    fun getMime(id: String): String? = get(id)?.mime?.takeIf { it.isNotEmpty() }

    fun putMime(id: String, mime: String, size: Long = -1L, mtime: Long = 0L) {
        val prev = synchronized(lru) { lru.get(id) }
        val verified = prev != null && prev.verified && (size < 0L || (prev.size == size && prev.mtime == mtime))
        val next = Meta(mime, if (size >= 0L) size else (prev?.size ?: -1L), if (mtime != 0L) mtime else (prev?.mtime ?: 0L), verified)
        synchronized(lru) { lru.put(id, next) }
        runCatching {
            openDb().execSQL(
                """
                INSERT INTO asset_meta(id, mime, size, mtime, verified) VALUES(?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    mime = excluded.mime,
                    size = CASE WHEN excluded.size >= 0 THEN excluded.size ELSE asset_meta.size END,
                    mtime = CASE WHEN excluded.mtime <> 0 THEN excluded.mtime ELSE asset_meta.mtime END
                """.trimIndent(),
                arrayOf<Any>(id, mime, next.size, next.mtime, if (verified) 1 else 0)
            )
        }
    }

    fun isVerified(id: String, size: Long, mtime: Long): Boolean {
        val meta = get(id) ?: return false
        return meta.verified && meta.size == size && meta.mtime == mtime
    }

    fun markVerified(id: String, size: Long, mtime: Long) {
        val prev = synchronized(lru) { lru.get(id) }
        val next = Meta(prev?.mime ?: "", size, mtime, true)
        synchronized(lru) { lru.put(id, next) }
        runCatching {
            openDb().execSQL(
                """
                INSERT INTO asset_meta(id, mime, size, mtime, verified) VALUES(?, '', ?, ?, 1)
                ON CONFLICT(id) DO UPDATE SET size = excluded.size, mtime = excluded.mtime, verified = 1
                """.trimIndent(),
                arrayOf<Any>(id, size, mtime)
            )
        }
    }

    fun count(): Long = runCatching {
        openDb().rawQuery("SELECT COUNT(*) FROM asset_meta", null).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }.getOrDefault(0L)

    companion object {
        private val instances = ConcurrentHashMap<String, AssetMetaDb>()

        fun isolated(root: File) = AssetMetaDb(File(root, "attachment_meta.sqlite"), isolated = true)

        fun forRoot(privateRoot: File): AssetMetaDb {
            val file = File(privateRoot, "attachment_meta.sqlite")
            return instances.computeIfAbsent(file.absolutePath) { AssetMetaDb(file) }
        }
    }
}

/** 256 桶两级分片路径兼容工具（同时兼容旧扁平 `<dir>/<sha256>` 与新分片 `<dir>/<ab>/<sha256>`）。 */
internal object AssetPaths {
    private val digestRegex = Regex("[a-f0-9]{64}")
    private val hexChars = "0123456789abcdef".toCharArray()

    fun hexDigest(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val b = bytes[i].toInt() and 0xFF
            out[i * 2] = hexChars[b ushr 4]
            out[i * 2 + 1] = hexChars[b and 0x0F]
        }
        return String(out)
    }

    fun findExisting(bucketDir: File, id: String): File? {
        val flat = File(bucketDir, id)
        if (flat.isFile) return flat
        val sharded = File(File(bucketDir, id.substring(0, 2)), id)
        return if (sharded.isFile) sharded else null
    }

    fun shardedTarget(bucketDir: File, id: String): File {
        val sub = File(bucketDir, id.substring(0, 2))
        if (!sub.isDirectory) sub.mkdirs()
        return File(sub, id)
    }

    fun listAssetIds(bucketDir: File): Set<String> {
        val out = linkedSetOf<String>()
        val top = bucketDir.listFiles() ?: return out
        for (entry in top) {
            val name = entry.name
            if (entry.isFile && digestRegex.matches(name) && !java.nio.file.Files.isSymbolicLink(entry.toPath())) {
                out.add(name)
            } else if (entry.isDirectory && name.length == 2 && !java.nio.file.Files.isSymbolicLink(entry.toPath())) {
                entry.listFiles()?.forEach { child ->
                    if (child.isFile && digestRegex.matches(child.name) && !java.nio.file.Files.isSymbolicLink(child.toPath())) {
                        out.add(child.name)
                    }
                }
            }
        }
        return out
    }
}
