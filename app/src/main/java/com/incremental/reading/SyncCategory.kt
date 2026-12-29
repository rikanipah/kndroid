package com.incremental.reading

import java.net.HttpURLConnection
import java.net.URL

/** 类别取自安装包身份，不能由资料库、对端或用户配置指定。签名和共享授权仍独立校验。 */
internal object SyncCategory {
    const val HEADER = "x-kasaneri-category"
    const val PATH = "/sync/category"
    const val ERROR = "测试版与正式版不能配对或同步，请确认两端为同类应用并已更新。"
    val name = if (BuildConfig.APPLICATION_ID == "com.incremental.reading") "formal" else "test"
    val port = if (name == "test") 38643 else 38641
    val discoveryPort = port + 1
    val responseHeader = "$HEADER: $name\r\n"

    fun earlyStatus(headers: Map<String, String>, method: String, path: String): String? = when {
        headers[HEADER] != name -> "421 Misdirected Request"
        method == "OPTIONS" && path == PATH -> "204 No Content"
        else -> null
    }

    fun checkReply(connection: HttpURLConnection): Int {
        val code = connection.responseCode
        check(code != 421 && connection.getHeaderField(HEADER) == name) { ERROR }
        return code
    }
}

/** 仅在当前固定地址的客户端内复用预检结果，每次响应仍要校验类别。 */
internal class CategoryPeer(private val base: String, private val timeout: Int) {
    @Volatile private var checked = false

    private fun connect(path: String, method: String) = (URL(base + path).openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        requestMethod = method
        connectTimeout = timeout
        readTimeout = timeout
        setRequestProperty(SyncCategory.HEADER, SyncCategory.name)
    }

    fun post(path: String): HttpURLConnection {
        if (!checked) {
            val probe = connect(SyncCategory.PATH, "OPTIONS")
            try {
                check(SyncCategory.checkReply(probe) == 204) { SyncCategory.ERROR }
                checked = true
            } finally {
                probe.disconnect()
            }
        }
        return connect(path, "POST")
    }
}
