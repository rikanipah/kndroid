package android.widget

import android.app.Activity

class Toast(private val activity: Activity, private val text: String) {
    fun show() { activity.toast = text }
    companion object {
        const val LENGTH_LONG = 1
        fun makeText(activity: Activity, text: String, duration: Int) = Toast(activity, text)
    }
}
