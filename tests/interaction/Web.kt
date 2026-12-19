package android.webkit

annotation class JavascriptInterface

class WebView(val url: String, private val script: (String) -> String) {
    fun evaluateJavascript(code: String, callback: ((String) -> Unit)?) {
        val result = script(code)
        callback?.invoke(result)
    }
}
