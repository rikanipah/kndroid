package com.incremental.reading

import android.app.Activity
import android.content.Intent
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract as Docs
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.security.MessageDigest
import java.io.ByteArrayOutputStream
import java.util.UUID

/** 只接受用户在系统选择器授予的目录。网页仅持有一次性票据，不能自行指定 URI。 */
internal class FolderPicker(private val host: Activity, private val view: WebView, private val page: LibraryPage, private val libraries: LibraryRegistry) {
    companion object { const val REQUEST = 8421 }
    private var pending = false
    @Volatile private var picked: Pair<String, Uri>? = null

    @JavascriptInterface
    fun choose() = host.runOnUiThread {
        if (pending || view.url != CardImages.PAGE) return@runOnUiThread
        if (!page.alone()) {
            view.evaluateJavascript("window.__knFolderChosen?.({error:'请先关闭其他资料库窗口。'})", null)
            return@runOnUiThread
        }
        pending = true
        try {
            host.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            }, REQUEST)
        } catch (_: Exception) { finish(null, "系统文件夹选择器不可用。") }
    }

    @Synchronized fun finish(uri: Uri?, message: String = "") {
        if (!pending) return
        pending = false
        if (view.url != CardImages.PAGE) return
        val data = JSONObject().put("error", message)
        if (!page.alone()) data.put("error", "请先关闭其他资料库窗口。")
        else if (uri != null) {
            if (!Docs.isTreeUri(uri) || uri.authority != "com.android.externalstorage.documents") {
                data.put("error", "请选择设备存储或存储卡中的本地目录。")
            } else {
                val key = UUID.randomUUID().toString()
                picked = key to uri
                data.put("ticket", key).put("path", FolderStore.path(uri))
            }
        }
        view.evaluateJavascript("window.__knFolderChosen?.($data)", null)
    }

    @JavascriptInterface
    fun applySelection(key: String, action: String, name: String): String = page.access {
        try {
            check(page.alone())
            libraries.selected(take(key), action, name).toString()
        } catch (e: Exception) {
            val reason = if (e is IllegalArgumentException || e is IllegalStateException) e.message else null
            JSONObject().put("error", reason ?: "无法读写该文件夹，请检查权限和剩余空间。").toString()
        }
    }

    @JavascriptInterface
    fun show(id: String) = host.runOnUiThread {
        if (view.url != CardImages.PAGE || !page.alone()) return@runOnUiThread
        try {
            val tree = checkNotNull(libraries.treeFor(id))
            val document = Docs.buildDocumentUriUsingTree(tree, Docs.getTreeDocumentId(tree))
            host.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(document, Docs.Document.MIME_TYPE_DIR)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) {
            android.widget.Toast.makeText(host, "无法打开该目录，请检查文件管理器及授权。", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    @Synchronized fun take(key: String): Uri {
        val grant = picked
        check(grant != null && grant.first == key) { "请重新选择文件夹。" }
        picked = null
        return grant.second
    }
}

/** 目录只保存离线内容快照，绝不复制含有设备口令和同步授权的 SQLite。 */
internal class FolderStore(private val context: Context) {
    private val resolver get() = context.contentResolver
    private val prefs = context.getSharedPreferences("kn_folder_state", Context.MODE_PRIVATE)
    private val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    companion object {
        fun path(tree: Uri) = Docs.getTreeDocumentId(tree).replaceFirst("primary:", "设备存储/").replaceFirst(":", "/")
    }

    private fun children(tree: Uri): Map<String, Uri> {
        val query = Docs.buildChildDocumentsUriUsingTree(tree, Docs.getTreeDocumentId(tree))
        val result = mutableMapOf<String, Uri>()
        val columns = arrayOf(Docs.Document.COLUMN_DOCUMENT_ID, Docs.Document.COLUMN_DISPLAY_NAME)
        checkNotNull(resolver.query(query, columns, null, null, null)).use { rows ->
            while (rows.moveToNext()) {
                val name = rows.getString(1)
                check(name !in result) { "目录中存在重名文件。" }
                result[name] = Docs.buildDocumentUriUsingTree(tree, rows.getString(0))
            }
        }
        return result
    }

    fun grant(tree: Uri) = resolver.takePersistableUriPermission(tree, flags)

    fun release(tree: Uri) {
        runCatching { resolver.releasePersistableUriPermission(tree, flags) }
    }

    // 目录被改名后，可以用本机登记的文件名和摘要重新定位。绝不执行或导入未知目录里的内容。
    fun locate(tree: Uri, list: List<LibraryRegistry.Entry>): Int {
        val files = children(tree)
        val matches = list.indices.filter { i ->
            val entry = list[i]
            val raw = prefs.getString(entry.id, null)
            entry.tree != null && raw != null && JSONObject(raw).getString("name") in files
        }
        if (matches.isEmpty()) return -1
        require(matches.size == 1) { "目录内包含多份资料库，无法确定要打开哪一份。" }
        val index = matches.single()
        val old = checkNotNull(list[index].tree)
        if (old != tree) {
            // 原路径仍可读时，不能把同一资料库的普通副本误当成移动后的真库。
            val doc = Docs.buildDocumentUriUsingTree(old, Docs.getTreeDocumentId(old))
            val present = resolver.query(doc, arrayOf(Docs.Document.COLUMN_DOCUMENT_ID), null, null, null)
                ?.use { it.moveToFirst() }
            check(present == false) { "无法确认旧目录已移走，请检查原目录及访问授权。" }
        }
        verifyFile(list[index], tree)
        return index
    }

    data class Existing(val id: String, val plan: PortableLibrary.Plan, val file: String, val hash: String)

    fun read(tree: Uri): Existing {
        val candidates = children(tree).filterKeys { Regex("KN-[0-9a-f-]{36}[.](?:kn|knlib)").matches(it) }
        check(candidates.size == 1) { "请选择只含一份 KN 工作库的目录。备份文件请用「导入为独立新库」。" }
        val (name, uri) = candidates.entries.single()
        val output = ByteArrayOutputStream()
        val digest = checkNotNull(resolver.openInputStream(uri)).use {
            PortableLibrary.copy(it, output, PortableLibrary.FOLDER_MAX)
        }
        val doc = try {
            PortableLibrary.readDirectory(output.toByteArray())
        } catch (_: StackOverflowError) {
            error("资料库层级异常，未打开。")
        } catch (_: Exception) {
            error("无法识别该资料库或内容校验失败，原件已保留。")
        }
        require(UUID.fromString(doc.id).toString() == doc.id) { "资料库编号不合法。" }
        return Existing(doc.id, doc.data, name, digest)
    }

    fun register(tree: Uri, source: Existing, db: Db) {
        expect(children(tree), source.file, source.hash)
        // 从旧格式或不同 JSON 排版打开时，只有业务内容实际变化才替换原文件。
        val normalized = PortableLibrary.directory(source.id, source.plan.name, db.loadSnapshot(), db.exportReviews())
        val saved = JSONObject().put("name", source.file).put("hash", source.hash).put("local", hash(normalized))
        check(prefs.edit().putString(source.id, saved.toString()).remove("dirty-" + source.id).commit())
    }

    fun checkEmpty(tree: Uri) {
        check(children(tree).isEmpty()) { "请选择空文件夹，已有文件不会被覆盖。" }
    }

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun digest(uri: Uri): String {
        val md = MessageDigest.getInstance("SHA-256")
        checkNotNull(resolver.openInputStream(uri)).use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun expect(files: Map<String, Uri>, name: String, expected: String): Uri {
        val file = files[name]
        check(file != null && digest(file) == expected) { "目录文件已被更改或移除，已保留应用内数据。" }
        return file
    }

    private fun requireGrant(tree: Uri) {
        check(resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission }) {
            "目录授权已失效，请重新选择原目录并授权。应用内数据已保留。"
        }
    }

    fun verify(entry: LibraryRegistry.Entry) {
        val tree = entry.tree ?: return
        requireGrant(tree)
        verifyFile(entry, tree)
    }

    private fun verifyFile(entry: LibraryRegistry.Entry, tree: Uri) {
        val state = JSONObject(checkNotNull(prefs.getString(entry.id, null)))
        expect(children(tree), state.getString("name"), state.getString("hash"))
    }

    fun failed(id: String) = prefs.getBoolean("dirty-$id", false)

    fun write(entry: LibraryRegistry.Entry, db: Db) {
        val tree = entry.tree ?: return
        try {
            requireGrant(tree)
            val bytes = PortableLibrary.directory(entry.id, entry.name, db.loadSnapshot(), db.exportReviews())
            publish(entry, tree, bytes)
        } catch (e: Exception) {
            prefs.edit().putBoolean("dirty-" + entry.id, true).apply()
            throw e
        }
    }

    fun rebind(entry: LibraryRegistry.Entry, tree: Uri, db: Db) {
        if (entry.tree == tree) {
            write(entry, db)
            return
        }
        val previous = prefs.getString(entry.id, null)?.let { JSONObject(it) }
        requireGrant(tree)
        val bytes = PortableLibrary.directory(entry.id, entry.name, db.loadSnapshot(), db.exportReviews())
        val sum = hash(bytes)
        val files = children(tree)
        check(files.isEmpty()) { "请选择空文件夹。" }
        val name = "KN-" + UUID.randomUUID() + ".kn"
        val root = Docs.buildDocumentUriUsingTree(tree, Docs.getTreeDocumentId(tree))
        val next = checkNotNull(Docs.createDocument(resolver, root, "application/octet-stream", name))
        try {
            checkNotNull(resolver.openOutputStream(next, "w")).use { it.write(bytes) }
            requireGrant(tree)
            val current = children(tree)
            check(digest(next) == sum && current[name] == next) { "资料库文件校验失败。" }
        } catch (failure: Exception) {
            runCatching { Docs.deleteDocument(resolver, next) }
            throw failure
        }
        val saved = JSONObject().put("name", name).put("hash", sum).put("local", sum)
        check(prefs.edit().putString(entry.id, saved.toString()).remove("dirty-" + entry.id).commit()) {
            runCatching { Docs.deleteDocument(resolver, next) }
            "无法保存资料库路径。"
        }
        if (entry.tree != null && previous != null) runCatching {
            val oldFiles = children(entry.tree)
            val old = expect(oldFiles, previous.getString("name"), previous.getString("hash"))
            Docs.deleteDocument(resolver, old)
        }
    }

    fun discard(entry: LibraryRegistry.Entry) {
        val tree = entry.tree ?: return
        runCatching {
            requireGrant(tree)
            val old = prefs.getString(entry.id, null)?.let { JSONObject(it) } ?: return@runCatching
            val files = children(tree)
            val previous = expect(files, old.getString("name"), old.getString("hash"))
            Docs.deleteDocument(resolver, previous)
        }
        prefs.edit().remove(entry.id).remove("dirty-" + entry.id).apply()
    }

    private fun publish(entry: LibraryRegistry.Entry, tree: Uri, bytes: ByteArray) {
        val sum = hash(bytes)
        val old = prefs.getString(entry.id, null)?.let { JSONObject(it) }
        val unchanged = old != null && old.optString("local", old.getString("hash")) == sum
        val files = children(tree)
        if (old == null) check(files.isEmpty()) { "请选择空文件夹。" }
        else {
            expect(files, old.getString("name"), old.getString("hash"))
            if (unchanged) {
                if (failed(entry.id)) prefs.edit().remove("dirty-" + entry.id).apply()
                return
            }
        }
        check(prefs.edit().putBoolean("dirty-" + entry.id, true).commit())
        // 先写独立的新文件并回读校验。登记完成后，只回收应用生成且未被外部更改的上一份。
        val name = "KN-" + UUID.randomUUID() + ".kn"
        val root = Docs.buildDocumentUriUsingTree(tree, Docs.getTreeDocumentId(tree))
        val next = checkNotNull(Docs.createDocument(resolver, root, "application/octet-stream", name))
        check(next !in files.values)
        try {
            checkNotNull(resolver.openOutputStream(next, "w")).use { it.write(bytes) }
            requireGrant(tree)
            val current = children(tree)
            check(digest(next) == sum && current[name] == next) { "资料库文件校验失败。" }
            if (old != null) expect(current, old.getString("name"), old.getString("hash"))
            else check(current.size == 1) { "目录内容已变化，未登记新库。" }
        } catch (failure: Exception) {
            runCatching { Docs.deleteDocument(resolver, next) }
            throw failure
        }
        val saved = JSONObject().put("name", name).put("hash", sum)
        check(prefs.edit().putString(entry.id, saved.toString()).remove("dirty-" + entry.id).commit())
        if (old != null) runCatching {
            val previous = expect(files, old.getString("name"), old.getString("hash"))
            Docs.deleteDocument(resolver, previous)
        }
    }
}
