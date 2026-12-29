package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.Collections
import java.util.WeakHashMap

/**
 * 亿级单库关系型 Schema 与冷热三库 ATTACH 管理器（对齐桌面端 S3-A / S3-B / S3-C）：
 * - main (`library.sqlite`): 核心节点、容器、物化计数、64 位整数聚簇标签/边表
 * - hist (`*-history.sqlite`): 冷 append-only 学习/阅读历史库
 * - fts  (`*-fts.sqlite`): 可随时丢弃重建的 FTS 全文检索库 + 巨卡延迟队列 `fts_unindexed`
 */
internal object ScaleSchema {
    const val GIANT_CARD_CHARS = 1_000_000
    const val SCHEMA_VERSION = 1
    private const val SCHEMA_REV = "v50m-1"

    private val attachedDbs = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<SQLiteDatabase, Boolean>()))
    private val ftsEngineByDb = Collections.synchronizedMap(WeakHashMap<SQLiteDatabase, String>())

    fun companionFile(mainPath: String, suffix: String): File {
        val base = if (mainPath.endsWith(".sqlite")) mainPath.removeSuffix(".sqlite") else mainPath
        return File("$base-$suffix.sqlite")
    }

    fun ftsEngine(sql: SQLiteDatabase): String {
        ensureAttached(sql)
        return ftsEngineByDb[sql] ?: "none"
    }

    fun ensureAttached(sql: SQLiteDatabase) {
        if (attachedDbs.contains(sql)) return
        synchronized(sql) {
            if (attachedDbs.contains(sql)) return
            val path = sql.path
            if (!path.isNullOrBlank() && path != ":memory:") {
                val histFile = companionFile(path, "history")
                val ftsFile = companionFile(path, "fts")
                attachIfMissing(sql, "hist", histFile.absolutePath)
                attachIfMissing(sql, "fts", ftsFile.absolutePath)
            } else {
                attachIfMissing(sql, "hist", ":memory:")
                attachIfMissing(sql, "fts", ":memory:")
            }

            // 性能与亿万级并发 PRAGMA（WAL + NORMAL + 内存临时表 + 32 MiB 按需页缓存 + 512 MiB 虚拟 mmap + 5s 并发退避）
            runCatching { sql.rawQuery("PRAGMA busy_timeout = 5000", null).use { } }
            runCatching { sql.rawQuery("PRAGMA synchronous = NORMAL", null).use { } }
            runCatching { sql.rawQuery("PRAGMA hist.synchronous = NORMAL", null).use { } }
            runCatching { sql.rawQuery("PRAGMA fts.synchronous = NORMAL", null).use { } }
            runCatching { sql.rawQuery("PRAGMA temp_store = MEMORY", null).use { } }
            runCatching { sql.rawQuery("PRAGMA cache_size = -32000", null).use { } }
            runCatching { sql.rawQuery("PRAGMA wal_autocheckpoint = 4000", null).use { } }
            runCatching { sql.rawQuery("PRAGMA mmap_size = 536870912", null).use { } }
            runCatching { sql.rawQuery("PRAGMA hist.mmap_size = 67108864", null).use { } }
            runCatching { sql.rawQuery("PRAGMA fts.mmap_size = 67108864", null).use { } }

            // 快速冷启动路径：若 schema_rev 已与当前版本一致，跳过全部 50+ 条 DDL / ALTER TABLE / 触发器建表检查
            val currentRev = runCatching {
                sql.rawQuery("SELECT value FROM main.scale_meta WHERE key='schema_rev' LIMIT 1", null).use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
            val engine = if (currentRev == SCHEMA_REV) {
                runCatching {
                    sql.rawQuery("SELECT value FROM fts.fts_meta WHERE key='engine' LIMIT 1", null).use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }.getOrNull() ?: createFtsTables(sql)
            } else {
                createMainTables(sql)
                createHistoryTables(sql)
                val eng = createFtsTables(sql)
                ensureWriteCounters(sql)
                sql.execSQL("INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES('schema_rev','$SCHEMA_REV')")
                eng
            }
            ftsEngineByDb[sql] = engine
            attachedDbs.add(sql)
        }
    }

    /**
     * 增量导出用的写入计数器：触发器在每次增删改后把对应表的计数 +1，读取 O(1)。
     * 只增不改语义，计数器只用于判断导出缓存是否失效。
     * 注意 SQLite 限制：触发器体内不能写带库名前缀的表名；hist 库的触发器也不能引用 main 的对象，
     * 所以历史日志段改用 SQL 指纹（见 ScaleSnapshotExport），这里只给 main 的四张表建触发器。
     */
    private fun ensureWriteCounters(sql: SQLiteDatabase) {
        val tables = listOf(
            "scale_containers" to "wr_containers",
            "scale_nodes" to "wr_nodes",
            "scale_node_tags" to "wr_tags",
            "scale_node_edges" to "wr_edges",
        )
        for ((table, key) in tables) {
            sql.execSQL("INSERT OR IGNORE INTO main.scale_meta(key,value) VALUES('$key','0')")
            for ((suffix, op) in listOf("ai" to "INSERT", "au" to "UPDATE", "ad" to "DELETE")) {
                sql.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS main.${key}_$suffix AFTER $op ON main.$table BEGIN " +
                        "UPDATE scale_meta SET value = CAST(value AS INTEGER) + 1 WHERE key = '$key'; END"
                )
            }
        }
    }

    private fun attachIfMissing(sql: SQLiteDatabase, alias: String, filePath: String) {
        var exists = false
        sql.rawQuery("PRAGMA database_list", null).use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == alias) {
                    exists = true
                    break
                }
            }
        }
        if (!exists) {
            val escaped = filePath.replace("'", "''")
            sql.execSQL("ATTACH DATABASE '$escaped' AS $alias")
            if (filePath != ":memory:") {
                runCatching { sql.rawQuery("PRAGMA $alias.journal_mode = WAL", null).use { } }
            }
        }
    }

    private fun createMainTables(sql: SQLiteDatabase) {
        sql.execSQL(
            """
            CREATE TABLE IF NOT EXISTS main.scale_meta(
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent()
        )
        sql.execSQL(
            """
            CREATE TABLE IF NOT EXISTS main.scale_containers(
                cid INTEGER PRIMARY KEY,
                id TEXT UNIQUE NOT NULL,
                zone TEXT NOT NULL,
                parent_id TEXT,
                title TEXT NOT NULL,
                position INTEGER NOT NULL DEFAULT 0,
                extra_json TEXT NOT NULL DEFAULT '{}'
            )
            """.trimIndent()
        )
        sql.execSQL(
            """
            CREATE TABLE IF NOT EXISTS main.scale_container_counts(
                zone TEXT NOT NULL,
                container_id TEXT NOT NULL,
                total_count INTEGER NOT NULL DEFAULT 0,
                due_count INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(zone, container_id)
            ) WITHOUT ROWID
            """.trimIndent()
        )
        sql.execSQL(
            """
            CREATE TABLE IF NOT EXISTS main.scale_nodes(
                nid INTEGER PRIMARY KEY,
                id TEXT UNIQUE NOT NULL,
                kind TEXT NOT NULL,
                parent_id TEXT,
                folder_id TEXT,
                deck_id TEXT,
                system_folder_id TEXT,
                system_parent_id TEXT,
                title TEXT NOT NULL,
                content TEXT NOT NULL DEFAULT '',
                answer TEXT NOT NULL DEFAULT '',
                position INTEGER NOT NULL DEFAULT 0,
                priority INTEGER NOT NULL DEFAULT 5,
                updated_at INTEGER NOT NULL DEFAULT 0,
                created_at TEXT,
                revision INTEGER NOT NULL DEFAULT 1,
                review_enabled INTEGER NOT NULL DEFAULT 0,
                review_due_at INTEGER NOT NULL DEFAULT 0,
                reading_enabled INTEGER NOT NULL DEFAULT 0,
                reading_due_at INTEGER NOT NULL DEFAULT 0,
                reading_buried_until INTEGER NOT NULL DEFAULT 0,
                review_buried_until INTEGER NOT NULL DEFAULT 0,
                hold INTEGER NOT NULL DEFAULT 0,
                review_stage INTEGER NOT NULL DEFAULT 0,
                day_learning INTEGER NOT NULL DEFAULT 0,
                extra_json TEXT NOT NULL DEFAULT '{}'
            )
            """.trimIndent()
        )
        runCatching { sql.execSQL("ALTER TABLE main.scale_nodes ADD COLUMN review_stage INTEGER NOT NULL DEFAULT 0") }
        runCatching { sql.execSQL("ALTER TABLE main.scale_nodes ADD COLUMN day_learning INTEGER NOT NULL DEFAULT 0") }
        // 64 位整数 nid 聚簇压缩表（对齐桌面 S3-B：省 65%+ 二级索引空间）
        sql.execSQL(
            """
            CREATE TABLE IF NOT EXISTS main.scale_node_tags(
                nid INTEGER NOT NULL,
                tag TEXT NOT NULL,
                PRIMARY KEY(nid, tag)
            ) WITHOUT ROWID
            """.trimIndent()
        )
        sql.execSQL(
            """
            CREATE TABLE IF NOT EXISTS main.scale_node_edges(
                src_nid INTEGER NOT NULL,
                dst_nid INTEGER NOT NULL,
                kind TEXT NOT NULL,
                extra_json TEXT NOT NULL DEFAULT '{}',
                PRIMARY KEY(src_nid, dst_nid, kind)
            ) WITHOUT ROWID
            """.trimIndent()
        )
        // 阶段 E5：亿万级纯 seq 增量同步流与对端水位游标（对齐桌面 Step 2 sync_op_stream / sync_op_peer_cursor）
        // 彻底消灭 O(全库) knownOpIds() 集合对比，十亿级历史下每次同步恒为 O(log N + Δ)
        sql.execSQL(
            """
            CREATE TABLE IF NOT EXISTS main.scale_sync_op_stream(
                seq INTEGER PRIMARY KEY,
                kind TEXT NOT NULL,
                event_id TEXT UNIQUE NOT NULL,
                node_id TEXT,
                payload_json TEXT NOT NULL DEFAULT '{}',
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        sql.execSQL(
            """
            CREATE TABLE IF NOT EXISTS main.scale_sync_peer_cursor(
                peer_id TEXT PRIMARY KEY,
                last_op_seq INTEGER NOT NULL DEFAULT 0,
                last_content_seq INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL
            ) WITHOUT ROWID
            """.trimIndent()
        )
        // 覆盖、部分索引与 Keyset 游标复合索引（全部消除 SCAN 与 TEMP B-TREE，确保 5 千万–亿级纯 O(log N) 寻址且极致压缩磁盘占用）
        // 清理已被 todo_rank / browse_folder 覆盖且可能误导优化器的冗余旧索引
        runCatching { sql.execSQL("DROP INDEX IF EXISTS main.idx_scale_nodes_todo_due") }
        runCatching { sql.execSQL("DROP INDEX IF EXISTS main.idx_scale_nodes_todo_due_all") }
        runCatching { sql.execSQL("DROP INDEX IF EXISTS main.idx_scale_nodes_todo_root") }
        runCatching { sql.execSQL("DROP INDEX IF EXISTS main.idx_scale_nodes_todo_folder_root") }
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_containers_zone_parent ON scale_containers(zone, parent_id, position, cid)")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_todo ON scale_nodes(folder_id, parent_id, updated_at DESC, nid DESC)")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_todo_parent_pos ON scale_nodes(folder_id, parent_id, position ASC, nid ASC)")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_todo_parent_title ON scale_nodes(folder_id, parent_id, title COLLATE NOCASE ASC, nid ASC)")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_todo_rank ON scale_nodes(reading_enabled, hold, folder_id, priority DESC, reading_due_at ASC, nid ASC) WHERE reading_enabled = 1 AND hold = 0")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_todo_rank_all ON scale_nodes(reading_enabled, hold, priority DESC, reading_due_at ASC, nid ASC) WHERE reading_enabled = 1 AND hold = 0")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_deck ON scale_nodes(kind, review_enabled, deck_id, review_due_at ASC, nid ASC) WHERE kind = 'cloze' AND review_enabled = 1")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_deck_all ON scale_nodes(kind, review_enabled, review_due_at ASC, nid ASC) WHERE kind = 'cloze' AND review_enabled = 1")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_due_agg ON scale_nodes(kind, review_enabled, hold, review_due_at, deck_id, review_stage, day_learning, review_buried_until) WHERE kind = 'cloze' AND review_enabled = 1 AND hold = 0")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_deck_tree ON scale_nodes(kind, deck_id, review_due_at ASC, nid ASC) WHERE kind = 'cloze'")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_review_tree ON scale_nodes(kind, review_due_at ASC, nid ASC) WHERE kind = 'cloze'")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_sys ON scale_nodes(system_folder_id, system_parent_id, position, nid) WHERE system_folder_id IS NOT NULL")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_sys_tree ON scale_nodes(kind, system_parent_id, position ASC, nid ASC) WHERE system_folder_id IS NOT NULL")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_updated ON scale_nodes(updated_at DESC, nid DESC)")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_kind_updated ON scale_nodes(kind, updated_at DESC, nid DESC)")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_browse_folder ON scale_nodes(folder_id, updated_at DESC, nid DESC)")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_browse_deck ON scale_nodes(kind, deck_id, updated_at DESC, nid DESC) WHERE kind = 'cloze'")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_browse_sys ON scale_nodes(kind, system_folder_id, updated_at DESC, nid DESC) WHERE system_folder_id IS NOT NULL")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_nodes_kind_nid ON scale_nodes(kind, nid)")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_tags_tag ON scale_node_tags(tag, nid)")
        sql.execSQL("CREATE INDEX IF NOT EXISTS main.idx_scale_edges_dst ON scale_node_edges(dst_nid, kind, src_nid)")
    }

    private fun createHistoryTables(sql: SQLiteDatabase) {
        sql.execSQL(
            """
            CREATE TABLE IF NOT EXISTS hist.hist_review_log(
                seq INTEGER PRIMARY KEY,
                event_id TEXT UNIQUE NOT NULL,
                nid INTEGER NOT NULL DEFAULT 0,
                node_id TEXT NOT NULL,
                deck_id TEXT NOT NULL DEFAULT 'review-deck:default',
                reviewed_at INTEGER NOT NULL,
                rating INTEGER NOT NULL,
                algorithm_version TEXT,
                before_state TEXT,
                after_state TEXT,
                details TEXT,
                undone_at INTEGER
            )
            """.trimIndent()
        )
        // 旧库平滑补齐 deck_id 列，保证单牌组亿万级历史游标零跨表 JOIN 扫描
        runCatching { sql.execSQL("ALTER TABLE hist.hist_review_log ADD COLUMN deck_id TEXT NOT NULL DEFAULT 'review-deck:default'") }
        // 每日配额用量与撤销所需的评价前排程快照
        runCatching { sql.execSQL("ALTER TABLE hist.hist_review_log ADD COLUMN before_stage INTEGER") }
        runCatching { sql.execSQL("ALTER TABLE hist.hist_review_log ADD COLUMN before_due_at INTEGER") }
        sql.execSQL(
            """
            CREATE TABLE IF NOT EXISTS hist.hist_reading_log(
                seq INTEGER PRIMARY KEY,
                event_id TEXT UNIQUE NOT NULL,
                nid INTEGER NOT NULL DEFAULT 0,
                node_id TEXT NOT NULL,
                reviewed_at INTEGER NOT NULL,
                action TEXT NOT NULL,
                payload_json TEXT NOT NULL DEFAULT '{}',
                undone_at INTEGER
            )
            """.trimIndent()
        )
        runCatching { sql.execSQL("ALTER TABLE hist.hist_reading_log ADD COLUMN before_due_at INTEGER") }
        runCatching { sql.execSQL("ALTER TABLE hist.hist_reading_log ADD COLUMN before_enabled INTEGER") }
        runCatching { sql.execSQL("ALTER TABLE hist.hist_reading_log ADD COLUMN before_extra TEXT") }
        runCatching { sql.execSQL("ALTER TABLE hist.hist_reading_log ADD COLUMN before_buried INTEGER") }
        sql.execSQL("CREATE INDEX IF NOT EXISTS hist.idx_hist_review_nid ON hist_review_log(nid, reviewed_at)")
        sql.execSQL("CREATE INDEX IF NOT EXISTS hist.idx_hist_review_at ON hist_review_log(reviewed_at) WHERE undone_at IS NULL")
        sql.execSQL("CREATE INDEX IF NOT EXISTS hist.idx_hist_review_deck_seq ON hist_review_log(deck_id, seq) WHERE undone_at IS NULL")
        sql.execSQL("CREATE INDEX IF NOT EXISTS hist.idx_hist_reading_nid ON hist_reading_log(nid, reviewed_at)")
        sql.execSQL("CREATE INDEX IF NOT EXISTS hist.idx_hist_reading_at ON hist_reading_log(reviewed_at) WHERE undone_at IS NULL")
    }

    private fun createFtsTables(sql: SQLiteDatabase): String {
        sql.execSQL(
            """
            CREATE TABLE IF NOT EXISTS fts.fts_meta(
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent()
        )
        // 巨卡（> 100 万字）与批量流式导入延迟索引队列（对齐桌面 S3-C / B2-07）
        sql.execSQL(
            """
            CREATE TABLE IF NOT EXISTS fts.fts_unindexed(
                nid INTEGER PRIMARY KEY,
                reason TEXT NOT NULL,
                queued_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        // 探测已有引擎或按能力顺序创建（fts5-trigram -> fts5-unicode61 -> fts4-unicode61）
        val existing = sql.rawQuery("SELECT value FROM fts.fts_meta WHERE key='engine'", null).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
        if (!existing.isNullOrBlank()) return existing

        val candidates = listOf(
            "fts5-trigram" to "CREATE VIRTUAL TABLE IF NOT EXISTS fts.nodes_fts USING fts5(title, content, answer, tokenize='trigram')",
            "fts5-unicode61" to "CREATE VIRTUAL TABLE IF NOT EXISTS fts.nodes_fts USING fts5(title, content, answer, tokenize='unicode61')",
            "fts4-unicode61" to "CREATE VIRTUAL TABLE IF NOT EXISTS fts.nodes_fts USING fts4(title, content, answer, tokenize=unicode61)"
        )
        for ((name, ddl) in candidates) {
            val ok = runCatching { sql.execSQL(ddl) }.isSuccess
            if (ok) {
                sql.execSQL("INSERT OR REPLACE INTO fts.fts_meta(key,value) VALUES('engine',?)", arrayOf(name))
                return name
            }
        }
        sql.execSQL("INSERT OR REPLACE INTO fts.fts_meta(key,value) VALUES('engine','like')")
        return "like"
    }
}
