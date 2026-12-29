package com.incremental.reading

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract as Docs
import android.provider.OpenableColumns
import java.io.File

internal object MountedBackupSink {
    fun checkDestination(context: Context, uri: Uri, tree: Uri?) {
        require(uri.scheme == "content")
        val column = OpenableColumns.DISPLAY_NAME
        val name = context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use {
            if (it.moveToFirst()) {
                val idx = it.getColumnIndex(column)
                if (idx >= 0 && !it.isNull(idx)) it.getString(idx) else null
            } else null
        }
        // 仅比较系统本地卷的文档 ID，云端提供方的 ID 不代表本地路径。
        val id = if (!Docs.isDocumentUri(context, uri)) null else when (uri.authority) {
            "com.android.externalstorage.documents" -> Docs.getDocumentId(uri)
            "com.android.providers.downloads.documents" -> {
                val raw = Docs.getDocumentId(uri)
                val base = listOf(
                    "raw:${Environment.getExternalStorageDirectory().absolutePath}/",
                    "raw:/sdcard/"
                ).firstOrNull { raw.startsWith(it, ignoreCase = true) }
                base?.let { "primary:" + raw.drop(it.length) }
            }
            else -> null
        }
        BackupTarget.checkDestination(tree?.let { Docs.getTreeDocumentId(it) }, id, name)
    }

    fun write(context: Context, uri: Uri, tree: Uri?, source: File, beforeOpen: () -> Unit = {}) {
        // 旧导出在生成备份前已预检。写入时再次核对，防止生成期间目标被改名。
        checkDestination(context, uri, tree)
        val resolver = context.contentResolver
        BackupTarget.requireEmpty { resolver.openInputStream(uri) }
        // 判空可能阻塞。开流前最后核对请求，一旦开始写出就完成复制和回读。
        beforeOpen()
        val sum = checkNotNull(resolver.openOutputStream(uri, "wt")).use { out ->
            source.inputStream().use { PortableLibrary.copy(it, out, source.length()) }
        }
        val actual = checkNotNull(resolver.openInputStream(uri)).use { input ->
            PortableLibrary.copy(input, PortableLibrary.sink, source.length())
        }
        check(actual == sum) { "导出文件回读校验失败，请重新导出。" }
    }
}
