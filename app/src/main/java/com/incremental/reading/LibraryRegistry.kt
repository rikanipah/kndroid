package com.incremental.reading
import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import android.database.sqlite.SQLiteDatabase
/** 安卓端多资料库登记表：每个资料库独立 SQLite 文件，默认库沿用原有 library.sqlite。 */
internal class LibraryRegistry(
    private val context: Context,
    private val prefs: android.content.SharedPreferences = context.getSharedPreferences("kasaneri_libraries", Context.MODE_PRIVATE),
) {
    data class Entry(val id: String, val name: String, val dbName: String, val detached: Boolean = false, val tree: Uri? = null,
                     val mountedV48: Boolean = false)
    internal var imageStorage: CardImageStorage? = null
    private val folders = FolderStore(context)
    val firstLaunch = !prefs.contains("items") && !context.getDatabasePath("library.sqlite").exists()
    @Synchronized
    private fun loadEntries(): MutableList<Entry> {
        val raw = prefs.getString("items", null)
        val out = mutableListOf<Entry>()
        if (!raw.isNullOrBlank()) runCatching { MountedRegistry.read(JSONArray(raw), out) }
        if (out.isEmpty()) {
            out.add(Entry("default", "默认资料库", "library.sqlite"))
            saveEntries(out, "default")
        }
        // 移动与登记之间进程被终止时，只在能确认原文件已移走时改用新位置。
        val pending = prefs.getString("pendingMove", null)
        if (pending != null) {
            val move = JSONObject(pending)
            val index = out.indexOfFirst { it.id == move.getString("id") }
            val old = out[index]
            requireLegacy(old)
            val target = File(move.getString("target"))
            if (!file(old).exists() && target.isFile && target.length() > 0) {
                out[index] = old.copy(dbName = target.path)
            }
            saveEntries(out, checkNotNull(prefs.getString("activeId", null)))
        }
        return out
    }
    private fun saveEntries(list: List<Entry>, activeId: String) {
        saveEntries(MountedRegistry.encode(list), activeId)
    }
    private fun saveEntries(arr: JSONArray, activeId: String) {
        check(prefs.edit().putString("items", arr.toString()).putString("activeId", activeId)
            .remove("pendingMove").commit()) { "无法保存资料库登记。" }
    }
    @Synchronized
    fun treeFor(id: String): Uri? = loadEntries().firstOrNull { it.id == id && !it.detached }?.tree
    @Synchronized fun startupEntry(bundled: Boolean): Entry = synchronized(MountedRegistry) {
        var raw = prefs.getString("items", null)
        var active = prefs.getString("activeId", null)
        // 存量库先离线迁入 Schema 48 挂载库；失败时保留旧库继续使用，不覆盖原文件。KN 隔离库同路径验收。
        runCatching { migrateLegacyToMounted() }.onFailure {
            android.util.Log.w("KasaneriMigration", "旧资料库迁移未完成，继续使用旧库", it)
        }
        raw = prefs.getString("items", null)
        active = prefs.getString("activeId", null)
        if (context.packageName != "com.incremental.reading.kn") {
            val entry = activeEntry()
            if (entry.mountedV48) {
                val valid = runCatching {
                    MountedRegistry.validateStartup(prefs.getString("items", null), prefs.getString("activeId", null), context.filesDir)?.mountedV48 == true
                }.getOrDefault(false)
                if (!valid && rollbackMountedMigration()) return activeEntry()
                check(valid) { "挂载资料库校验失败。" }
            }
            return entry
        }
        check(bundled) { "请关闭调试网址后再打开资料库。" }
        MountedRegistry.startup(raw, active, context.filesDir, RustLibraryStorage::initialize,
            allowCreate = { old -> !prefs.contains("pendingMove") && !context.getDatabasePath(old?.dbName ?: "library.sqlite").exists() }
        ) { rows, id -> saveEntries(rows, id) }
    }
    /** 正式版一次性迁移：旧库保持原样作回退点，仅在新挂载库导入与校验全部通过后切换活动库。 */
    private fun migrateLegacyToMounted() {
        if (prefs.getBoolean("mountedMigrationRolledBack", false)) return
        val raw = prefs.getString("items", null) ?: return
        val rows = runCatching { JSONArray(raw) }.getOrNull() ?: return
        val entries = mutableListOf<Entry>()
        MountedRegistry.read(rows, entries)
        val activeId = prefs.getString("activeId", null)
        val current = entries.firstOrNull { !it.detached && it.id == activeId }
            ?: entries.firstOrNull { !it.detached } ?: return
        if (current.mountedV48) return
        val oldDb = context.getDatabasePath(current.dbName)
        if (!FormalMountedMigration.available(oldDb)) return
        val id = UUID.randomUUID().toString()
        MountedRegistry.create(rows, null, id, current.name, context.filesDir,
            { dir -> FormalMountedMigration.importInto(dir, oldDb); FormalMountedMigration.ensureIdentity(dir, current.id) },
            save = { items -> saveEntries(items, id) })
    }
    /** 回退到迁移前的旧库登记；旧文件未被改写，并阻止本次安装再次自动迁移。 */
    @Synchronized fun rollbackMountedMigration(): Boolean {
        val list = loadEntries()
        val active = activeEntry(list)
        if (!active.mountedV48) return false
        val legacy = list.firstOrNull { !it.mountedV48 && !it.detached } ?: return false
        saveEntries(list, legacy.id)
        prefs.edit().putBoolean("mountedMigrationRolledBack", true).commit()
        return true
    }
    @Synchronized fun activeEntry(): Entry = activeEntry(loadEntries())
    private fun activeEntry(list: List<Entry>): Entry {
        val activeId = prefs.getString("activeId", null)
        return list.firstOrNull { !it.detached && it.id == activeId } ?: list.first { !it.detached }
    }
    @Synchronized
    fun liveEntries(): List<Entry> {
        // Rust 切库在 selectMounted 前就会打开目标，旧同步也使用这份列表。
        val list = loadEntries()
        val mounted = activeEntry(list).mountedV48
        return list.filter { !it.detached && it.mountedV48 == mounted }
    }
    @Synchronized
    fun entryById(id: String): Entry? = liveEntries().firstOrNull { it.id == id }
    fun displayPath(item: Entry): String =
        item.tree?.let { FolderStore.path(it) }
            ?: folder(item)?.let { "应用存储/资料库/" + it.canonicalFile.relativeTo(home.canonicalFile).path }
            ?: ("应用存储/databases/" + item.dbName)
    private fun requireLegacy(item: Entry) {
        check(!item.mountedV48) { "旧库入口不能打开已登记的 V48 挂载库。" }
    }
    fun openDb(item: Entry): Db {
        requireLegacy(item)
        return Db(context, item.dbName)
    }
    fun dbFile(item: Entry): File = file(item)
    private val home get() = File(context.filesDir.canonicalFile, "libraries")
    private fun file(item: Entry) = context.getDatabasePath(item.dbName)
    private fun folder(item: Entry) = if (File(item.dbName).isAbsolute) file(item).parentFile!! else null
    // TRUNCATE 遗留零字节文件，部分机型的 PERSIST 还会留下已清零的日志头。
    // 非当前库才允许移动，遇到未清零的日志或 WAL 一律中止。
    private fun clearedJournal(file: File): Boolean {
        if (!file.isFile || java.nio.file.Files.isSymbolicLink(file.toPath())) return false
        return file.length() == 0L || (file.length() == 512L && file.readBytes().all { it == 0.toByte() })
    }
    private fun checkedLabel(input: String): String = input.trim().also {
        require(it.isNotEmpty() && it.length <= 80 && it.none { c -> c.isISOControl() }) { "资料库名称应为 1 至 80 个字符。" }
    }
    /** 只接受应用存储内的相对位置，禁止目录穿越、嵌套、覆盖或接管移除登记的库。 */
    private fun destination(raw: String, list: List<Entry>): File {
        val parts = raw.trim().split('/')
        require(parts.all { it.isNotBlank() && it != "." && it != ".." && it.none { c -> c.isISOControl() } }) {
            "资料库路径无效。"
        }
        val base = home
        val dir = File(base, raw.trim())
        require(!java.nio.file.Files.isSymbolicLink(base.toPath()))
        var probe = base
        for (part in parts) {
            probe = File(probe, part)
            require(!java.nio.file.Files.isSymbolicLink(probe.toPath())) { "请选择应用内的资料库路径。" }
        }
        for (entry in list) {
            val other = folder(entry)?.canonicalFile ?: continue
            require(!dir.startsWith(other) && !other.startsWith(dir)) { "资料库目录重复或相互嵌套。" }
        }
        require(dir.isDirectory || dir.mkdirs()) { "无法创建资料库文件夹。" }
        require(dir.canonicalFile.startsWith(base.canonicalFile)) { "请选择应用内的资料库路径。" }
        require(dir.list()?.isEmpty() == true) { "请选择空文件夹。" }
        return File(dir, "library.sqlite")
    }
    @Synchronized
    fun listJson(): JSONObject {
        val list = loadEntries()
        val active = activeEntry()
        val arr = JSONArray()
        val removed = JSONArray()
        for (item in list) {
            val path = item.tree?.let { FolderStore.path(it) } ?: folder(item)?.let { "应用存储/资料库/" + it.canonicalFile.relativeTo(home.canonicalFile).path } ?: "应用存储/databases/" + item.dbName
            val json = JSONObject().put("id", item.id).put("name", item.name)
                .put("active", item.id == active.id).put("path", path)
                .put("external", item.tree != null).put("pending", item.tree != null && folders.failed(item.id))
            if (item.detached) removed.put(json) else arr.put(json)
        }
        val available = JSONArray()
        home.listFiles()?.filter { it.isDirectory && it.list()?.isEmpty() == true }?.forEach { available.put(it.name) }
        return JSONObject().put("activeId", active.id).put("libraries", arr)
            .put("removed", removed).put("folders", available)
    }
    // 已移出列表但尚未删除的库同样拥有原件。核对完整登记后只读扫描，禁止打开缺失库并补建。
    @Synchronized
    fun otherAssetIds(current: Db): Set<String> {
        check(!prefs.contains("pendingMove"))
        val raw = JSONArray(checkNotNull(prefs.getString("items", null)))
        check(raw.length() > 0)
        val entries = loadEntries()
        check(entries.size == raw.length() && entries.map { it.id }.distinct().size == entries.size)
        check(entries.map { it.dbName }.distinct().size == entries.size)
        val active = entries.single { it.id == prefs.getString("activeId", null) && !it.detached }
        check(active.dbName == current.databaseName)
        val ids = hashSetOf<String>()
        for ((index, item) in entries.withIndex()) {
            requireLegacy(item)
            val row = raw.getJSONObject(index)
            check(row.get("id") == item.id && row.get("dbName") == item.dbName)
            if (row.has("tree")) check(row.get("tree") == item.tree?.toString())
            if (item.tree != null) {
                check(!folders.failed(item.id))
                folders.verify(item)
                val external = folders.read(item.tree)
                check(external.id == item.id)
                ids.addAll(external.plan.ids)
            }
            val source = file(item)
            check(source.isFile && source.length() > 0 && !java.nio.file.Files.isSymbolicLink(source.toPath()))
            // 默认库由系统提供路径，用户 0 的应用目录可能有系统别名。仅在受信根内核对真实路径。
            if (item.dbName == "library.sqlite") {
                check(item.id == "default" &&
                    source.canonicalFile == File(context.dataDir.canonicalFile, "databases/library.sqlite"))
            } else {
                check(source.name == "library.sqlite" && source.canonicalFile.startsWith(home) &&
                    source.canonicalFile == source.absoluteFile)
            }
            if (item.id == active.id) continue
            SQLiteDatabase.openDatabase(source.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                ids.addAll(db.localAssetIds())
            }
        }
        return ids
    }
    private fun checkOriginals(item: Entry) {
        if (item.tree == null) return
        val store = PrivateAssets(context.noBackupFilesDir)
        Db(context, item.dbName).use { db ->
            val snapshot = checkNotNull(db.getKv("library_snapshot")) { "本机资料库快照缺失，原目录未更改。" }
            check(PortableLibrary.cardAssets(snapshot).all(store::verified)) {
                "本机缺少私有附件或附件已损坏，请从含原件的备份恢复。原目录未更改。"
            }
        }
    }
    @Synchronized
    fun selected(tree: Uri, action: String, name: String): JSONObject {
        val list = loadEntries()
        if (action == "bind") {
            val item = activeEntry()
            requireLegacy(item)
            val label = checkedLabel(name)
            if (item.tree == tree) {
                if (item.name != label) {
                    saveEntries(list.map { if (it.id == item.id) it.copy(name = label) else it }, item.id)
                }
                return listJson()
            }
            checkIndependent(tree, list.filterNot { it.id == item.id })
            folders.grant(tree)
            val next = item.copy(tree = tree, name = label)
            try {
                Db(context,item.dbName).use { folders.rebind(item, tree, it) }
                saveEntries(list.map { if (it.id == item.id) next else it },item.id)
                item.tree?.let { folders.release(it) }
            } catch (e: Exception) { folders.release(tree); throw e }
            return listJson()
        }
        if (action == "open") {
            val index = folders.locate(tree, list)
            if (index < 0) {
                checkIndependent(tree, list)
                val source = folders.read(tree)
                check(list.none { it.id == source.id }) { "同一资料库已登记，请打开原目录。副本请用独立导入。" }
                val store = PrivateAssets(context.noBackupFilesDir)
                check(source.plan.ids.all(store::verified)) {
                    "本机缺少该库的私有附件，请导入含附件的安卓备份。原目录未更改。"
                }
                folders.grant(tree)
                val created = try {
                    create(source.plan.name, activate = false, tree = tree, existing = source) {
                        it.restoreOffline(source.plan)
                    }
                } catch (e: Exception) {
                    folders.release(tree)
                    throw e
                }
                return listJson().put("createdId", created.id)
            }
            val item = list[index]
            requireLegacy(item)
            check(file(item).isFile && file(item).length() > 0) { "本机资料库不存在。" }
            checkOriginals(item)
            if (item.tree != tree) checkIndependent(tree, list.filterNot { it.id == item.id })
            folders.grant(tree)
            list[index] = item.copy(detached = false, tree = tree)
            saveEntries(list, activeEntry().id)
            if (item.tree != null && item.tree != tree) folders.release(item.tree)
            return listJson().put("createdId", item.id)
        }
        require(action == "create")
        val entry = createInFolder(tree, name)
        return listJson().put("createdId", entry.id)
    }
    @Synchronized
    fun createInFolder(tree: Uri, name: String, initialize: (Db) -> Unit = {}): Entry {
        checkedLabel(name)
        checkIndependent(tree, loadEntries())
        folders.checkEmpty(tree)
        folders.grant(tree)
        return try {
            create(name, activate = false, tree = tree, initialize = initialize)
        } catch (error: Exception) {
            folders.release(tree)
            throw error
        }
    }
    private fun checkIndependent(tree: Uri, list: List<Entry>) {
        val path = android.provider.DocumentsContract.getTreeDocumentId(tree).trimEnd('/') + "/"
        for (item in list) {
            val other = item.tree ?: continue
            val existing = android.provider.DocumentsContract.getTreeDocumentId(other).trimEnd('/') + "/"
            require(!path.startsWith(existing) && !existing.startsWith(path)) { "资料库目录重复或相互嵌套。" }
        }
    }
    @Synchronized
    fun publish(db: Db) {
        val item = activeEntry()
        if (item.tree == null) return
        check(item.dbName == db.databaseName)
        folders.write(item, db)
    }
    @Synchronized
    fun create(rawName: String, path: String = UUID.randomUUID().toString(), activate: Boolean = true,
               tree: Uri? = null, existing: FolderStore.Existing? = null, initialize: (Db) -> Unit = {}): Entry {
        val name = checkedLabel(rawName)
        val list = loadEntries()
        val target = destination(path, list)
        val entry = Entry(existing?.id ?: UUID.randomUUID().toString(), name, target.path, tree = tree)
        check(target.createNewFile()) { "资料库路径已被占用。" }
        try {
            Db(context, entry.dbName).use {
                initialize(it)
                it.loadSnapshot()
                if (existing != null) folders.register(checkNotNull(tree), existing, it)
                else if (tree != null) folders.write(entry, it)
            }
        } catch (e: Exception) {
            // 仅回收本次独占创建、尚未登记的库。
            SQLiteDatabase.deleteDatabase(target)
            throw e
        }
        list.add(entry)
        saveEntries(list, if (activate) entry.id else activeEntry().id)
        return entry
    }
    @Synchronized
    fun manage(action: String, id: String, value: String, allowActiveMove: Boolean = false): JSONObject {
        if (action == "create") {
            val entry = create(value, id, false)
            return listJson().put("createdId", entry.id)
        }
        val list = loadEntries()
        val index = list.indexOfFirst { it.id == id }
        require(index >= 0) { "目标资料库不存在。" }
        val item = list[index]
        val active = activeEntry().id
        requireLegacy(item)
        val source = file(item)
        require(source.isFile && source.length() > 0) { "资料库文件不存在。" }
        if (action == "identity") {
            val shared = SQLiteDatabase.openDatabase(source.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.readKv("desktop_restore")?.let { JSONObject(it).optJSONObject("route")?.optString("sharedId") }
                    ?.takeIf { it.isNotBlank() }
                    ?: db.readKv("shared_identity")?.trim().orEmpty()
            }
            val identity = shared.ifBlank {
                if (id != "default") id else prefs.getString("defaultIdentity", null) ?: UUID.randomUUID().toString().also {
                    check(prefs.edit().putString("defaultIdentity", it).commit()) { "无法保存资料库 ID。" }
                }
            }
            return JSONObject().put("id", identity)
        }
        if (action == "retry") {
            check(item.tree != null)
            Db(context, item.dbName).use { folders.write(item, it) }
            return listJson()
        }
        require(id != active || (allowActiveMove && action == "move")) { "请先切换到其他资料库。" }
        when (action) {
            "attach" -> {
                require(item.detached)
                folders.verify(item)
                checkOriginals(item)
                list[index] = item.copy(detached = false)
            }
            "detach" -> {
                require(!item.detached)
                list[index] = item.copy(detached = true)
            }
            "move" -> {
                require(!item.detached)
                val journal = File(source.path + "-journal")
                check(listOf("-wal", "-shm").none { File(source.path + it).exists() } &&
                    (!journal.exists() || clearedJournal(journal))) {
                    "资料库仍在使用，请关闭后重试。"
                }
                val target = destination(value, list)
                val pending = JSONObject().put("id", id).put("target", target.path)
                check(prefs.edit().putString("pendingMove", pending.toString()).commit()) { "无法保存移动记录。" }
                check(!target.exists() && source.renameTo(target)) { "移动失败，原文件已保留。" }
                if (clearedJournal(journal)) journal.delete()
                list[index] = item.copy(dbName = target.path, tree = null)
                saveEntries(list, active)
                item.tree?.let {
                    folders.discard(item)
                    folders.release(it)
                }
                return listJson()
            }
            else -> error("无效的资料库操作。")
        }
        saveEntries(list, active)
        return listJson()
    }
    // 切换既有库时不能调用 loadSnapshot()，它会给缺少快照的数据库补写空库。
    private fun checkTarget(source: File) {
        try {
            // 只读检查，禁止默认损坏处理器删除原文件。
            SQLiteDatabase.openDatabase(source.path, null, SQLiteDatabase.OPEN_READONLY) { _ -> }.use { db ->
                val root = JSONObject(checkNotNull(db.readKv("library_snapshot")))
                val cards = root.getJSONArray("cards")
                val ids = hashSetOf<String>()
                for (i in 0 until cards.length()) {
                    val card = cards.getJSONObject(i)
                    val id = card.get("id")
                    check(id is String && id.isNotBlank() && ids.add(id))
                    if (card.has("tags")) card.getJSONArray("tags")
                }
                for (key in listOf("folders", "systemFolders", "decks", "relations", "prerequisites", "logs", "readingLogs", "offlineTrash")) {
                    if (root.has(key)) {
                        val rows = root.getJSONArray(key)
                        for (i in 0 until rows.length()) rows.getJSONObject(i)
                    }
                }
                if (root.has("deckSettings")) root.getJSONObject("deckSettings")
            }
        } catch (e: Exception) {
            throw IllegalStateException("目标资料库快照无法读取，未切换资料库。", e)
        }
    }
    // Rust 已打开并验证目标库。不能用旧 Db 再打开一遍 Schema 48。
    @Synchronized
    fun selectMounted(previous: String, target: Entry) {
        val list = loadEntries()
        check(prefs.getString("activeId", null) == previous) { "资料库已切换，请重新打开。" }
        val current = list.singleOrNull { it.id == previous && !it.detached }
        check(current?.mountedV48 == true) { "当前资料库未登记为 V48 挂载库。" }
        check(target.mountedV48 && !target.detached && list.singleOrNull { it.id == target.id } == target) {
            "目标资料库未登记为 V48 挂载库或登记已变更。"
        }
        saveEntries(list, target.id)
    }
    private fun mountedItems(previous: String): String {
        check(prefs.getString("activeId", null) == previous) { "资料库已切换，请重新打开。" }
        check(!prefs.contains("pendingMove")) { "资料库移动尚未完成。" }
        return checkNotNull(prefs.getString("items", null)) { "资料库登记缺失。" }
    }
    @Synchronized
    fun registerMounted(previous: String, id: String, name: String, dir: File): Entry {
        val dbName = "$id.sqlite"
        val next = MountedRegistry.prepareNew(mountedItems(previous), previous, id, name, dbName)
        MountedRegistry.checkDirectory(context.filesDir, id, dir)
        val entry = Entry(id, next.getString("name"), dbName, mountedV48 = true)
        saveEntries(next.getJSONArray("items"), previous)
        return entry
    }
    @Synchronized
    fun mountedEntries(): List<Entry> = loadEntries().filter { it.mountedV48 }
    @Synchronized
    fun mountedCreate(previous: String, id: String, name: String, initialize: (File) -> Unit): Entry {
        val rows = JSONArray(mountedItems(previous))
        return MountedRegistry.create(rows, previous, id, name, context.filesDir, initialize) { saveEntries(it, previous) }
    }
    @Synchronized
    fun mountedDetach(previous: String, id: String) {
        val rows = JSONArray(mountedItems(previous))
        MountedRegistry.detach(rows, previous, id) { saveEntries(rows, previous) }
    }
    @Synchronized
    fun mountedAttach(id: String): Entry {
        val active = activeEntry().id
        val rows = JSONArray(mountedItems(active))
        return MountedRegistry.attach(rows, active, id, context.filesDir) { saveEntries(rows, active) }
    }
    @Synchronized
    fun mountedDelete(id: String): Entry {
        val active = activeEntry()
        val rows = JSONArray(mountedItems(active.id))
        MountedRegistry.remove(rows, active.id, id, context.filesDir) { saveEntries(rows, active.id) }
        return active
    }
    @Synchronized
    fun renameMounted(previous: String, id: String, name: String): Entry {
        val rows = JSONArray(mountedItems(previous))
        val updated = MountedRegistry.rename(rows, previous, id, checkedLabel(name)) {
            saveEntries(rows, previous)
        }
        return updated
    }
    @Synchronized
    fun switchTo(id: String): Entry {
        val list = loadEntries()
        val target = list.firstOrNull { !it.detached && it.id == id } ?: error("目标资料库不存在。")
        requireLegacy(target)
        check(file(target).isFile && file(target).length() > 0) { "资料库文件不存在。" }
        folders.verify(target)
        checkTarget(file(target))
        checkOriginals(target)
        Db(context, target.dbName).use { it.readableDatabase }
        saveEntries(list, target.id)
        return target
    }
    @Synchronized
    fun rename(id: String, rawName: String): Entry {
        val name = checkedLabel(rawName)
        val list = loadEntries()
        val idx = list.indexOfFirst { it.id == id }
        require(idx >= 0) { "目标资料库不存在。" }
        require(!list[idx].detached)
        requireLegacy(list[idx])
        val updated = list[idx].copy(name = name)
        if (updated.tree != null && file(updated).isFile) Db(context, updated.dbName).use { folders.write(updated, it) }
        list[idx] = updated
        saveEntries(list, activeEntry().id)
        return updated
    }
    @Synchronized
    fun delete(id: String): Entry {
        val list = loadEntries()
        val active = activeEntry()
        require(id != active.id) { "请先切换到其他资料库。" }
        val item = list.firstOrNull { it.id == id && !it.detached } ?: error("目标资料库不存在。")
        requireLegacy(item)
        require(item.tree == null) { "系统文件夹资料库请使用从列表移除。" }
        check(SQLiteDatabase.deleteDatabase(file(item))) { "删除资料库失败。" }
        list.remove(item)
        saveEntries(list, active.id)
        return active
    }
}
