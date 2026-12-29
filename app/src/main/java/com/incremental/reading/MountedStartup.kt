package com.incremental.reading

import java.io.File

internal object MountedStartup {
    class Started(val active: LibraryRegistry.Entry, val bridge: RustLibraryBridge?)

    // null 专用于旧登记。挂载失败必须终止启动，不能回退到同名 SQLite。
    fun <T : Any> resolve(mountedV48: Boolean, packageName: String, bundled: Boolean, mount: () -> T?): T? {
        if (!mountedV48) return null
        check(packageName == "com.incremental.reading.kn" || packageName == "com.incremental.reading") { "V48 挂载库包名无效。" }
        check(bundled) { "V48 挂载库仅允许使用内置页，请关闭调试网址。" }
        return checkNotNull(mount()) { "V48 挂载库目录缺失或无效，已停止打开。" }
    }

    /** 后台线程解析资料库并返回 Future，主线程可同时创建 WebView。 */
    fun startAsync(
        libraries: LibraryRegistry, page: LibraryPage, filesDir: File, packageName: String, entry: String,
        onTheme: (Boolean) -> Unit,
    ): java.util.concurrent.FutureTask<Started> {
        val task = java.util.concurrent.FutureTask { start(libraries, page, filesDir, packageName, entry, onTheme) }
        Thread(task, "kasaneri-boot-start").start()
        return task
    }

    /** 供后台线程调用：解析当前资料库并在需要时打开挂载桥，与主线程创建 WebView 并行。 */
    fun start(
        libraries: LibraryRegistry, page: LibraryPage, filesDir: File, packageName: String, entry: String,
        onTheme: (Boolean) -> Unit,
    ): Started {
        val active = libraries.startupEntry(entry == CardImages.PAGE)
        if (active.mountedV48) FormalMountedMigration.promoteMounted(filesDir, active.id)
        val bridge = resolve(active.mountedV48, packageName, entry == CardImages.PAGE) {
            RustLibraryBridge.mounted(page, filesDir, libraries, active, onTheme)
        }
        return Started(active, bridge)
    }
}
