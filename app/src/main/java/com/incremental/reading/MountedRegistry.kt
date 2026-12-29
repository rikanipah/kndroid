package com.incremental.reading

import android.net.Uri
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import org.json.JSONArray
import org.json.JSONObject

internal object MountedRegistry {
    private val mountedId = Regex("[a-zA-Z0-9_-]+")

    fun encode(list: List<LibraryRegistry.Entry>): JSONArray {
        val arr = JSONArray()
        for (item in list) {
            arr.put(JSONObject().put("id", item.id).put("name", item.name).put("dbName", item.dbName).put("detached", item.detached)
                .put("tree", item.tree?.toString()).put("mountedV48", item.mountedV48))
        }
        return arr
    }

    internal fun requireAlone(alone: Boolean) {
        check(alone) { "请先关闭其他资料库窗口。" }
    }

    fun checkDirectory(files: File, id: String, dir: File) {
        require(dir == stableDir(files, id)) { "挂载库目录无效。" }
        for (name in listOf("library.sqlite", "history.sqlite")) {
            val path = File(dir, name).toPath()
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            require(attrs.isRegularFile && attrs.size() > 0) {
                "挂载库文件缺失或无效：$name"
            }
        }
    }

    private fun stableDir(files: File, id: String): File {
        require(id.matches(mountedId)) { "挂载库 ID 无效。" }
        val root = File(files, "kn-v48-live")
        val expected = File(root, id)
        require(Files.isDirectory(files.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            Files.isDirectory(expected.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            expected.canonicalFile == File(files.canonicalFile, "kn-v48-live/$id")) { "挂载库目录无效。" }
        return expected
    }

    internal fun deleteTree(dir: File) {
        val path = dir.toPath()
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(d: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(d)
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun rename(rows: JSONArray, previous: String, id: String, name: String, save: () -> Unit): LibraryRegistry.Entry {
        val entries = mutableListOf<LibraryRegistry.Entry>()
        read(rows, entries)
        check(entries.size == rows.length()) { "资料库登记不完整。" }
        val updated = updated(entries, previous, id, name)
        val index = entries.indexOfFirst { it.id == id }
        if (updated != entries[index]) {
            rows.getJSONObject(index).put("name", updated.name)
            save()
        }
        return updated
    }

    fun read(rows: JSONArray, out: MutableList<LibraryRegistry.Entry>) {
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val id = row.optString("id").trim()
            val name = row.optString("name").trim()
            val dbName = row.optString("dbName").trim()
            if (id.isEmpty() || name.isEmpty() || dbName.isEmpty()) continue
            val tree = row.optString("tree").takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            out.add(LibraryRegistry.Entry(id, name, dbName, row.optBoolean("detached"), tree,
                mountedV48 = row.opt("mountedV48") == true))
        }
    }

    fun updated(entries: List<LibraryRegistry.Entry>, previous: String, id: String, name: String): LibraryRegistry.Entry {
        fun registered(key: String) = checkNotNull(entries.singleOrNull { it.id == key }
            ?.takeIf { it.mountedV48 && !it.detached }) { "资料库未登记为可用的 V48 挂载库。" }
        registered(previous)
        val target = registered(id)
        if (target.name == name) return target
        return target.copy(name = uniqueName(entries, id, name))
    }

    internal fun prepareNew(raw: String, previous: String, id: String, name: String, dbName: String): JSONObject =
        prepareNew(JSONArray(raw), previous, id, name, dbName, null)

    private fun prepareNew(rows: JSONArray, previous: String?, id: String, name: String, dbName: String,
                           unique: ((List<LibraryRegistry.Entry>, String, String) -> String)?): JSONObject {
        require(id.matches(mountedId)) { "挂载库 ID 无效。" }
        require(dbName.isNotBlank() && dbName == dbName.trim() && dbName.none { it.isISOControl() }) {
            "资料库文件名无效。"
        }
        val ids = hashSetOf<String>()
        val databases = hashSetOf<String>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            for (key in listOf("id", "name", "dbName")) {
                val value = row.opt(key)
                check(value is String && value.isNotBlank()) { "资料库登记不完整。" }
            }
            check(ids.add(row.getString("id").trim()) && databases.add(row.getString("dbName").trim())) {
                "资料库登记存在重复 ID 或文件名。"
            }
            for (key in listOf("detached", "mountedV48")) {
                check(!row.has(key) || row.opt(key) is Boolean) { "资料库登记标记无效。" }
            }
        }
        val entries = mutableListOf<LibraryRegistry.Entry>()
        read(rows, entries)
        check(previous == null || entries.any { it.id == previous && it.mountedV48 && !it.detached }) { "当前库不是已登记的挂载库。" }
        require(id !in ids && dbName !in databases) { "新资料库 ID 或文件名已被占用。" }
        val label = unique?.invoke(entries, id, name) ?: uniqueName(entries, id, name)
        // 原行不重建，保留未知字段。活动库与持久化由调用方负责。
        rows.put(JSONObject().put("id", id).put("name", label).put("dbName", dbName)
            .put("detached", false).put("mountedV48", true))
        return JSONObject().put("items", rows).put("createdId", id).put("name", label)
    }

    /** 在新 UUID 目录初始化空白 Schema 48 库；初始化、校验或落盘失败时回收本次创建的半成品目录。 */
    internal fun create(rows: JSONArray, previous: String?, id: String, name: String, files: File,
                        initialize: (File) -> Unit, unique: ((List<LibraryRegistry.Entry>, String, String) -> String)? = null,
                        save: (JSONArray) -> Unit): LibraryRegistry.Entry {
        val next = prepareNew(JSONArray(rows.toString()), previous, id, name, "$id.sqlite", unique)
        return initializeNew(next, files, id, initialize, save)
    }

    // PC 是唯一迁入来源。保留旧登记以便回退，不打开旧 SQLite，也不合并旧卡片。
    /** 只检查状态，不创建或改写登记。返回已核验的活动登记，旧库与未登记状态分开处理。 */
    @Synchronized
    fun validateStartup(raw: String?, active: String?, files: File): LibraryRegistry.Entry? {
        val rows = if (raw == null) JSONArray() else JSONArray(raw)
        val entries = mutableListOf<LibraryRegistry.Entry>()
        read(rows, entries)
        check(entries.size == rows.length() && entries.distinctBy { it.id }.size == entries.size &&
            entries.distinctBy { it.dbName }.size == entries.size) { "资料库登记不完整或重复。" }
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            for (key in listOf("id", "name", "dbName")) {
                check(row.opt(key).let { it is String && it.isNotBlank() }) { "资料库登记不完整。" }
            }
            for (key in listOf("mountedV48", "detached")) {
                check(!row.has(key) || row.opt(key) is Boolean) { "资料库登记标记无效。" }
            }
        }
        check((raw == null) == (active == null)) { "当前资料库登记无效。" }
        if (raw == null) return null
        val current = checkNotNull(entries.singleOrNull { it.id == active && !it.detached }) { "当前资料库登记无效。" }
        if (!current.mountedV48) return current
        check(current.tree == null) { "挂载库目录无效。" }
        checkDirectory(files, current.id, stableDir(files, current.id))
        return current
    }

    @Synchronized
    fun startup(raw: String?, active: String?, files: File, initialize: (File) -> Unit,
                allowCreate: (LibraryRegistry.Entry?) -> Boolean,
                save: (JSONArray, String) -> Unit): LibraryRegistry.Entry {
        val existing = validateStartup(raw, active, files)
        if (existing?.mountedV48 == true) return existing
        check(allowCreate(existing)) { "已有旧资料库须先备份并确认迁移，不能静默新建挂载库。" }
        val rows = if (raw == null) JSONArray() else JSONArray(raw)
        val id = java.util.UUID.randomUUID().toString()
        val next = prepareNew(rows, null, id, "默认资料库", "$id.sqlite", null)
        return initializeNew(next, files, id, initialize) { save(it, id) }
    }

    private fun initializeNew(next: JSONObject, files: File, id: String, initialize: (File) -> Unit,
                              save: (JSONArray) -> Unit): LibraryRegistry.Entry {
        val root = File(files, "kn-v48-live")
        val dir = File(root, id)
        var created = false
        try {
            require(id.matches(mountedId)) { "挂载库 ID 无效。" }
            require(Files.isDirectory(files.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                (Files.notExists(root.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                    Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS))) { "挂载库目录无效。" }
            check(root.isDirectory || root.mkdirs()) { "无法创建挂载库目录。" }
            require(Files.notExists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) { "挂载库目录已存在。" }
            check(dir.mkdir()) { "无法创建挂载库目录。" }
            created = true
            initialize(dir)
            checkDirectory(files, id, dir)
        } catch (e: Exception) {
            if (created) deleteTree(dir)
            throw e
        }
        val items = next.getJSONArray("items")
        try {
            save(items)
        } catch (e: Exception) {
            deleteTree(dir)
            throw e
        }
        return LibraryRegistry.Entry(id, next.getString("name"), "$id.sqlite", mountedV48 = true)
    }

    internal fun detach(rows: JSONArray, activeId: String, id: String, save: () -> Unit): LibraryRegistry.Entry {
        val entries = mutableListOf<LibraryRegistry.Entry>()
        read(rows, entries)
        check(entries.size == rows.length()) { "资料库登记不完整。" }
        require(id != activeId) { "请先切换到其他资料库。" }
        val index = entries.indexOfFirst { it.id == id }
        require(index >= 0) { "目标资料库不存在。" }
        val target = entries[index]
        require(target.mountedV48 && !target.detached && target.tree == null) { "目标资料库不存在。" }
        rows.getJSONObject(index).put("detached", true)
        save()
        return target.copy(detached = true)
    }

    internal fun attach(rows: JSONArray, activeId: String, id: String, files: File, save: () -> Unit): LibraryRegistry.Entry {
        val entries = mutableListOf<LibraryRegistry.Entry>()
        read(rows, entries)
        check(entries.size == rows.length()) { "资料库登记不完整。" }
        require(id != activeId) { "请先切换到其他资料库。" }
        val index = entries.indexOfFirst { it.id == id }
        require(index >= 0) { "目标资料库不存在。" }
        val target = entries[index]
        require(target.mountedV48 && target.detached && target.tree == null) { "目标资料库不存在。" }
        checkDirectory(files, id, stableDir(files, id))
        rows.getJSONObject(index).put("detached", false)
        save()
        return target.copy(detached = false)
    }

    internal fun remove(rows: JSONArray, activeId: String, id: String, files: File, save: () -> Unit): LibraryRegistry.Entry {
        val entries = mutableListOf<LibraryRegistry.Entry>()
        read(rows, entries)
        check(entries.size == rows.length()) { "资料库登记不完整。" }
        require(id != activeId) { "请先切换到其他资料库。" }
        val index = entries.indexOfFirst { it.id == id && !it.detached }
        require(index >= 0) { "目标资料库不存在。" }
        val target = entries[index]
        require(target.mountedV48) { "目标资料库不存在。" }
        require(target.tree == null) { "系统文件夹资料库请使用从列表移除。" }
        val dir = stableDir(files, id)
        require(dir.canonicalFile.parentFile == File(files.canonicalFile, "kn-v48-live")) { "挂载库目录无效。" }
        deleteTree(dir)
        rows.remove(index)
        save()
        return target
    }

    private fun checkedLabel(input: String): String = input.trim().also {
        require(it.length in 1..80 && input.none { c -> c.isISOControl() }) { "资料库名称应为 1 至 80 个字符。" }
    }

    private fun uniqueName(entries: List<LibraryRegistry.Entry>, id: String, name: String): String {
        val desired = checkedLabel(name)
        val existing = JSONArray()
        for (entry in entries) {
            if (!entry.detached && entry.id != id) existing.put(entry.name)
        }
        val args = JSONObject().put("desired", desired).put("existing", existing).put("maxLength", 80)
        return checkedLabel(CoreNative.callDomain("uniqueName", args) as String)
    }
}
