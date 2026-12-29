package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** 本库本机保留范围。旧库没有键时沿用默认值，非法值不能触发缩短清理。 */
internal data class LocalRetention(val snapshotHours: Int = 24, val archiveDays: Int = 7, val protectionCount: Int = 3, val archiveDayStartMinutes: Int = 0) {
    init {
        require(snapshotHours in 1..87600 && archiveDays in 1..3650 && protectionCount in 1..1000 && archiveDayStartMinutes in 0..1439) { "保留范围超出限制。" }
    }
    val duration get() = snapshotHours * 3600000L
    fun json() = JSONObject().put("snapshotHours", snapshotHours).put("archiveDays", archiveDays)
        .put("protectionCount", protectionCount).put("archiveDayStartMinutes",archiveDayStartMinutes).toString()
    companion object {
        const val key = "localRetention"
        fun read(sql: SQLiteDatabase) = sql.readKv(key)?.let { parse(it) } ?: LocalRetention()
        fun parse(settingsJson: String): LocalRetention {
            val obj = JSONObject(settingsJson)
            val hasCutoff = obj.has("archiveDayStartMinutes")
            check(obj.length() == if (hasCutoff) 4 else 3)
            return LocalRetention(obj.get("snapshotHours") as Int, obj.get("archiveDays") as Int, obj.get("protectionCount") as Int,
                if (hasCutoff) obj.get("archiveDayStartMinutes") as Int else 0)
        }
    }
}
