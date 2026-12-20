package com.incremental.reading

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowInsets
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.view.WindowInsetsController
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
    private val page = LibraryPage()
    private var invitation: InvitationDialog? = null
    private var recovery: RecoveryDialog? = null
    private lateinit var images: CardImages
    private lateinit var db: Db
    private lateinit var webView: WebView
    private var contentRoot: FrameLayout? = null

    /** 调试包（debug build）才允许改启动地址、才开 WebView 远程调试。 */
    private val debuggable: Boolean
        get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = Db(this)
        if (debuggable) WebView.setWebContentsDebuggingEnabled(true)

        window.statusBarColor = Color.parseColor("#f8f9fa")
        window.navigationBarColor = Color.parseColor("#ffffff")

        // Sync requires the exact compatible Kasaneri desktop version.
        val desktopVersion = "0.9.2"
        val entry = startUrl()
        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#ffffff"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = true
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = true
            if (entry == CardImages.PAGE) {
                images = CardImages(this@MainActivity, this)
                addJavascriptInterface(images, "CardImages")
                val restore = RecoveryDialog(this@MainActivity, this, db, page, images, desktopVersion)
                val inbox = InvitationDialog(this@MainActivity, this, db, page, desktopVersion)
                invitation = inbox
                addJavascriptInterface(inbox, "KasaneriInvitations")
                recovery = restore
                addJavascriptInterface(restore, "KasaneriRecovery")
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: android.webkit.WebResourceRequest) =
                        images.response(request.url, request.requestHeaders.entries
                            .firstOrNull { it.key.equals("Range", true) }?.value)
                            ?: super.shouldInterceptRequest(view, request)
                }
            } else webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            val bundledImages = if (entry == CardImages.PAGE) images else null
            val bridge = NativeBridge(page, db, desktopVersion, PrivateAssets(noBackupFilesDir), bundledImages) { dark ->
                runOnUiThread { applySystemBars(dark) }
            }
            addJavascriptInterface(bridge, "KasaneriNative")
        }
        // WebView 的渲染表面铺满整个 view，给它设 padding 不生效，必须由容器让出系统栏
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#f8f9fa"))
            addView(webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        contentRoot = root
        applyWindowInsets(root)
        setContentView(root)
        webView.loadUrl(entry)
    }

    /**
     * targetSdk 35 起 Android 15+ 强制 edge-to-edge，页面会画到状态栏、挖孔与导航条底下。
     * 在容器上让出系统栏 + 挖孔区的内边距，WebView 随之被排进安全区。
     */
    private fun applyWindowInsets(root: FrameLayout) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            Log.i("KasaneriInsets", "top=${bars.top} bottom=${bars.bottom} left=${bars.left} right=${bars.right}")
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    /** 状态栏 / 导航栏跟随界面主题，浅色时用深色图标，避免白底白字。 */
    private fun applySystemBars(dark: Boolean) {
        val barColor = Color.parseColor(if (dark) "#080808" else "#f8f9fa")
        window.statusBarColor = barColor
        window.navigationBarColor = Color.parseColor(if (dark) "#080808" else "#ffffff")
        // 让出 insets 后上下两条是容器的底色，跟顶栏取同色才不突兀
        contentRoot?.setBackgroundColor(barColor)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (dark) 0 else mask, mask)
        }
    }

    /**
     * 调试包可把界面指向电脑上的预览服务，改前端不必重装：
     * `adb shell am start -n com.incremental.reading/.MainActivity -e debugUrl http://192.168.1.5:38700`
     * 也可先写进 SharedPreferences("debug").webUrl，作为默认调试地址。正式包一律走 assets。
     */
    private fun startUrl(): String {
        val bundled = "file:///android_asset/mobile/index.html"
        if (!debuggable) return bundled
        val fromIntent = intent?.getStringExtra("debugUrl")?.trim().orEmpty()
        val fromPrefs = getSharedPreferences("debug", Context.MODE_PRIVATE).getString("webUrl", "").orEmpty().trim()
        val candidate = fromIntent.ifEmpty { fromPrefs }
        val usable = candidate.startsWith("http://") || candidate.startsWith("https://")
        return if (usable) candidate else bundled
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == CardImages.PICK && ::images.isInitialized) {
            images.selected(if (resultCode == RESULT_OK) data?.data else null)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        webView.evaluateJavascript("window.__kasaneriHandleBack ? window.__kasaneriHandleBack() : false") { result ->
            if (result != "true") {
                runOnUiThread { super.onBackPressed() }
            }
        }
    }

    override fun onStop() {
        invitation?.close()
        super.onStop()
    }

    override fun onDestroy() {
        invitation?.close()
        page.close()
        recovery?.close()
        super.onDestroy()
    }

    private class NativeBridge(
        private val page: LibraryPage,
        private val db: Db, private val desktopVersion: String,
        private val assets: PrivateAssets, private val images: CardImages?,
        private val applyTheme: (Boolean) -> Unit
    ) {
        @JavascriptInterface
        fun loadSnapshot(): String = page.access { db.loadSnapshot() }

        @JavascriptInterface
        fun setTheme(theme: String) {
            applyTheme(theme == "dark")
        }

        @JavascriptInterface
        fun saveSnapshot(json: String) = page.access {
            images?.preserveReferences(json)
            db.saveSnapshot(json)
        }

        @JavascriptInterface
        fun queueOp(json: String) = page.access {
            db.queueOp(json)
        }

        @JavascriptInterface
        fun commitReview(snapshot: String, events: String): Boolean =
            page.access { db.commitStudy(snapshot, JSONArray(events), "fsrs") }

        @JavascriptInterface
        fun undoReview(snapshot: String, ids: String): Boolean =
            page.access { db.undoStudy(snapshot, JSONArray(ids), "fsrs") }

        @JavascriptInterface
        fun commitReading(snapshot: String, event: String): Boolean =
            page.access { db.commitStudy(snapshot, JSONArray().put(JSONObject(event)), "reading") }

        @JavascriptInterface
        fun undoReading(snapshot: String, id: String): Boolean =
            page.access { db.undoStudy(snapshot, JSONArray().put(id), "reading") }


        @JavascriptInterface
        fun syncStatus(): String = page.access {
            JSONObject().put("sync", publicSyncView(db.loadSyncConfig())).toString()
        }

        @JavascriptInterface
        fun syncSaveConfig(json: String): String = page.access {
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
            JSONObject().put("sync", publicSyncView(cfg)).toString()
        }

        @JavascriptInterface
        fun syncRun(full: Boolean): String = page.access {
            val cfg = db.loadSyncConfig()
            if (!cfg.optBoolean("enabled", false)) {
                return@access JSONObject().put("error", "请先开启「启用同步」。").toString()
            }
            val peersArr = cfg.optJSONArray("peers") ?: JSONArray()
            if (peersArr.length() == 0) {
                return@access JSONObject().put("error", "请先至少添加一个对端设备。").toString()
            }
            val error = db.runMobileSync(cfg, desktopVersion, full, assets,
                images?.let { it::savedOriginal }, { id -> images?.indexDownloaded(id) })
            if (error != null) return@access JSONObject().put("error", error).toString()
            JSONObject().put("sync", publicSyncView(cfg)).toString()
        }

        private fun publicSyncView(cfg: JSONObject): JSONObject {
            return JSONObject().apply {
                put("deviceId", cfg.optString("deviceId"))
                runCatching { cfg.pairingId() }.getOrNull()?.let { put("pairingId", it) }
                put("deviceName", cfg.optString("deviceName", "安卓手机"))
                put("sharedRestore", db.getKv("desktop_restore") == null && db.getKv("local_recovery_hold") == null &&
                    runCatching { assets.invites.approved(cfg.pairingId(), cfg.singleDesktop(), null) }.isSuccess)
                put("restoreBlocked", cfg.optString("restoreBlockedAddress").isNotBlank())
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
