package com.incremental.reading

import java.io.File
import org.json.JSONObject

internal object RustLibraryStorage {
    fun invoke(op: String, args: JSONObject = JSONObject(), target: Long? = null): JSONObject {
        val request = JSONObject().put("op", op).put("args", args)
        target?.let { request.put("handle", it) }
        val result = JSONObject(CoreNative.storageCallJson(request.toString()))
        check(result.optBoolean("ok")) { result.optJSONObject("error")?.optString("message") ?: op }
        return result
    }

    fun initialize(dir: File) {
        val args = listOf(
            "open" to JSONObject().put("dataDir", dir.absolutePath).put("initIfEmpty", true),
            "openPcTransfer" to JSONObject().put("dataDir", dir.absolutePath),
        )
        for ((op, arg) in args) {
            val data = invoke(op, arg, null).getJSONObject("data")
            val next = data.getLong("handle")
            try {
                check(data.getInt("schemaVersion") == 48) { "新建资料库初始化失败。" }
                check(invoke("assertInvariants", target = next).getJSONObject("data").optBoolean("ok", false)) {
                    "新建资料库不变量校验失败。"
                }
            } finally {
                invoke("close", target = next)
            }
        }
    }
}
