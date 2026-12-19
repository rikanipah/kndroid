package android.app

import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** 只替代系统窗口及主线程调度。按钮回调、页面检查和换库线程均由应用代码创建。 */
class Activity(val noBackupFilesDir: File) {
    val isFinishing = false
    val isDestroyed = false
    fun hasWindowFocus() = true
    var recreated = false
    fun recreate() { recreated = true }
    var dialog: AlertDialog? = null
    var toast = ""
    private val callbacks = LinkedBlockingQueue<() -> Unit>()
    fun runOnUiThread(callback: () -> Unit) { callbacks.add(callback) }
    fun dispatch() {
        checkNotNull(callbacks.poll(25, TimeUnit.SECONDS)) { "等待原生回调超时" }.invoke()
    }
    fun click(label: String) {
        val current = checkNotNull(dialog) { toast }
        val action = checkNotNull(current.buttons[label]) { current.title }
        action(current, 0)
        current.dismiss()
    }
}

class AlertDialog(private val activity: Activity) {
    var title = ""
    var message = ""
    val buttons = mutableMapOf<String, (AlertDialog, Int) -> Unit>()
    var cancel: ((AlertDialog) -> Unit)? = null
    var cancelable = true
    fun dismiss() {
        if (activity.dialog === this) activity.dialog = null
    }
    class Builder(private val activity: Activity) {
        private val box = AlertDialog(activity)
        fun setTitle(value: String) = apply { box.title = value }
        fun setMessage(value: String) = apply { box.message = value }
        fun setOnCancelListener(action: (AlertDialog) -> Unit) = apply { box.cancel = action }
        fun setCancelable(value: Boolean) = apply { box.cancelable = value }
        fun setPositiveButton(text: String, action: (AlertDialog, Int) -> Unit) = apply { box.buttons[text] = action }
        fun setNegativeButton(text: String, action: (AlertDialog, Int) -> Unit) = apply { box.buttons[text] = action }
        fun setNeutralButton(text: String, action: (AlertDialog, Int) -> Unit) = apply { box.buttons[text] = action }
        fun show() = box.also { activity.dialog = it }
    }
}
