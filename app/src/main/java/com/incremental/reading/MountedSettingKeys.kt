package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 跨页只收集裁决键，避免向 JNI 回传整套设置或逐条调用。 */
internal class MountedSettingKeys {
    private val items = JSONArray()

    fun add(conflicts: JSONArray) {
        for (i in 0 until conflicts.length()) {
            val key = conflicts.optJSONObject(i)?.optJSONObject("local")?.opt("key")
            items.put(JSONObject().put("local", JSONObject().put("key", key)))
        }
    }

    fun count(): Int {
        if (items.length() == 0) return 0
        val result = CoreNative.callDomain("countSyncSettingsConflicts", JSONObject().put("items", items))
        return (result as Number).toInt()
    }
}
