package com.incremental.reading

import org.json.JSONObject
import java.io.File

/**
 * 正式版存量资料库迁入 Schema 48 挂载库。
 * 旧库文件保持原样作为回退点；导入、不变量与数量校验由共享 Rust 核心完成，全部通过才登记新挂载库。
 */
internal object FormalMountedMigration {
    fun available(oldDb: File): Boolean = oldDb.isFile && oldDb.length() > 0L

    fun importInto(dir: File, oldDb: File) {
        // 仅建空白 Schema 48，不执行会预置附加默认文件夹的 PC 传输初始化，保证快照可迁入。
        val open = call(JSONObject().put("op", "open")
            .put("args", JSONObject().put("dataDir", dir.absolutePath).put("initIfEmpty", true)))
        val opened = open.getJSONObject("data")
        check(opened.optInt("schemaVersion", 0) == 48) { "新挂载库初始化失败。" }
        val handle = opened.getLong("handle")
        try {
            val preview = JSONObject(CoreNative.previewAndroidSnapshot(handle, oldDb.absolutePath))
            check(preview.optBoolean("ok", false)) { "旧资料库快照导入失败：" + (preview.optJSONObject("error")?.optString("message") ?: preview.toString()) }
            val status = preview.optString("data")
            check(status == "imported" || status == "cached") { "旧资料库快照缺失或目标库非空：$status" }
            val inv = call(JSONObject().put("op", "assertInvariants").put("handle", handle))
                .getJSONObject("data")
            check(inv.optBoolean("ok", false)) { "迁移后不变量校验失败。" }
            val info = call(JSONObject().put("op", "info").put("handle", handle)).getJSONObject("data")
            check(info.optInt("schemaVersion", 0) == 48) { "迁移后存储版本不符。" }
            check(info.optLong("count", -1) > 0L) { "迁移后资料库为空。" }
        } finally {
            runCatching { call(JSONObject().put("op", "close").put("handle", handle)) }
        }
    }

    /** 旧库没有 shared_identity 键时沿用原资料库登记的共享 ID（UUID）作为新挂载库身份。 */
    fun ensureIdentity(dir: File, legacyId: String) {
        if (!Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}").matches(legacyId)) return
        val file = File(dir, ".kasaneri-identity.json")
        if (file.exists()) return
        file.writeText(JSONObject().put("schemaVersion", 1).put("sharedId", legacyId).toString())
    }

    /** 一次性移除旧快照预演标记，使迁移后的挂载库可按正式主库打开。 */
    fun promoteMounted(files: File, id: String) {
        val dir = File(File(files, "kn-v48-live"), id)
        val marker = File(dir, ".kasaneri-promoted")
        if (!dir.isDirectory || marker.exists()) return
        val open = call(JSONObject().put("op", "open")
            .put("args", JSONObject().put("dataDir", dir.absolutePath).put("initIfEmpty", false)))
        val handle = open.getJSONObject("data").getLong("handle")
        try {
            call(JSONObject().put("op", "promoteAndroidSnapshot").put("handle", handle))
        } finally {
            runCatching { call(JSONObject().put("op", "close").put("handle", handle)) }
        }
        marker.writeText("1")
    }

    private fun call(req: JSONObject): JSONObject {
        val parsed = JSONObject(CoreNative.storageCallJson(req.toString()))
        check(parsed.optBoolean("ok", false)) {
            parsed.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() } ?: "Rust 存储调用失败。"
        }
        return parsed
    }
}
