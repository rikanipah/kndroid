package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/**
 * 安卓端共享 Rust 同步协议、三路冲突合并与 `.kn` 备份/导入引擎（kn-sync）薄宿主。
 * 零业务逻辑，全部协议签名、对端能力校验、摘要计算与 `.kn` 校验均委托原生 `libkasaneri_core.so`。
 */
internal object RustSyncHost {
    fun call(op: String, argsJson: String): String {
        val parsedArgs = if (argsJson.isBlank()) JSONObject() else JSONObject(argsJson)
        val req = JSONObject().put("op", op).put("args", parsedArgs)
        return CoreNative.syncCallJson(req.toString())
    }

    private fun invoke(op: String, args: JSONObject): JSONObject {
        val responseJson = CoreNative.syncCallJson(JSONObject().put("op", op).put("args", args).toString())
        val parsed = JSONObject(responseJson)
        if (!parsed.optBoolean("ok", false)) {
            val err = parsed.optJSONObject("error")
            throw IllegalStateException(err?.optString("message", "Rust 同步引擎调用失败") ?: "Rust 同步引擎调用失败")
        }
        return parsed
    }

    fun tryRequestTokenV2(
        passphrase: String,
        method: String,
        path: String,
        body: String,
        timestamp: String,
        nonce: String,
    ): String? = runCatching {
        invoke(
            "requestTokenV2",
            JSONObject()
                .put("passphrase", passphrase)
                .put("method", method)
                .put("path", path)
                .put("body", body)
                .put("timestamp", timestamp)
                .put("nonce", nonce),
        ).getString("data")
    }.getOrNull()

    fun tryDeviceProof(passphrase: String, challenge: String, deviceId: String): String? = runCatching {
        invoke(
            "deviceProof",
            JSONObject()
                .put("passphrase", passphrase)
                .put("challenge", challenge)
                .put("deviceId", deviceId),
        ).getString("data")
    }.getOrNull()

    fun tryCheckPeer(
        peer: JSONObject,
        expectedVersion: String,
        localDeviceId: String,
        nowMs: Long,
    ): Result<Boolean>? {
        val loaded = runCatching { CoreNative.coreVersion() }.isSuccess
        if (!loaded) return null
        return runCatching {
            val payload = JSONObject()
                .put("app", peer.opt("app"))
                .put("version", peer.opt("version"))
                .put("deviceId", peer.opt("deviceId"))
                .put("priorityScale", peer.opt("priorityScale"))
                .put("contentVersions", peer.opt("contentVersions"))
                .put("studyChanges", peer.opt("studyChanges"))
                .put("eventReceipts", peer.opt("eventReceipts"))
                .put("discardReceipts", peer.opt("discardReceipts"))
                .put("nowMs", peer.opt("now"))
            invoke(
                "checkPeer",
                JSONObject()
                    .put("peer", payload)
                    .put("expectedVersion", expectedVersion)
                    .put("localDeviceId", localDeviceId)
                    .put("nowMs", nowMs),
            ).getBoolean("data")
        }
    }

    fun groupForceCandidates(entries: JSONArray): JSONObject =
        invoke("groupForceCandidates", JSONObject().put("entries", entries)).getJSONObject("data")

    fun validateForceConfirmation(confirmation: JSONObject, accepted: JSONArray): JSONObject =
        invoke(
            "validateForceConfirmation",
            JSONObject().put("confirmation", confirmation).put("accepted", accepted),
        ).getJSONObject("data")

    fun packBackup(sourceDir: String, destKnPath: String, libraryName: String): JSONObject =
        invoke(
            "packBackup",
            JSONObject()
                .put("sourceDir", sourceDir)
                .put("destKnPath", destKnPath)
                .put("libraryName", libraryName),
        ).getJSONObject("data")

    fun inspectPackage(knPath: String): JSONObject =
        invoke("inspectPackage", JSONObject().put("knPath", knPath)).getJSONObject("data")

    fun importPackage(knPath: String, targetDir: String): JSONObject =
        invoke(
            "importPackage",
            JSONObject().put("knPath", knPath).put("targetDir", targetDir),
        ).getJSONObject("data")
}
