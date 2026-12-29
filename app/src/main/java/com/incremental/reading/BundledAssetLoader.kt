package com.incremental.reading

import android.content.res.AssetManager
import android.net.Uri
import android.webkit.WebResourceResponse

/**
 * 以 https://kasaneri.app/mobile/ 映射内置 assets，启用 Chromium V8 字节码缓存（Code Cache）与 HTTP 缓存，
 * 避免 file:// 协议每次冷启动重复解析编译离线 JS。
 */
internal object BundledAssetLoader {
    fun intercept(assets: AssetManager, uri: Uri?): WebResourceResponse? {
        if (uri == null || uri.scheme != "https" || uri.host != "kasaneri.app") return null
        val rel = uri.path?.removePrefix("/")?.takeIf { it.isNotEmpty() && !it.contains("..") } ?: return null
        val stream = try {
            assets.open(rel)
        } catch (_: Exception) {
            return null
        }
        val mime = when {
            rel.endsWith(".html", true) -> "text/html"
            rel.endsWith(".js", true) -> "application/javascript"
            rel.endsWith(".css", true) -> "text/css"
            rel.endsWith(".woff2", true) -> "font/woff2"
            rel.endsWith(".woff", true) -> "font/woff"
            rel.endsWith(".svg", true) -> "image/svg+xml"
            rel.endsWith(".png", true) -> "image/png"
            rel.endsWith(".json", true) -> "application/json"
            else -> "application/octet-stream"
        }
        val isHtml = rel.endsWith(".html", true)
        val headers = HashMap<String, String>(4)
        headers["Cache-Control"] = if (isHtml) "no-cache" else "public, max-age=31536000, immutable"
        headers["X-Content-Type-Options"] = "nosniff"
        val encoding = if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json") {
            "utf-8"
        } else {
            null
        }
        return WebResourceResponse(mime, encoding, 200, "OK", headers, stream)
    }
}
