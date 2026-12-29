package com.incremental.reading

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.res.Configuration
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.view.WindowInsetsController
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

/**
 * Kasaneri 安卓离线复习端主入口：全屏 WebView 承载与 127 预览完全同源的移动界面与离线 FSRS 引擎，
 * 通过 KasaneriNative 桥接本地 SQLite（Db）与桌面 v2 同步客户端（SyncClient）。
 */
class MainActivity : Activity() {
    private val page = LibraryPage()
    internal var rustLibrary: RustLibraryBridge? = null
        private set
    private var libraryTransfer: LibraryTransfer? = null
    private var externalTransfer: ExternalTransfer? = null
    private var folderPicker: FolderPicker? = null
    private var invitation: InvitationDialog? = null
    private var recovery: RecoveryDialog? = null
    private lateinit var images: CardImages
    internal lateinit var libraries: LibraryRegistry
    private lateinit var rustStorage: RustStorageHost
    @Volatile private lateinit var db: Db
    private lateinit var pairs: PairControl
    private lateinit var syncScheduler: SyncScheduler
    @Volatile private var syncOpsRef: NativeSyncOps? = null
    private val syncReceipts by lazy { getSharedPreferences("sync-receipts", MODE_PRIVATE) }
    private lateinit var webView: WebView
    private var contentRoot: FrameLayout? = null
    private var statusBarScrim: View? = null
    private var navBarScrim: View? = null
    private val appearance by lazy { getSharedPreferences("kn_appearance", Context.MODE_PRIVATE) }
    private var isDarkBars: Boolean = false
    /** 调试包（debug build）才允许改启动地址、才开 WebView 远程调试。 */
    private val debuggable: Boolean
        get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!::libraries.isInitialized) libraries = LibraryRegistry(this)
        val entry = startUrl()
        // Rust 库解析/初始化放后台线程，与主线程创建 WebView 并行，缩短冷启动首帧等待。
        val startup = MountedStartup.startAsync(libraries, page, filesDir, packageName, entry) { dark -> runOnUiThread { applySystemBars(dark) } }
        if (debuggable) WebView.setWebContentsDebuggingEnabled(true)

        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
        }

        @Suppress("DEPRECATION")
        val installedVersion = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        val startDark = appearance.getBoolean("dark", true)
        val pkgStamp = runCatching {
            val pi = packageManager.getPackageInfo(packageName, 0)
            "${pi.lastUpdateTime}:${installedVersion}"
        }.getOrDefault(installedVersion)
        val needCacheReset = appearance.getString("assetStamp", null) != pkgStamp
        webView = WebView(this)
        val started = try {
            startup.get()
        } catch (error: Exception) {
            val cause = (error as? java.util.concurrent.ExecutionException)?.cause ?: error
            android.widget.Toast.makeText(this, cause.message ?: "挂载资料库失败。", android.widget.Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val active = started.active
        rustLibrary = started.bridge
        if (rustLibrary == null) {
            db = libraries.openDb(active)
            rustStorage = RustStorageHost(this)
        }
        rustLibrary?.prewarm()
        if (rustLibrary == null) startLegacySync(installedVersion)
        webView.apply {
            if (needCacheReset) {
                clearCache(true)
                appearance.edit().putString("assetStamp", pkgStamp).apply()
            }
            setBackgroundColor(Color.parseColor(if (startDark) "#1c1c1c" else "#ffffff"))
            addJavascriptInterface(object {
                @JavascriptInterface
                fun isLight(): Boolean =
                    (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_NO
            }, "KasaneriAppearance")
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = true
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = true
            rustLibrary?.let { session ->
                images = session.attach(this@MainActivity, this)
                return@apply
            }
            val bundledImages = if (entry == CardImages.PAGE) CardImages(this@MainActivity, this).also {
                images = it
                addJavascriptInterface(it, "CardImages")
            } else null
            val privateAssets = PrivateAssets(noBackupFilesDir, { file ->
                val owner = android.system.Os.stat(getDatabasePath(db.databaseName).path)
                val item = android.system.Os.lstat(file.path)
                listOf(owner.st_dev, owner.st_ino, item.st_dev, item.st_ino, item.st_size, item.st_mtime,
                    file.lastModified()).joinToString(":")
            }) {
                check(page.alone() && libraryTransfer?.idle() == true && externalTransfer?.idle() != false)
                val drafts = checkNotNull(bundledImages).protectedDrafts()
                RecoveryStore(noBackupFilesDir).checkDrafts()
                libraries.otherAssetIds(db) + drafts
            }
            val warnFolder: () -> Unit = {
                runOnUiThread {
                    evaluateJavascript("window.showToast?.('已保存到本机，目录写入失败。请在资料库菜单重试。')", null)
                }
            }
            val publishLibrary: () -> Unit = {
                try {
                    libraries.publish(db)
                } catch (_: Exception) {
                    warnFolder()
                }
            }
            val cleanupLibraryOriginals: (Db) -> Unit = { current ->
                Thread {
                    var after = ""
                    while (page.alone()) {
                        after = try {
                            page.access {
                                if (db === current) current.retryOriginals(privateAssets, after) else null
                            }
                        } catch (_: IllegalStateException) {
                            null
                        } ?: break
                    }
                }.start()
            }
            if (entry == CardImages.PAGE) {
                folderPicker = FolderPicker(this@MainActivity, this, page, libraries).also {
                    addJavascriptInterface(it, "KasaneriFolders")
                }
                libraryTransfer = LibraryTransfer(
                    this@MainActivity, this, page, libraries, checkNotNull(bundledImages),
                    checkNotNull(folderPicker), privateAssets, publishLibrary, cleanupLibraryOriginals
                ) { db }.also {
                    addJavascriptInterface(it, "KasaneriTransfer")
                }
                externalTransfer = ExternalTransfer(
                    this@MainActivity, this, page, libraries, checkNotNull(bundledImages), publishLibrary,
                ) { db }.also {
                    addJavascriptInterface(it, "KasaneriExternalTransfer")
                }
                val restore = RecoveryDialog(this@MainActivity, this, db, page, checkNotNull(bundledImages), installedVersion,
                    libraries, { libraryTransfer?.idle() == true }) { db }
                val inbox = InvitationDialog(this@MainActivity, this, db, page, installedVersion) { db }
                invitation = inbox
                addJavascriptInterface(inbox, "KasaneriInvitations")
                recovery = restore
                addJavascriptInterface(restore, "KasaneriRecovery")
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: android.webkit.WebResourceRequest) =
                        BundledAssetLoader.intercept(assets, request.url)
                            ?: images.response(request.url, request.requestHeaders.entries
                                .firstOrNull { it.key.equals("Range", true) }?.value)
                            ?: super.shouldInterceptRequest(view, request)
                }
            } else webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            val bridge = NativeBridge(
                page,
                { db },
                { db = libraries.openDb(libraries.activeEntry()) },
                libraries,
                { nextEntry ->
                    val prevId = libraries.activeEntry().id
                    val old = db
                    db = libraries.openDb(nextEntry)
                    runCatching { rustStorage.closeLibrary(prevId) }
                    runCatching {
                        val nextCfg = db.loadSyncConfig()
                        if (nextCfg.optBoolean("enabled", false)) {
                            nextCfg.put("enabled", false).put("connected", false)
                            db.saveSyncConfig(nextCfg)
                        }
                    }
                    GlobalSyncIdentity.pauseSession()
                    syncScheduler.onLibrarySwitched()
                    runCatching { pairs.switchLibrary() }
                    runCatching { old.close() }
                },
                installedVersion,
                privateAssets,
                bundledImages,
                pairs,
                noBackupFilesDir,
                { folderPicker },
                warnFolder,
                syncReceipts,
                { step ->
                    syncScheduler.onProgress(step)
                    webView.post { webView.evaluateJavascript("window.knSyncStep?.($step)", null) }
                },
                { callId, payload ->
                    runOnUiThread {
                        if (::webView.isInitialized) {
                            webView.evaluateJavascript(
                                "window.__knNativeResolve?.(${JSONObject.quote(callId)},${JSONObject.quote(payload)})",
                                null,
                            )
                        }
                    }
                },
                syncScheduler,
                rustStorage,
                { stage, detail, percent ->
                    runOnUiThread {
                        if (::webView.isInitialized) {
                            val ev = JSONObject().put("stage", stage).put("detail", detail).put("percent", percent)
                            webView.evaluateJavascript("window.__knForceProgress?.($ev)", null)
                        }
                    }
                },
            ) { dark ->
                runOnUiThread {
                    if (entry == CardImages.PAGE && isDarkBars != dark) appearance.edit().putBoolean("dark", dark).apply()
                    applySystemBars(dark)
                }
            }
            syncOpsRef = bridge.syncOps
            addJavascriptInterface(bridge, "KasaneriNative")
            addJavascriptInterface(CoreJsBridge(), "KasaneriCore")
        }
        // WebView 放在安全区内，顶部状态栏与底部导航栏由独立色条与主题同步填色（初始即按 startDark 着色，零首帧闪白）
        val initBg = Color.parseColor(if (startDark) "#282828" else "#f3f4f6")
        val initNav = Color.parseColor(if (startDark) "#1c1c1c" else "#ffffff")
        val topScrim = View(this).apply { setBackgroundColor(initBg) }
        val bottomScrim = View(this).apply { setBackgroundColor(initNav) }
        statusBarScrim = topScrim
        navBarScrim = bottomScrim
        val root = FrameLayout(this).apply {
            setBackgroundColor(initBg)
            addView(webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(topScrim, FrameLayout.LayoutParams(MATCH_PARENT, 0, android.view.Gravity.TOP))
            addView(bottomScrim, FrameLayout.LayoutParams(MATCH_PARENT, 0, android.view.Gravity.BOTTOM))
        }
        contentRoot = root
        applyWindowInsets(root)
        applySystemBars(startDark)
        setContentView(root)
        webView.loadUrl(entry)
    }

    private fun startLegacySync(installedVersion: String) {
        GlobalSyncIdentity.init(noBackupFilesDir)
        syncScheduler = SyncScheduler(
            canAutoSync = { syncOpsRef?.canAutoSync() == true },
            runRound = {
                syncOpsRef?.runAutoSync()
                    ?: SyncScheduler.AutoSyncOutcome(false, false, false, false, "未初始化")
            },
            onRemoteChanged = { reloaded ->
                runOnUiThread {
                    if (::webView.isInitialized) {
                        val ev = JSONObject().put("changed", true).put("reloaded", reloaded).put("at", System.currentTimeMillis())
                        webView.evaluateJavascript("window.__knSyncUpdated?.($ev)", null)
                    }
                }
            },
        )
        pairs = PairControl(noBackupFilesDir, installedVersion, { shared, peer, at ->
            syncReceipts.edit().putString(shared, JSONObject().put("peer", peer).put("at", at).toString()).apply()
            syncReceipts.logEvent(shared, peer, at, null, false, "已确认对端同步")
        }, { shared, sender, at ->
            syncScheduler.notifyFromPeer()
            runOnUiThread {
                if (::webView.isInitialized) {
                    val event = JSONObject()
                        .put("sharedId", shared ?: JSONObject.NULL)
                        .put("deviceId", sender)
                        .put("at", at)
                    webView.evaluateJavascript("window.__knSyncNudge?.($event)", null)
                }
            }
        }) { db }
        // 非首屏同步初始化延后至首帧渲染完成后再执行，避免冷启动期间与 WebView/SQLite 抢 CPU 和数据库锁。
        Thread({
            runCatching { Thread.sleep(1500) }
            runCatching { ShareInvites(noBackupFilesDir).clearPendingIncoming() }
            runCatching {
                val bootCfg = db.loadSyncConfig()
                if (bootCfg.optBoolean("enabled", false)) {
                    bootCfg.put("enabled", false).put("connected", false)
                    db.saveSyncConfig(bootCfg)
                }
                pairs.configure(bootCfg)
            }
        }, "kasaneri-boot-sync").apply { isDaemon = true }.start()
    }

    /**
     * targetSdk 35 起 Android 15+ 强制 edge-to-edge，页面会画到状态栏、挖孔与导航条底下。
     * WebView 通过 margin 让出系统栏安全区，上下色条填充对应 insets 区域以跟随深浅主题。
     */
    private fun applyWindowInsets(root: FrameLayout) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            val bottomInset = maxOf(bars.bottom, ime.bottom)
            Log.i("KasaneriInsets", "top=${bars.top} bottom=${bars.bottom} ime=${ime.bottom} left=${bars.left} right=${bars.right}")
            (webView.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                if (lp.leftMargin != bars.left || lp.topMargin != bars.top ||
                    lp.rightMargin != bars.right || lp.bottomMargin != bottomInset) {
                    lp.setMargins(bars.left, bars.top, bars.right, bottomInset)
                    webView.layoutParams = lp
                }
            }
            (statusBarScrim?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                if (lp.height != bars.top) {
                    lp.height = bars.top
                    statusBarScrim?.layoutParams = lp
                }
            }
            (navBarScrim?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                if (lp.height != bars.bottom) {
                    lp.height = bars.bottom
                    navBarScrim?.layoutParams = lp
                }
            }
            applySystemBars(isDarkBars)
            insets
        }
    }

    /** 状态栏 / 导航栏 / 平板顶栏 Caption 跟随界面主题，深色时无白条且图标清晰。 */
    private fun applySystemBars(dark: Boolean) {
        isDarkBars = dark
        val barColor = Color.parseColor(if (dark) "#282828" else "#f3f4f6")
        val navColor = Color.parseColor(if (dark) "#1c1c1c" else "#ffffff")
        window.decorView.setBackgroundColor(barColor)
        contentRoot?.setBackgroundColor(barColor)
        statusBarScrim?.setBackgroundColor(barColor)
        navBarScrim?.setBackgroundColor(navColor)
        if (::webView.isInitialized) webView.setBackgroundColor(navColor)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setTaskDescription(
                ActivityManager.TaskDescription.Builder()
                    .setPrimaryColor(barColor)
                    .setBackgroundColor(barColor)
                    .setStatusBarColor(barColor)
                    .setNavigationBarColor(navColor)
                    .build()
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            var appearance = if (dark) 0 else mask
            if (Build.VERSION.SDK_INT >= 35) {
                val capTrans = WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND
                val capLight = WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS
                mask = mask or capTrans or capLight
                appearance = appearance or capTrans or (if (dark) 0 else capLight)
            }
            window.insetsController?.setSystemBarsAppearance(appearance, mask)
        }
        window.decorView.post {
            window.decorView.findViewById<View>(android.R.id.statusBarBackground)?.alpha = 0f
            window.decorView.findViewById<View>(android.R.id.navigationBarBackground)?.alpha = 0f
        }
    }

    /**
     * 调试包可把界面指向电脑上的预览服务，改前端不必重装：
     * `adb shell am start -n com.incremental.reading/.MainActivity -e debugUrl http://192.168.1.5:38700`
     * 也可先写进 SharedPreferences("debug").webUrl，作为默认调试地址。正式包一律走 assets。
     */
    private fun startUrl(): String {
        val bundled = CardImages.PAGE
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
        if (requestCode == LibraryTransfer.REQUEST) {
            val uri = if (resultCode == RESULT_OK) data?.data else null
            rustLibrary?.backupResult(uri) ?: libraryTransfer?.result(uri)
        } else if (requestCode == MountedRestoreTransfer.REQUEST) rustLibrary?.restoreResult(if (resultCode == RESULT_OK) data?.data else null)
        if (requestCode == ExternalTransfer.REQUEST) {
            externalTransfer?.result(if (resultCode == RESULT_OK) data?.data else null)
        }
        if (requestCode == FolderPicker.REQUEST) {
            folderPicker?.finish(if (resultCode == RESULT_OK) data?.data else null)
        }
        if (requestCode == CardImages.PICK && ::images.isInitialized) {
            images.selected(if (resultCode == RESULT_OK) data?.data else null)
        }
        if (requestCode == CardImages.CAMERA && ::images.isInitialized) {
            images.cameraResult(resultCode == RESULT_OK)
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        webView.evaluateJavascript("window.__kasaneriHandleBack ? window.__kasaneriHandleBack() : false") { result ->
            if (result != "true") {
                runOnUiThread { super.onBackPressed() }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (::syncScheduler.isInitialized) syncScheduler.setForeground(true)
    }

    override fun onStop() {
        if (::syncScheduler.isInitialized) syncScheduler.setForeground(false)
        invitation?.close()
        super.onStop()
    }

    // 仅隐藏本窗口的底部导航栏，保留状态栏、键盘避让和系统边缘手势。
    @Suppress("DEPRECATION")
    private fun hideNavigationBar() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.apply {
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsets.Type.navigationBars())
            }
        } else {
            window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideNavigationBar()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (hasWindowFocus()) hideNavigationBar()
        if (::webView.isInitialized) webView.evaluateJavascript("window.dispatchEvent(new Event('kn-theme-change'))", null)
    }

    override fun onDestroy() {
        if (::syncScheduler.isInitialized) syncScheduler.close()
        rustLibrary?.close()
        if (::rustStorage.isInitialized) rustStorage.closeAll()
        libraryTransfer?.discard()
        if (::pairs.isInitialized) pairs.close()
        invitation?.close()
        page.close()
        recovery?.close()
        super.onDestroy()
    }
}
