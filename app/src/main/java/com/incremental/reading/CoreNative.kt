package com.incremental.reading

import android.webkit.JavascriptInterface
import org.json.JSONObject

/** 共享 Rust 核心（libkasaneri_core.so）薄 JNI 封装，零业务逻辑。 */
internal object CoreNative {
    init {
        System.loadLibrary("kasaneri_core")
    }

    @JvmStatic external fun coreVersion(): String
    @JvmStatic external fun domainCallJson(inputJson: String): String
    @JvmStatic external fun fsrs6StepJson(inputJson: String): String
    @JvmStatic external fun fsrs6ForwardJson(inputJson: String): String
    @JvmStatic external fun fsrs6ForgettingCurveJson(inputJson: String): String
    @JvmStatic external fun fsrs6NextIntervalJson(inputJson: String): String
    @JvmStatic external fun computeCmrrJson(inputJson: String): String
    @JvmStatic external fun optimizeFsrs6CsvJson(inputJson: String): String
    @JvmStatic external fun retentionReportJson(inputJson: String): String
    @JvmStatic external fun previewAndroidSnapshot(handle: Long, path: String): String
    @JvmStatic external fun storageCallJson(inputJson: String): String
    @JvmStatic external fun syncCallJson(inputJson: String): String

    /** 仅供一次导入使用，按批跨 JNI 获取普通卡编码。 */
    fun importCardIds(): Iterator<String> = sequence {
        while (true) {
            val batch = callDomain("newCardIds", JSONObject().put("diary", false).put("count", 256)) as org.json.JSONArray
            check(batch.length() == 256)
            for (i in 0 until batch.length()) yield(batch.getString(i))
        }
    }.iterator()

    /** 统一调用共享 Rust 纯领域核并解包 JNI 信封，避免业务规则在 Kotlin 端重复实现。 */
    fun callDomain(op: String, args: JSONObject = JSONObject()): Any? {
        val envelopeJson = domainCallJson(JSONObject().put("op", op).put("args", args).toString())
        val env = JSONObject(envelopeJson)
        if (!env.optBoolean("ok", false)) {
            val msg = env.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: "Rust 核心调用失败：$op"
            throw IllegalStateException(msg)
        }
        return if (env.has("data") && !env.isNull("data")) env.get("data") else null
    }
}

/** 暴露给 WebView 的同步/轻量 Rust 核心桥（window.KasaneriCore）。 */
internal class CoreJsBridge {
    @JavascriptInterface fun coreVersion(): String = CoreNative.coreVersion()
    @JavascriptInterface fun domainCallJson(inputJson: String): String = CoreNative.domainCallJson(inputJson)
    @JavascriptInterface fun fsrs6StepJson(inputJson: String): String = CoreNative.fsrs6StepJson(inputJson)
    @JavascriptInterface fun fsrs6ForwardJson(inputJson: String): String = CoreNative.fsrs6ForwardJson(inputJson)
    @JavascriptInterface fun fsrs6ForgettingCurveJson(inputJson: String): String = CoreNative.fsrs6ForgettingCurveJson(inputJson)
    @JavascriptInterface fun fsrs6NextIntervalJson(inputJson: String): String = CoreNative.fsrs6NextIntervalJson(inputJson)
    @JavascriptInterface fun computeCmrrJson(inputJson: String): String = CoreNative.computeCmrrJson(inputJson)
    @JavascriptInterface fun optimizeFsrs6CsvJson(inputJson: String): String = CoreNative.optimizeFsrs6CsvJson(inputJson)
    @JavascriptInterface fun retentionReportJson(inputJson: String): String = CoreNative.retentionReportJson(inputJson)
    @JavascriptInterface fun storageCallJson(inputJson: String): String = CoreNative.storageCallJson(inputJson)
    @JavascriptInterface fun syncCallJson(inputJson: String): String = CoreNative.syncCallJson(inputJson)
}
