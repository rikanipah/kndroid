package com.incremental.reading

import org.json.JSONObject

/** 桌面只对搁置切换提供同毫秒序号，截止时间最多相隔两天。 */
internal object DesktopBurials {
    fun order(info: JSONObject, payload: JSONObject): Int {
        val order = info.opt("burialOrder") as? Int
        check(order != null && order > 0 && payload.length() == 4) { "搁置事件无效。" }
        return order
    }

    fun deadline(at: Long, after: JSONObject): Long {
        val end = after.opt("buriedUntil") as? Long
        check(end != null && end > at && end - at <= 172800000L &&
            end <= 9007199254740991L) { "搁置截止时间无效。" }
        return end
    }
}
