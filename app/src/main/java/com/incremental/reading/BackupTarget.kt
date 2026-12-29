package com.incremental.reading

/** 系统选择器可能允许确认替换已有文件，必须在打开输出流前验证。 */
internal object BackupTarget {
    private val workingFile = Regex("KN-[0-9a-f-]{36}[.](?:kn|knlib)", RegexOption.IGNORE_CASE)

    // 选择器可能返回改名后的旧文档。只写可确认为空的目标，避免截断已有数据。
    fun requireEmpty(open: () -> java.io.InputStream?) {
        val empty = try {
            open()?.use { it.read() == -1 }
        } catch (_: java.io.IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
        require(empty != null) { "无法确认备份目标为空，请另选新文件。" }
        require(empty) { "目标文件已有内容，不能覆盖，请另选新文件。" }
    }

    fun checkDestination(treeId: String?, documentId: String?, displayName: String?) {
        require(!displayName.isNullOrBlank()) { "无法确认备份文件名，请重新选择保存位置。" }
        // 即使工作库已移出登记表，或从“最近”选到了它，也不能覆盖其目录快照。
        fun reserved(name: String) = workingFile.matches(name.trim())
        require(!reserved(displayName) && (documentId == null || !reserved(documentId.trimEnd('/').substringAfterLast('/').substringAfterLast(':')))) {
            "不能覆盖资料库工作文件，请另选备份文件名。"
        }
        if (treeId == null || documentId == null) return
        val root = treeId.trimEnd('/')
        val prefix = if (root.endsWith(':')) root else "$root/"
        require(!documentId.equals(root, ignoreCase = true) && !documentId.startsWith(prefix, ignoreCase = true)) {
            "请在当前资料库之外选择导出文件夹。"
        }
    }
}
