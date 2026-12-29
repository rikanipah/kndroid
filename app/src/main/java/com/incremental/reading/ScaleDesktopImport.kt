package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/**
 * 桌面 `.kn` 整库包大库流式导入引擎（突破 12 MiB SQLite 限制）：
 * 1. 预检阶段校验 manifest、SQLite 完整性与全部在用附件在 zip 中存在，损坏或缺件立即拦截；
 * 2. 导入阶段校验并原子安装全部私有附件原件（SHA-256 核验 + 失败回滚），还原 `\uFFFC` 附件内嵌标记；
 * 3. 完整导入容器、在用卡片、标签、关系与先修、FSRS-6 排程状态（含 stage/day_learning）、复习与阅读历史，并同步落盘关系表与离线快照。
 */
internal object ScaleDesktopImport {
    private const val SNAPSHOT_JSON_SOFT_LIMIT = 8 * 1024 * 1024

    internal fun expandDesktopEmbeds(raw: String, objectsJson: String?): String =
        ScaleDesktopAssets.expandDesktopEmbeds(raw, objectsJson)

    /** 预检大库 `.kn` 包：返回真实卡数、附件数、复习/阅读历史条数，并提前拦截损坏包与缺附件包。 */
    fun inspectKnFile(knFile: File, cacheDir: File): JSONObject {
        require(knFile.isFile) { "桌面备份包不存在。" }
        val tmpMain = File.createTempFile("kn-inspect-main-", ".sqlite", cacheDir)
        var tmpHist: File? = null
        try {
            ZipFile(knFile).use { zip ->
                val name = ScaleDesktopAssets.readManifestName(zip, knFile)
                val mainName = when {
                    zip.getEntry("library/library.sqlite") != null -> "library/library.sqlite"
                    zip.getEntry("library.sqlite") != null -> "library.sqlite"
                    else -> error("备份包缺少 library.sqlite。")
                }
                ScaleDesktopAssets.extractEntry(zip, mainName, tmpMain)
                ScaleDesktopAssets.checkSqliteIntegrity(tmpMain)

                val histName = when {
                    zip.getEntry("library/history.sqlite") != null -> "library/history.sqlite"
                    zip.getEntry("history.sqlite") != null -> "history.sqlite"
                    else -> null
                }
                if (histName != null) {
                    val hf = File.createTempFile("kn-inspect-hist-", ".sqlite", cacheDir)
                    tmpHist = hf
                    ScaleDesktopAssets.extractEntry(zip, histName, hf)
                    ScaleDesktopAssets.checkSqliteIntegrity(hf)
                }

                var cardCount = 0L
                var reviews = 0L
                var readings = 0L
                var assetCount = 0
                SQLiteDatabase.openDatabase(tmpMain.path, null, SQLiteDatabase.OPEN_READONLY) { _ -> }.use { mainSql ->
                    check(tableExists(mainSql, "main", "nodes")) { "备份包缺少 nodes 数据表。" }
                    cardCount = mainSql.rawQuery(
                        "SELECT COUNT(*) FROM nodes WHERE kind <> 'folder' AND deleted_at IS NULL",
                        null,
                    ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

                    val requiredAssets = ScaleDesktopAssets.collectRequiredAssets(mainSql)
                    for ((id, rel) in requiredAssets) {
                        val entryName = ScaleDesktopAssets.zipAssetEntryName(zip, rel, id)
                        val entry = zip.getEntry(entryName)
                        check(entry != null && entry.size in 0..PortableLibrary.ASSET_LIMIT) {
                            "备份包附件条目异常（$rel），已中止导入。"
                        }
                    }
                    assetCount = requiredAssets.size

                    if (tmpHist == null) {
                        if (tableExists(mainSql, "main", "review_log")) {
                            reviews = mainSql.rawQuery(
                                "SELECT COUNT(*) FROM review_log WHERE COALESCE(algorithm_version,'') NOT LIKE '%FSRS-7%'",
                                null,
                            ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
                        }
                        if (tableExists(mainSql, "main", "reading_log")) {
                            readings = mainSql.rawQuery("SELECT COUNT(*) FROM reading_log", null)
                                .use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
                        }
                    }
                }
                val hf = tmpHist
                if (hf != null) {
                    SQLiteDatabase.openDatabase(hf.path, null, SQLiteDatabase.OPEN_READONLY) { _ -> }.use { histSql ->
                        if (tableExists(histSql, "main", "review_log")) {
                            reviews = histSql.rawQuery(
                                "SELECT COUNT(*) FROM review_log WHERE COALESCE(algorithm_version,'') NOT LIKE '%FSRS-7%'",
                                null,
                            ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
                        }
                        if (tableExists(histSql, "main", "reading_log")) {
                            readings = histSql.rawQuery("SELECT COUNT(*) FROM reading_log", null)
                                .use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
                        }
                    }
                }
                return JSONObject()
                    .put("name", name)
                    .put("count", cardCount)
                    .put("assets", assetCount)
                    .put("reviews", reviews)
                    .put("readings", readings)
                    .put("referencesOnly", false)
                    .put("desktop", true)
                    .put("scaleDirect", true)
            }
        } finally {
            tmpMain.delete()
            tmpHist?.delete()
        }
    }

    fun importKnFile(
        db: Db,
        knFile: File,
        cacheDir: File,
        noBackupFilesDir: File? = null,
        onAssetImported: ((String) -> Unit)? = null,
    ): JSONObject {
        require(knFile.isFile) { "桌面备份包不存在：${knFile.path}" }
        val t0 = System.currentTimeMillis()
        val tmpMain = File.createTempFile("kn-scale-main-", ".sqlite", cacheDir)
        var tmpHist: File? = null
        var installedAssets = emptySet<String>()
        try {
            var requiredAssets = LinkedHashMap<String, String>()
            ZipFile(knFile).use { zip ->
                ScaleDesktopAssets.readManifestName(zip, knFile)
                val mainName = when {
                    zip.getEntry("library/library.sqlite") != null -> "library/library.sqlite"
                    zip.getEntry("library.sqlite") != null -> "library.sqlite"
                    else -> error("备份包缺少 library.sqlite。")
                }
                ScaleDesktopAssets.extractEntry(zip, mainName, tmpMain)
                ScaleDesktopAssets.checkSqliteIntegrity(tmpMain)

                val histName = when {
                    zip.getEntry("library/history.sqlite") != null -> "library/history.sqlite"
                    zip.getEntry("history.sqlite") != null -> "history.sqlite"
                    else -> null
                }
                if (histName != null) {
                    val hf = File.createTempFile("kn-scale-hist-", ".sqlite", cacheDir)
                    tmpHist = hf
                    ScaleDesktopAssets.extractEntry(zip, histName, hf)
                    ScaleDesktopAssets.checkSqliteIntegrity(hf)
                }

                SQLiteDatabase.openDatabase(tmpMain.path, null, SQLiteDatabase.OPEN_READONLY) { _ -> }.use { mainSql ->
                    requiredAssets = ScaleDesktopAssets.collectRequiredAssets(mainSql)
                }
                if (noBackupFilesDir != null && requiredAssets.isNotEmpty()) {
                    installedAssets = ScaleDesktopAssets.installDesktopAssets(zip, requiredAssets, noBackupFilesDir)
                }
            }
            val extractMs = System.currentTimeMillis() - t0
            val res = try {
                importSqliteFiles(db, tmpMain, tmpHist)
            } catch (e: Exception) {
                if (noBackupFilesDir != null) {
                    val originalsDir = File(noBackupFilesDir, "originals")
                    for (id in installedAssets) runCatching { File(originalsDir, id).delete() }
                }
                throw e
            }
            if (onAssetImported != null) {
                for (id in requiredAssets.keys) runCatching { onAssetImported(id) }
            }
            return res
                .put("assetCount", requiredAssets.size)
                .put("extractMs", extractMs)
                .put("totalMs", System.currentTimeMillis() - t0)
        } finally {
            tmpMain.delete()
            tmpHist?.delete()
        }
    }

    fun importSqliteFiles(db: Db, srcMainFile: File, srcHistFile: File?): JSONObject {
        val sql = db.writableDatabase
        ScaleSchema.ensureAttached(sql)
        val tSql0 = System.currentTimeMillis()
        val now = System.currentTimeMillis()
        val mainEsc = srcMainFile.absolutePath.replace("'", "''")
        val histEsc = srcHistFile?.absolutePath?.replace("'", "''")

        sql.execSQL("ATTACH DATABASE '$mainEsc' AS src_main")
        if (histEsc != null) {
            sql.execSQL("ATTACH DATABASE '$histEsc' AS src_hist")
        }
        try {
            val hasDecks = tableExists(sql, "src_main", "review_decks")
            val hasSysFolders = tableExists(sql, "src_main", "system_folders")
            val hasSysCards = tableExists(sql, "src_main", "system_cards")
            val hasNodeTags = tableExists(sql, "src_main", "node_tags")
            val hasRelations = tableExists(sql, "src_main", "card_relations")
            val hasDepOverrides = tableExists(sql, "src_main", "card_dependency_overrides")
            val hasSettings = tableExists(sql, "src_main", "settings")
            val hasContentObjects = columnExists(sql, "src_main", "nodes", "content_objects")
            val histDb = if (histEsc != null) "src_hist" else "src_main"
            val hasRevLog = tableExists(sql, histDb, "review_log")
            val hasReadLog = tableExists(sql, histDb, "reading_log")

            val foldersJson = JSONArray()
            val decksJson = JSONArray()
            val sysFoldersJson = JSONArray()
            val cardsJson = JSONArray()
            val relationsJson = JSONArray()
            val prerequisitesJson = JSONArray()
            val logsJson = JSONArray()
            val readingLogsJson = JSONArray()
            val deckSettingsJson = JSONObject()
            var studySettingsObj: JSONObject? = null
            var approxSnapshotBytes = 0L
            var snapshotOverflow = false

            // 预读标签与设置（避免逐卡 N+1 查询）
            val tagsByNode = HashMap<String, MutableList<String>>()
            if (hasNodeTags) {
                sql.rawQuery("SELECT node_id, tag FROM src_main.node_tags ORDER BY node_id, tag", null).use { c ->
                    while (c.moveToNext()) {
                        tagsByNode.getOrPut(c.getString(0)) { ArrayList() }.add(c.getString(1))
                    }
                }
            }
            val todoOrigins = HashMap<String, String>()
            val readingPointsByNode = HashMap<String, JSONArray>()
            if (hasSettings) {
                sql.rawQuery("SELECT key, value FROM src_main.settings", null).use { c ->
                    while (c.moveToNext()) {
                        val k = c.getString(0) ?: continue
                        val v = c.getString(1) ?: continue
                        when {
                            k == "studySettings" -> {
                                runCatching {
                                    val obj = JSONObject(v)
                                    // 红线：仅保留 FSRS-6，过滤任何 FSRS-7 字段
                                    obj.remove("fsrs7")
                                    if (obj.optString("algorithmVersion").contains("FSRS-7", ignoreCase = true)) {
                                        obj.put("algorithmVersion", "FSRS-6")
                                    }
                                    studySettingsObj = obj
                                }
                            }
                            k.startsWith("deckOverrides:") -> {
                                val deckId = k.removePrefix("deckOverrides:")
                                runCatching {
                                    val obj = JSONObject(v)
                                    obj.remove("fsrs7")
                                    deckSettingsJson.put(deckId, obj)
                                }
                            }
                            k.startsWith("todoOrigin:") -> {
                                todoOrigins[k.removePrefix("todoOrigin:")] = v
                            }
                            k.startsWith("cardReadingPoints:") -> {
                                val nid = k.removePrefix("cardReadingPoints:")
                                runCatching {
                                    val arr = JSONArray(v)
                                    if (arr.length() > 0) readingPointsByNode[nid] = arr
                                }
                            }
                        }
                    }
                }
            }
            if (tableExists(sql, "src_main", "deck_settings")) {
                sql.rawQuery("SELECT folder_id, overrides FROM src_main.deck_settings", null).use { c ->
                    while (c.moveToNext()) {
                        val deckId = c.getString(0) ?: continue
                        val raw = c.getString(1) ?: continue
                        runCatching {
                            val obj = JSONObject(raw)
                            obj.remove("fsrs7")
                            if (obj.has("fsrsVersion") && obj.optString("fsrsVersion") != "FSRS-6") {
                                obj.remove("fsrsVersion")
                                obj.remove("fsrsWeights")
                            }
                            if (obj.length() > 0) deckSettingsJson.put(deckId, obj)
                        }
                    }
                }
            }

            sql.beginTransaction()
            try {
                // 清空旧数据
                sql.execSQL("DELETE FROM main.scale_node_edges")
                sql.execSQL("DELETE FROM main.scale_node_tags")
                sql.execSQL("DELETE FROM main.scale_nodes")
                sql.execSQL("DELETE FROM main.scale_containers")
                sql.execSQL("DELETE FROM fts.fts_unindexed")
                runCatching { sql.execSQL("DELETE FROM fts.nodes_fts") }
                sql.execSQL("DELETE FROM hist.hist_review_log")
                sql.execSQL("DELETE FROM hist.hist_reading_log")

                // 1. 容器表（待办文件夹 + 复习牌组 + 体系文件夹）
                sql.execSQL(
                    """
                    INSERT OR REPLACE INTO main.scale_containers(id,zone,parent_id,title,position,extra_json)
                    SELECT id,'todo',parent_id,title,COALESCE(position,0),'{}'
                    FROM src_main.nodes WHERE kind='folder' AND deleted_at IS NULL
                    """.trimIndent(),
                )
                sql.rawQuery(
                    "SELECT id,parent_id,title,COALESCE(position,0) FROM src_main.nodes WHERE kind='folder' AND deleted_at IS NULL ORDER BY position, id",
                    null,
                ).use { c ->
                    while (c.moveToNext()) {
                        foldersJson.put(
                            JSONObject()
                                .put("id", c.getString(0))
                                .put("parentId", if (c.isNull(1)) JSONObject.NULL else c.getString(1))
                                .put("title", c.getString(2) ?: "")
                                .put("position", c.getLong(3)),
                        )
                    }
                }
                if (hasDecks) {
                    sql.execSQL(
                        """
                        INSERT OR REPLACE INTO main.scale_containers(id,zone,parent_id,title,position,extra_json)
                        SELECT id,'review',parent_id,title,COALESCE(position,0),'{}'
                        FROM src_main.review_decks WHERE deleted_at IS NULL
                        """.trimIndent(),
                    )
                    sql.rawQuery(
                        "SELECT id,parent_id,title,COALESCE(position,0) FROM src_main.review_decks WHERE deleted_at IS NULL ORDER BY position, id",
                        null,
                    ).use { c ->
                        while (c.moveToNext()) {
                            decksJson.put(
                                JSONObject()
                                    .put("id", c.getString(0))
                                    .put("parentId", if (c.isNull(1)) JSONObject.NULL else c.getString(1))
                                    .put("title", c.getString(2) ?: "")
                                    .put("position", c.getLong(3)),
                            )
                        }
                    }
                }
                if (hasSysFolders) {
                    sql.execSQL(
                        """
                        INSERT OR REPLACE INTO main.scale_containers(id,zone,parent_id,title,position,extra_json)
                        SELECT id,'system',parent_id,title,COALESCE(position,0),'{}'
                        FROM src_main.system_folders WHERE deleted_at IS NULL
                        """.trimIndent(),
                    )
                    sql.rawQuery(
                        "SELECT id,parent_id,title,COALESCE(position,0) FROM src_main.system_folders WHERE deleted_at IS NULL ORDER BY position, id",
                        null,
                    ).use { c ->
                        while (c.moveToNext()) {
                            sysFoldersJson.put(
                                JSONObject()
                                    .put("id", c.getString(0))
                                    .put("parentId", if (c.isNull(1)) JSONObject.NULL else c.getString(1))
                                    .put("title", c.getString(2) ?: "")
                                    .put("position", c.getLong(3)),
                            )
                        }
                    }
                }

                // 2. 卡片主表：还原 \uFFFC 附件标记 + 完整写入 FSRS-6 state 与阅读排程字段
                val sysJoin = if (hasSysCards) "LEFT JOIN src_main.system_cards sc ON sc.node_id = n.id" else ""
                val sysFolderExpr = if (hasSysCards) "COALESCE(sc.folder_id,'system-folder:default')" else "'system-folder:default'"
                val sysParentExpr = if (hasSysCards) "sc.parent_card_id" else "NULL"
                val sysPosExpr = if (hasSysCards) "sc.position" else "NULL"
                val objCols = if (hasContentObjects) "n.content_objects, n.answer_objects" else "NULL, NULL"
                val hasSourceId = columnExists(sql, "src_main", "nodes", "source_id")
                val hasAnchor = columnExists(sql, "src_main", "nodes", "anchor")
                val sourceCols = "${if (hasSourceId) "n.source_id" else "NULL"}, ${if (hasAnchor) "n.anchor" else "NULL"}"
                val insertNodeStmt = sql.compileStatement(
                    """
                    INSERT OR REPLACE INTO main.scale_nodes(
                        id,kind,parent_id,folder_id,deck_id,system_folder_id,system_parent_id,
                        title,content,answer,position,priority,updated_at,created_at,revision,
                        review_enabled,review_due_at,reading_enabled,reading_due_at,
                        reading_buried_until,review_buried_until,hold,review_stage,day_learning,extra_json
                    ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """.trimIndent(),
                )
                val hasRevStage = columnExists(sql, "src_main", "review_cards", "stage")
                val hasRevDayLearning = columnExists(sql, "src_main", "review_cards", "day_learning")
                val hasRevAlgVer = columnExists(sql, "src_main", "review_cards", "algorithm_version")
                val hasRevLapses = columnExists(sql, "src_main", "review_cards", "lapses")
                val revExtraCols = "${if (hasRevStage) "r.stage" else "NULL"}, ${if (hasRevDayLearning) "COALESCE(r.day_learning,0)" else "0"}, ${if (hasRevAlgVer) "r.algorithm_version" else "NULL"}, ${if (hasRevLapses) "COALESCE(r.lapses,0)" else "0"}"
                val activeNodeIds = HashSet<String>()
                insertNodeStmt.use { stmt ->
                    sql.rawQuery(
                        """
                        SELECT
                            n.id, n.kind, n.parent_id, COALESCE(n.folder_id,'folder:unfiled'),
                            CASE WHEN n.kind='cloze' THEN COALESCE(r.review_deck_id,'review-deck:default') ELSE NULL END,
                            CASE WHEN n.kind='material' THEN $sysFolderExpr ELSE NULL END,
                            CASE WHEN n.kind='material' THEN $sysParentExpr ELSE NULL END,
                            COALESCE(n.title,''), COALESCE(n.content,''), COALESCE(n.answer,''),
                            $objCols,
                            COALESCE(n.position,0), COALESCE(n.priority,5),
                            COALESCE(n.updated_at,?), n.created_at, MAX(COALESCE(n.revision,1),1),
                            COALESCE(r.enabled,0), r.due_at, COALESCE(r.buried_until,0), r.state,
                            COALESCE(rd.enabled,1), rd.due_at, rd.interval_ms, COALESCE(rd.reps,0),
                            rd.last_read_at, COALESCE(rd.buried_until,0), COALESCE(rd.eligible,1),
                            $sourceCols,
                            CASE WHEN n.kind='material' THEN $sysPosExpr ELSE NULL END,
                            $revExtraCols
                        FROM src_main.nodes n
                        LEFT JOIN src_main.review_cards r ON r.node_id = n.id AND COALESCE(r.algorithm,'fsrs') = 'fsrs'
                        LEFT JOIN src_main.reading_state rd ON rd.node_id = n.id
                        $sysJoin
                        WHERE n.kind <> 'folder' AND n.deleted_at IS NULL
                        ORDER BY n.position, n.id
                        """.trimIndent(),
                        arrayOf(now.toString()),
                    ).use { c ->
                        while (c.moveToNext()) {
                            val id = c.getString(0)
                            val kind = c.getString(1)
                            val parentId = if (c.isNull(2)) null else c.getString(2)
                            val folderId = c.getString(3)
                            val deckId = if (c.isNull(4)) null else c.getString(4)
                            val sysFolderId = if (c.isNull(5)) null else c.getString(5)
                            val sysParentId = if (c.isNull(6)) null else c.getString(6)
                            val title = c.getString(7) ?: ""
                            val content = expandDesktopEmbeds(c.getString(8) ?: "", c.getString(10))
                            val answer = expandDesktopEmbeds(c.getString(9) ?: "", c.getString(11))
                            val position = c.getLong(12)
                            val priority = c.getInt(13)
                            val updatedAt = c.getLong(14)
                            val createdAt = if (c.isNull(15)) null else c.getString(15)
                            val revision = c.getInt(16)
                            val reviewEnabled = c.getInt(17) == 1
                            val reviewDueAt = if (c.isNull(18)) null else c.getLong(18)
                            val reviewBuriedUntil = c.getLong(19)
                            val fsrsStateRaw = if (c.isNull(20)) null else c.getString(20)
                            val readingEnabled = c.getInt(21) == 1
                            val readingDueAt = if (c.isNull(22)) null else c.getLong(22)
                            val readingIntervalMs = if (c.isNull(23)) null else c.getLong(23)
                            val readingReps = c.getInt(24)
                            val readingLastAt = if (c.isNull(25)) null else c.getLong(25)
                            val readingBuriedUntil = c.getLong(26)
                            val readingEligible = c.getInt(27) == 1
                            val sourceId = if (c.isNull(28)) null else c.getString(28)
                            val anchorObj = if (c.isNull(29)) null else runCatching { JSONObject(c.getString(29)) }.getOrNull()
                            val sysPosition = if (c.isNull(30)) null else c.getLong(30)
                            val revStageCol = if (c.isNull(31)) null else c.getInt(31)
                            val revDayLearnCol = c.getInt(32)
                            val revAlgRaw = if (c.isNull(33)) null else c.getString(33)
                            val revLapsesCol = c.getInt(34)

                            activeNodeIds.add(id)
                            val fsrsStateObj = fsrsStateRaw?.let { runCatching { JSONObject(it) }.getOrNull() }
                            val reviewStage = revStageCol ?: ScaleStore.parseStageCode(
                                fsrsStateObj?.opt("state")?.toString()?.trim()?.lowercase(),
                            )
                            val dayLearning = if (revDayLearnCol != 0 ||
                                fsrsStateObj?.opt("dayLearning")?.toString()?.lowercase() in setOf("1", "true")
                            ) 1 else 0
                            val algVer = revAlgRaw?.takeIf { it.isNotBlank() && !it.contains("FSRS-7", ignoreCase = true) }
                                ?: "ts-fsrs/6.0.0:FSRS-6"
                            if (fsrsStateObj != null) {
                                if (!fsrsStateObj.has("state") || fsrsStateObj.isNull("state")) fsrsStateObj.put("state", reviewStage)
                                if (dayLearning == 1 && !fsrsStateObj.has("dayLearning")) fsrsStateObj.put("dayLearning", 1)
                            }
                            val extra = JSONObject()
                            if (fsrsStateObj != null) extra.put("fsrsState", fsrsStateObj)
                            extra.put("algorithmVersion", algVer)
                            extra.put("stage", reviewStage)
                            if (dayLearning == 1) extra.put("dayLearning", 1)
                            if (readingIntervalMs != null) extra.put("readingIntervalMs", readingIntervalMs)
                            extra.put("readingReps", readingReps)
                            if (readingLastAt != null) extra.put("readingLastAt", readingLastAt)
                            extra.put("readingEligible", readingEligible)
                            if (sourceId != null) extra.put("sourceId", sourceId)
                            if (sourceId != null && anchorObj != null) extra.put("anchor", anchorObj)
                            if (sysPosition != null) extra.put("systemPosition", sysPosition)
                            readingPointsByNode[id]?.let { extra.put("readingPoints", it) }
                            todoOrigins[id]?.let { runCatching { extra.put("readingOrigin", JSONObject(it)) } }
                            val isHeld = tagsByNode[id]?.contains("hold") == true

                            stmt.clearBindings()
                            stmt.bindString(1, id)
                            stmt.bindString(2, kind)
                            if (parentId == null) stmt.bindNull(3) else stmt.bindString(3, parentId)
                            stmt.bindString(4, folderId)
                            if (deckId == null) stmt.bindNull(5) else stmt.bindString(5, deckId)
                            if (sysFolderId == null) stmt.bindNull(6) else stmt.bindString(6, sysFolderId)
                            if (sysParentId == null) stmt.bindNull(7) else stmt.bindString(7, sysParentId)
                            stmt.bindString(8, title)
                            stmt.bindString(9, content)
                            stmt.bindString(10, answer)
                            stmt.bindLong(11, position)
                            stmt.bindLong(12, priority.toLong())
                            stmt.bindLong(13, updatedAt)
                            if (createdAt == null) stmt.bindNull(14) else stmt.bindString(14, createdAt)
                            stmt.bindLong(15, revision.toLong())
                            stmt.bindLong(16, if (reviewEnabled) 1L else 0L)
                            stmt.bindLong(17, reviewDueAt ?: 0L)
                            stmt.bindLong(18, if (readingEnabled) 1L else 0L)
                            stmt.bindLong(19, readingDueAt ?: 0L)
                            stmt.bindLong(20, readingBuriedUntil)
                            stmt.bindLong(21, reviewBuriedUntil)
                            stmt.bindLong(22, if (isHeld) 1L else 0L)
                            stmt.bindLong(23, reviewStage.toLong())
                            stmt.bindLong(24, dayLearning.toLong())
                            stmt.bindString(25, extra.toString())
                            stmt.executeInsert()

                            if (!snapshotOverflow) {
                                val cardObj = JSONObject()
                                    .put("id", id)
                                    .put("kind", kind)
                                    .put("parentId", parentId ?: JSONObject.NULL)
                                    .put("folderId", folderId)
                                    .put("deckId", deckId ?: JSONObject.NULL)
                                    .put("systemFolderId", sysFolderId ?: JSONObject.NULL)
                                    .put("systemParentId", sysParentId ?: JSONObject.NULL)
                                    .put("title", title)
                                    .put("content", content)
                                    .put("answer", answer)
                                    .put("position", position)
                                    .put("priority", priority)
                                    .put("updatedAt", updatedAt)
                                    .put("contentUpdatedAt", updatedAt)
                                    .put("revision", revision)
                                    .put("enabled", reviewEnabled)
                                    .put("dueAt", reviewDueAt ?: 0L)
                                    .put("buriedUntil", reviewBuriedUntil)
                                    .put("stage", reviewStage)
                                    .put("algorithmVersion", algVer)
                                    .put("lapses", fsrsStateObj?.optInt("lapses", revLapsesCol) ?: revLapsesCol)
                                    .put("readingEnabled", readingEnabled)
                                    .put("readingDueAt", readingDueAt ?: JSONObject.NULL)
                                    .put("readingIntervalMs", readingIntervalMs ?: JSONObject.NULL)
                                    .put("readingReps", readingReps)
                                    .put("readingLastAt", readingLastAt ?: JSONObject.NULL)
                                    .put("readingBuriedUntil", readingBuriedUntil)
                                    .put("tags", JSONArray(tagsByNode[id] ?: emptyList<String>()))
                                if (createdAt != null) cardObj.put("createdAt", createdAt)
                                if (fsrsStateObj != null) cardObj.put("state", fsrsStateObj)
                                if (sourceId != null) cardObj.put("sourceId", sourceId)
                                if (sourceId != null && anchorObj != null) cardObj.put("anchor", anchorObj)
                                if (sysPosition != null) cardObj.put("systemPosition", sysPosition)
                                readingPointsByNode[id]?.let { cardObj.put("readingPoints", it) }
                                todoOrigins[id]?.let { runCatching { cardObj.put("readingOrigin", JSONObject(it)) } }
                                val approx = title.length + content.length + answer.length + 320
                                approxSnapshotBytes += approx
                                if (approxSnapshotBytes > SNAPSHOT_JSON_SOFT_LIMIT) {
                                    snapshotOverflow = true
                                } else {
                                    cardsJson.put(cardObj)
                                }
                            }
                        }
                    }
                }

                // 3. 64 位整数 nid 聚簇标签与边表（含关系与先修）
                if (hasNodeTags) {
                    sql.execSQL(
                        """
                        INSERT OR IGNORE INTO main.scale_node_tags(nid,tag)
                        SELECT sn.nid, t.tag
                        FROM src_main.node_tags t
                        JOIN main.scale_nodes sn ON sn.id = t.node_id
                        """.trimIndent(),
                    )
                }
                if (hasRelations) {
                    val hasRelRole = columnExists(sql, "src_main", "card_relations", "related_role")
                    val hasRelSource = columnExists(sql, "src_main", "card_relations", "source_id")
                    val relCols = if (hasRelRole && hasRelSource) {
                        "parent_id, child_id, COALESCE(kind,'related'), related_role, source_id, anchor"
                    } else {
                        "parent_id, child_id, COALESCE(kind,'related'), NULL, NULL, NULL"
                    }
                    val edgeStmt = sql.compileStatement(
                        """
                        INSERT OR REPLACE INTO main.scale_node_edges(src_nid,dst_nid,kind,extra_json)
                        SELECT s.nid, d.nid, ?, ?
                        FROM main.scale_nodes s, main.scale_nodes d
                        WHERE s.id=? AND d.id=?
                        """.trimIndent(),
                    )
                    edgeStmt.use { est ->
                        sql.rawQuery("SELECT $relCols FROM src_main.card_relations ORDER BY parent_id, child_id", null).use { c ->
                            while (c.moveToNext()) {
                                val p = c.getString(0)
                                val ch = c.getString(1)
                                val k = c.getString(2)
                                if (p !in activeNodeIds || ch !in activeNodeIds) continue
                                val row = JSONObject().put("parentId", p).put("childId", ch).put("kind", k)
                                val ex = JSONObject()
                                if (!c.isNull(3)) {
                                    val role = c.getString(3)
                                    row.put("relatedRole", role)
                                    ex.put("relatedRole", role)
                                }
                                if (!c.isNull(4)) {
                                    val sid = c.getString(4)
                                    row.put("sourceId", sid)
                                    ex.put("sourceId", sid)
                                    if (!c.isNull(5)) runCatching {
                                        val ao = JSONObject(c.getString(5))
                                        row.put("anchor", ao)
                                        ex.put("anchor", ao)
                                    }
                                }
                                relationsJson.put(row)
                                est.clearBindings()
                                est.bindString(1, k)
                                est.bindString(2, ex.toString())
                                est.bindString(3, p)
                                est.bindString(4, ch)
                                est.executeInsert()
                            }
                        }
                    }
                }
                if (hasDepOverrides && columnExists(sql, "src_main", "card_dependency_overrides", "dependent_id")) {
                    val hasDepAnchors = columnExists(sql, "src_main", "card_dependency_overrides", "dependent_anchor")
                    val depCols = if (hasDepAnchors) {
                        "prerequisite_id, dependent_id, mode, dependent_anchor, prerequisite_anchor"
                    } else {
                        "prerequisite_id, dependent_id, mode, NULL, NULL"
                    }
                    val preEdgeStmt = sql.compileStatement(
                        """
                        INSERT OR REPLACE INTO main.scale_node_edges(src_nid,dst_nid,kind,extra_json)
                        SELECT s.nid, d.nid, 'prerequisite', ?
                        FROM main.scale_nodes s, main.scale_nodes d
                        WHERE s.id=? AND d.id=?
                        """.trimIndent(),
                    )
                    preEdgeStmt.use { pest ->
                        sql.rawQuery(
                            "SELECT $depCols FROM src_main.card_dependency_overrides WHERE mode = 'require' ORDER BY prerequisite_id, dependent_id",
                            null,
                        ).use { c ->
                            while (c.moveToNext()) {
                                val preId = c.getString(0)
                                val depId = c.getString(1)
                                if (preId !in activeNodeIds || depId !in activeNodeIds) continue
                                val row = JSONObject().put("prerequisiteId", preId).put("dependentId", depId)
                                val ex = JSONObject()
                                if (!c.isNull(3)) runCatching {
                                    val da = JSONObject(c.getString(3))
                                    row.put("dependentAnchor", da)
                                    ex.put("dependentAnchor", da)
                                }
                                if (!c.isNull(4)) runCatching {
                                    val pa = JSONObject(c.getString(4))
                                    row.put("prerequisiteAnchor", pa)
                                    ex.put("prerequisiteAnchor", pa)
                                }
                                prerequisitesJson.put(row)
                                pest.clearBindings()
                                pest.bindString(1, ex.toString())
                                pest.bindString(2, preId)
                                pest.bindString(3, depId)
                                pest.executeInsert()
                            }
                        }
                    }
                }

                // 4. 冷库历史直拷（仅 FSRS-6 / 阅读历史）+ 离线日志同步
                if (hasRevLog) {
                    val stage = if (columnExists(sql, histDb, "review_log", "before_stage")) "rl.before_stage" else "NULL"
                    sql.execSQL(
                        """
                        INSERT OR IGNORE INTO hist.hist_review_log(
                            event_id,nid,node_id,deck_id,reviewed_at,rating,algorithm_version,before_state,after_state,details,undone_at,before_stage
                        )
                        SELECT rl.event_id, COALESCE(sn.nid,0), rl.node_id,
                               COALESCE(sn.deck_id,'review-deck:default'),
                               rl.reviewed_at, rl.rating,
                               rl.algorithm_version, rl.before_state, rl.after_state, rl.details, rl.undone_at, $stage
                        FROM $histDb.review_log rl
                        LEFT JOIN main.scale_nodes sn ON sn.id = rl.node_id
                        WHERE COALESCE(rl.algorithm_version,'') NOT LIKE '%FSRS-7%'
                        """.trimIndent(),
                    )
                    ReviewMetrics.repairImportedStages(sql)
                    if (!snapshotOverflow) {
                        sql.rawQuery(
                            """
                            SELECT event_id, node_id, reviewed_at, rating, algorithm_version, before_state, after_state, details, undone_at, before_stage
                            FROM hist.hist_review_log
                            WHERE COALESCE(algorithm_version,'') NOT LIKE '%FSRS-7%'
                            ORDER BY reviewed_at ASC
                            """.trimIndent(),
                            null,
                        ).use { c ->
                            while (c.moveToNext()) {
                                val bStr = c.getString(5) ?: "{}"
                                val aStr = c.getString(6) ?: "{}"
                                val dStr = c.getString(7) ?: "{}"
                                approxSnapshotBytes += bStr.length + aStr.length + dStr.length + 180
                                if (approxSnapshotBytes > SNAPSHOT_JSON_SOFT_LIMIT) {
                                    snapshotOverflow = true
                                    break
                                }
                                logsJson.put(
                                    ReviewMetrics.snapshot(bStr, dStr, if (c.isNull(9)) null else c.getInt(9))
                                        .put("eventId", c.getString(0))
                                        .put("nodeId", c.getString(1))
                                        .put("reviewedAt", c.getLong(2))
                                        .put("rating", c.getInt(3))
                                        .put("algorithmVersion", c.getString(4) ?: "FSRS-6")
                                        .put("beforeState", bStr)
                                        .put("afterState", aStr)
                                        .put("details", dStr)
                                        .put("undoneAt", if (c.isNull(8)) JSONObject.NULL else c.getLong(8)),
                                )
                            }
                        }
                    }
                }
                if (hasReadLog) {
                    sql.execSQL(
                        """
                        INSERT OR IGNORE INTO hist.hist_reading_log(
                            event_id,nid,node_id,reviewed_at,action,payload_json,undone_at
                        )
                        SELECT rl.event_id, COALESCE(sn.nid,0), rl.node_id, rl.reviewed_at, rl.action, '{}', rl.undone_at
                        FROM $histDb.reading_log rl
                        LEFT JOIN main.scale_nodes sn ON sn.id = rl.node_id
                        """.trimIndent(),
                    )
                    if (!snapshotOverflow) {
                        sql.rawQuery(
                            "SELECT event_id, node_id, reviewed_at, action, undone_at FROM $histDb.reading_log ORDER BY reviewed_at ASC",
                            null,
                        ).use { c ->
                            while (c.moveToNext()) {
                                readingLogsJson.put(
                                    JSONObject()
                                        .put("id", c.getString(0))
                                        .put("nodeId", c.getString(1))
                                        .put("reviewedAt", c.getLong(2))
                                        .put("action", c.getString(3) ?: "")
                                        .put("undoneAt", if (c.isNull(4)) JSONObject.NULL else c.getLong(4)),
                                )
                            }
                        }
                    }
                }

                // 只保留当前牌组 ID 的设置；旧目录数字 ID 的残留覆盖不在桌面牌组档案中，留下会让首次同步误判本机改动。
                val deckIds = (0 until decksJson.length()).mapTo(hashSetOf()) { decksJson.getJSONObject(it).getString("id") }
                for (key in deckSettingsJson.keys().asSequence().toList()) if (key !in deckIds) deckSettingsJson.remove(key)

                // 5. 写入离线快照（兼容离线引擎、切库检查、统计与整库导出；超限超大库落盘流式壳）
                val snapshotObj = JSONObject()
                    .put("priorityScale", SyncProtocol.ASCENDING)
                    .put("folders", foldersJson)
                    .put("decks", decksJson)
                    .put("systemFolders", sysFoldersJson)
                    .put("cards", if (snapshotOverflow) JSONArray() else cardsJson)
                    .put("relations", relationsJson)
                    .put("prerequisites", prerequisitesJson)
                    .put("deckSettings", deckSettingsJson)
                    .put("logs", if (snapshotOverflow) JSONArray() else logsJson)
                    .put("readingLogs", if (snapshotOverflow) JSONArray() else readingLogsJson)
                if (studySettingsObj != null) snapshotObj.put("settings", studySettingsObj)
                val snapStr = snapshotObj.toString()
                sql.execSQL("INSERT OR REPLACE INTO main.kv_store(key,value) VALUES('library_snapshot',?)", arrayOf<Any>(snapStr))

                // 6. 批量入后台 FTS 微批队列 + 重建物化计数 + 同步已知事件流 + 签名同步
                sql.execSQL("DELETE FROM main.scale_sync_op_stream")
                if (tableExists(sql, "src_main", "sync_op_stream")) {
                    sql.execSQL(
                        "INSERT OR IGNORE INTO main.scale_sync_op_stream(kind,event_id,created_at) SELECT kind,event_id,? FROM src_main.sync_op_stream",
                        arrayOf<Any>(now),
                    )
                }
                sql.execSQL("INSERT OR IGNORE INTO main.scale_sync_op_stream(kind,event_id,created_at) SELECT 'review',event_id,reviewed_at FROM hist.hist_review_log")
                sql.execSQL("INSERT OR IGNORE INTO main.scale_sync_op_stream(kind,event_id,created_at) SELECT 'reading',event_id,reviewed_at FROM hist.hist_reading_log")
                sql.execSQL(
                    "INSERT OR REPLACE INTO fts.fts_unindexed(nid,reason,queued_at) SELECT nid,'bulk',? FROM main.scale_nodes",
                    arrayOf<Any>(now),
                )
                ScaleStore.rebuildContainerCounts(sql, now)
                val sig = if (snapshotOverflow) ScaleStore.STREAM_SIG else "${ScaleStore.SNAPSHOT_SIG_VERSION}:${snapStr.length}:${snapStr.hashCode()}"
                sql.execSQL("INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES(?,?)", arrayOf<Any>(ScaleStore.META_SNAPSHOT_SIG, sig))
                sql.execSQL("INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES(?,?)", arrayOf<Any>(ScaleStore.META_EDGES_SIG, "1"))
                sql.execSQL("INSERT OR REPLACE INTO main.scale_meta(key,value) VALUES('review_stage_ready','1')")
                sql.setTransactionSuccessful()
                ScaleStore.invalidateProbeCache(sql.path)
                ScaleStore.bootCache.clear()
                ScaleStore.outlineCache.clear()
            } finally {
                sql.endTransaction()
            }
            val sqlMs = System.currentTimeMillis() - tSql0
            val cardCount = sql.rawQuery("SELECT COUNT(*) FROM main.scale_nodes", null).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
            val containerCount = sql.rawQuery("SELECT COUNT(*) FROM main.scale_containers", null).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
            val revCount = sql.rawQuery("SELECT COUNT(*) FROM hist.hist_review_log", null).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
            val readCount = sql.rawQuery("SELECT COUNT(*) FROM hist.hist_reading_log", null).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
            return JSONObject()
                .put("ok", true)
                .put("sqlMs", sqlMs)
                .put("cardCount", cardCount)
                .put("containerCount", containerCount)
                .put("reviewCount", revCount)
                .put("readingCount", readCount)
                .put("streamingOnly", snapshotOverflow)
        } finally {
            runCatching { sql.execSQL("DETACH DATABASE src_main") }
            if (histEsc != null) runCatching { sql.execSQL("DETACH DATABASE src_hist") }
        }
    }

    /**
     * 已通过 AES-GCM 与 DesktopRestoreChecks 验签的桌面回溯/强制同步包流式覆盖安装（支持含 Anki 元数据与历史迁移的大库）。
     * 先原子备份本机原库，再安装已校验附件、导入三区/FSRS-6 排程/历史并绑定 desktop_restore 代次。
     */
    fun installVerifiedRestore(
        db: Db,
        noBackupDir: File,
        mainSql: SQLiteDatabase,
        zip: ZipFile,
        mainFile: File,
        histFile: File,
        route: JSONObject,
        peer: String,
        offer: JSONObject,
        priorCounts: JSONObject,
        confirm: () -> Unit,
        ready: () -> Boolean,
        onProgress: RecoveryProgress = { _, _, _ -> }, invalidatePage: Boolean = true,
    ): String = synchronized(LibraryAccess) {
        val store = RecoveryStore(noBackupDir)
        store.checkDrafts()
        check(ready()) { "请先保存编辑并核对恢复状态。" }

        val requiredAssets = ScaleDesktopAssets.collectRequiredAssets(mainSql)
        val heads = JSONObject()
        val deletedVersions = JSONObject()
        if (tableExists(mainSql, "main", "sync_content_local")) {
            mainSql.rawQuery(
                """
                SELECT l.node_id, l.version_id, n.deleted_at
                FROM sync_content_local l
                LEFT JOIN nodes n ON n.id = l.node_id
                """.trimIndent(),
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val nid = c.getString(0) ?: continue
                    val vid = c.getString(1) ?: continue
                    if (c.isNull(2)) heads.put(nid, vid) else deletedVersions.put(nid, vid)
                }
            }
        }
        val mergedCounts = JSONObject(priorCounts.toString())
        if (tableExists(mainSql, "main", "local_restore_counts")) {
            mainSql.rawQuery("SELECT source, uses FROM local_restore_counts", null).use { c ->
                while (c.moveToNext()) {
                    val src = c.getString(0) ?: continue
                    val uses = c.getLong(1)
                    mergedCounts.put(src, maxOf(mergedCounts.optLong(src, 0L), uses))
                }
            }
        }

        val backup = store.save(db.writableDatabase, onProgress)
        val newlyInstalled = ScaleDesktopAssets.installDesktopAssets(zip, requiredAssets, noBackupDir, onProgress)
        try {
            onProgress("导入并切换资料库", 0L, 0L)
            confirm()
            check(ready()) { "请先保存编辑并核对恢复状态。" }
            importSqliteFiles(db, mainFile, histFile)
            val sql = db.writableDatabase
            sql.beginTransaction()
            try {
                check(ready()) { "请先保存编辑并核对恢复状态。" }
                sql.execSQL("DELETE FROM sync_pending")
                sql.execSQL("DELETE FROM review_log")
                sql.execSQL("DELETE FROM kv_store WHERE key NOT IN ('sync_config','library_snapshot','shared_identity')")
                db.setKv("content_heads", heads.toString())
                val binding = JSONObject()
                    .put("route", route)
                    .put("address", peer)
                    .put("generation", offer.getString("generation"))
                    .put("counts", mergedCounts)
                    .put("backup", backup)
                    .put("scaleRestore", true)
                    .put("forceSharedId", offer.optString("sharedId"))
                    .put("forceParents", offer.optJSONArray("parents"))
                    .put("forceDigest", offer.optString("digest"))
                populateBindingProofs(mainSql, binding)
                db.setKv("desktop_restore", binding.toString())
                val cfg = db.loadSyncConfig(); cfg.remove("restoreBlockedAddress")
                if (invalidatePage) { cfg.put("enabled", false); GlobalSyncIdentity.pauseSession() }
                db.saveSyncConfig(cfg.put("connected", false))
                sql.setTransactionSuccessful()
            } finally {
                sql.endTransaction()
            }
            if (invalidatePage) LibraryPage.replaced()
            backup
        } catch (e: Exception) {
            val originalsDir = File(noBackupDir, "originals")
            for (id in newlyInstalled) runCatching { File(originalsDir, id).delete() }
            throw e
        }
    }

    private fun populateBindingProofs(mainSql: SQLiteDatabase, binding: JSONObject) {
        val standardDeck = "review-deck:default"
        val decks = linkedMapOf<String, JSONObject>()
        val latestTitles = JSONObject()
        val memberships = JSONObject()
        val relationHeads = JSONObject()
        val prerequisiteHeads = JSONObject()
        val system = SystemTree()
        val profileRoot = JSONObject()

        if (tableExists(mainSql, "main", "review_decks")) {
            val activeDecksArr = JSONArray()
            mainSql.rawQuery("SELECT id,parent_id,title,position,deleted_at FROM review_decks ORDER BY position,id", null).use { r ->
                while (r.moveToNext()) {
                    val id = r.getString(0)
                    val parent = if (r.isNull(1)) JSONObject.NULL else r.getString(1)
                    val title = r.getString(2)
                    val pos = r.getLong(3)
                    val row = JSONObject().put("id", id).put("parentId", parent).put("title", title).put("position", pos)
                    decks[id] = row
                    if (r.isNull(4)) activeDecksArr.put(row)
                }
            }
            profileRoot.put("decks", activeDecksArr)
        }
        val foldersArr = JSONArray()
        mainSql.rawQuery("SELECT id FROM nodes WHERE kind='folder' AND deleted_at IS NULL", null).use { r ->
            while (r.moveToNext()) foldersArr.put(JSONObject().put("id", r.getString(0)))
        }
        profileRoot.put("folders", foldersArr)

        if (tableExists(mainSql, "main", "memory_events")) {
            mainSql.rawQuery(
                "SELECT event_id,scope,a_id,b_id,state,payload,updated_at FROM memory_events ORDER BY updated_at,event_id",
                null,
            ).use { r ->
                while (r.moveToNext()) {
                    val id = r.getString(0)
                    val scope = r.getString(1)
                    val a = r.getString(2)
                    val b = r.getString(3)
                    val state = r.getString(4)
                    val raw = r.getString(5)
                    val at = r.getLong(6)
                    val payload = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                    runCatching {
                        when (scope) {
                            "system_folder", "system_card", "system_card_parent" ->
                                system.record(scope, a, b, state, payload, at, id)
                            "relation" -> {
                                val slot = "$a|$b"
                                val active = state == "on"
                                val role = if (active && payload.has("role")) payload.get("role") else JSONObject.NULL
                                val head = JSONObject().put("at", at).put("id", id).put("active", active).put("role", role)
                                if (active) RelationAnchor.copy(payload, head)
                                relationHeads.put(slot, head)
                            }
                            "prerequisite" -> {
                                val slot = "$a|$b"
                                val active = state == "on"
                                val head = JSONObject().put("at", at).put("id", id).put("active", active)
                                if (active) PrerequisiteAnchors.copy(payload, head)
                                prerequisiteHeads.put(slot, head)
                            }
                            "review_deck" -> {
                                if (state == "off") {
                                    latestTitles.put(a, DeckTree.deletedHead(a, latestTitles.optJSONObject(a), at, id))
                                } else {
                                    latestTitles.put(a, JSONObject(raw).put("time", at).put("event", id))
                                }
                            }
                            "review_deck_card" -> {
                                val target = payload.optString("containerId", "")
                                if (target.isNotEmpty()) {
                                    memberships.put(a, JSONObject().put("deck", target).put("at", at).put("event", id))
                                }
                            }
                        }
                    }
                }
            }
        }
        for ((id, row) in decks) {
            if (!latestTitles.has(id)) {
                latestTitles.put(id, JSONObject(row.toString()).put("time", -1))
            }
        }
        if (tableExists(mainSql, "main", "review_cards")) {
            mainSql.rawQuery(
                "SELECT r.node_id, COALESCE(r.review_deck_id, ?) FROM review_cards r JOIN nodes n ON n.id = r.node_id WHERE n.deleted_at IS NULL",
                arrayOf(standardDeck),
            ).use { r ->
                while (r.moveToNext()) {
                    val nid = r.getString(0)
                    val deck = r.getString(1)
                    if (!memberships.has(nid)) {
                        memberships.put(nid, JSONObject().put("deck", deck).put("at", -1).put("event", ""))
                    }
                }
            }
        }

        val retiredArr = JSONArray()
        if (tableExists(mainSql, "main", "retired_memory_events")) {
            mainSql.rawQuery("SELECT event_id FROM retired_memory_events ORDER BY event_id", null).use { r ->
                while (r.moveToNext()) retiredArr.put(r.getString(0))
            }
        }

        binding.put("deckEvents", JSONArray())
            .put("retiredMemory", retiredArr)
            .put("deckTitles", latestTitles)
            .put("deckMemberships", memberships)
            .put("relationHeads", relationHeads)
            .put("prerequisiteHeads", prerequisiteHeads)

        if (tableExists(mainSql, "main", "system_folders") && tableExists(mainSql, "main", "system_cards")) {
            runCatching { system.restoreProofOnly(mainSql) }.getOrNull()?.let {
                binding.put("systemTree", it)
            }
        }
        runCatching { StudyProfiles.restore(mainSql, profileRoot) }.getOrNull()?.let {
            binding.put("studyProfiles", it)
        }
        runCatching { DeckProfiles.restore(mainSql, profileRoot) }.getOrNull()?.let {
            binding.put("deckProfiles", it)
        }
    }

    private fun tableExists(sql: SQLiteDatabase, schema: String, name: String): Boolean =
        sql.rawQuery("SELECT 1 FROM $schema.sqlite_master WHERE type='table' AND name=?", arrayOf(name))
            .use { it.moveToFirst() }

    private fun columnExists(sql: SQLiteDatabase, schema: String, table: String, column: String): Boolean =
        runCatching {
            sql.rawQuery("PRAGMA $schema.table_info($table)", null).use { c ->
                while (c.moveToNext()) {
                    if (c.getString(1) == column) return true
                }
                false
            }
        }.getOrDefault(false)
}
