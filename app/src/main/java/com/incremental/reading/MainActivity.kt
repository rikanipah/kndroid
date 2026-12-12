package com.incremental.reading

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * Kasaneri 安卓离线复习端主入口：全屏 WebView 承载与 127 预览完全同源的移动界面与离线 FSRS 引擎，
 * 通过 KasaneriNative 桥接本地 SQLite（Db）与桌面 v2 同步客户端（SyncClient）。
 */
class MainActivity : Activity() {
    private lateinit var db: Db
    private lateinit var webView: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = Db(this)

        window.statusBarColor = Color.parseColor("#161616")
        window.navigationBarColor = Color.parseColor("#121212")

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#121212"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = true
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = true
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(NativeBridge(db), "KasaneriNative")
        }
        setContentView(webView)
        webView.loadUrl("file:///android_asset/mobile/index.html")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        webView.evaluateJavascript("window.__kasaneriHandleBack ? window.__kasaneriHandleBack() : false") { result ->
            if (result != "true") {
                runOnUiThread { super.onBackPressed() }
            }
        }
    }

    private class NativeBridge(private val db: Db) {
        @JavascriptInterface
        fun loadSnapshot(): String = db.loadSnapshot()

        @JavascriptInterface
        fun saveSnapshot(json: String) {
            db.saveSnapshot(json)
        }

        @JavascriptInterface
        fun queueOp(json: String) {
            db.queueOp(json)
        }

        @JavascriptInterface
        fun syncStatus(): String {
            return JSONObject().put("sync", publicSyncView(db.loadSyncConfig())).toString()
        }

        @JavascriptInterface
        fun syncSaveConfig(json: String): String {
            val body = JSONObject(json)
            val cfg = db.loadSyncConfig()
            if (body.has("enabled")) {
                val en = body.optBoolean("enabled", false)
                cfg.put("enabled", en)
                if (!en) cfg.put("connected", false)
            }
            if (body.has("port")) {
                val p = body.optInt("port", 38641).coerceIn(1024, 65535)
                cfg.put("port", p)
            }
            if (body.has("deviceName")) {
                val name = body.optString("deviceName", "").trim()
                cfg.put("deviceName", if (name.isEmpty()) "安卓手机" else name)
            }
            if (body.has("passphrase")) {
                cfg.put("passphrase", body.optString("passphrase", ""))
            }
            if (body.has("peers") && !body.isNull("peers")) {
                cfg.put("peers", body.getJSONArray("peers"))
            }
            db.saveSyncConfig(cfg)
            return JSONObject().put("sync", publicSyncView(cfg)).toString()
        }

        @JavascriptInterface
        fun syncRun(full: Boolean): String {
            val cfg = db.loadSyncConfig()
            if (!cfg.optBoolean("enabled", false)) {
                return JSONObject().put("error", "请先开启「启用同步」。").toString()
            }
            val peersArr = cfg.optJSONArray("peers") ?: JSONArray()
            if (peersArr.length() == 0) {
                return JSONObject().put("error", "请先至少添加一个对端设备。").toString()
            }
            val passphrase = cfg.optString("passphrase", "")
            var pulledCount = 0
            var pushedCount = 0
            var anyConnected = false
            var lastError = ""

            for (i in 0 until peersArr.length()) {
                val peerGroup = peersArr.getJSONObject(i)
                val addrs = peerGroup.optJSONArray("addresses") ?: continue
                var peerOk = false
                for (j in 0 until addrs.length()) {
                    val addr = addrs.optString(j, "").trim()
                    if (addr.isEmpty()) continue
                    try {
                        val client = SyncClient(addr, passphrase)
                        client.assertClockAligned()

                        // 1. 推送本机待同步 op
                        val pending = db.pendingOps()
                        if (pending.isNotEmpty()) {
                            client.push(pending.map { it.second })
                            db.clearPendingIds(pending.map { it.first })
                            pushedCount += pending.size
                        }

                        // 2. 拉取对端缺失的 ops / memory_events
                        val remoteIds = client.ids()
                        val localIds = db.knownOpIds()
                        val missing = (remoteIds - localIds).toList()
                        val fetchedOps = if (missing.isNotEmpty()) client.fetch(missing) else emptyList()
                        pulledCount += fetchedOps.size

                        // 3. 拉取卡片内容版本并归并本地离线库
                        val versions = client.pullContentVersions()
                        if (versions.isNotEmpty() || fetchedOps.isNotEmpty()) {
                            db.mergeSyncedData(versions, fetchedOps)
                        }

                        peerOk = true
                        anyConnected = true
                        break
                    } catch (err: Exception) {
                        lastError = err.message ?: err.javaClass.simpleName
                    }
                }
                if (!peerOk) cfg.put("failures", cfg.optInt("failures", 0) + 1)
            }

            cfg.put("connected", anyConnected)
            if (anyConnected) {
                cfg.put("lastOk", System.currentTimeMillis())
                cfg.put("pulled", cfg.optInt("pulled", 0) + pulledCount)
                cfg.put("pushed", cfg.optInt("pushed", 0) + pushedCount)
            }
            db.saveSyncConfig(cfg)
            if (!anyConnected) {
                return JSONObject().put("error", "连接对端失败：$lastError").toString()
            }
            return JSONObject().put("sync", publicSyncView(cfg)).toString()
        }

        private fun publicSyncView(cfg: JSONObject): JSONObject {
            return JSONObject().apply {
                put("deviceId", cfg.optString("deviceId"))
                put("deviceName", cfg.optString("deviceName", "安卓手机"))
                put("enabled", cfg.optBoolean("enabled", false))
                put("port", cfg.optInt("port", 38641))
                put("hasPassphrase", cfg.optString("passphrase", "").isNotEmpty())
                put("peers", cfg.optJSONArray("peers") ?: JSONArray())
                put("connected", cfg.optBoolean("connected", false))
                put("lastOk", cfg.optLong("lastOk", 0L))
                put("pulled", cfg.optInt("pulled", 0))
                put("pushed", cfg.optInt("pushed", 0))
                put("conflicts", cfg.optInt("conflicts", 0))
                put("failures", cfg.optInt("failures", 0))
            }
        }
    }
}
