package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** 仅在排程核对后换入能在离线编辑器中原样保存的标签。 */
internal object DesktopTags {
    private val states = setOf("hold", "buried", "leech", "留存判断", "留存判定", "已搁置", "Buried")
    // 桌面和离线端都用普通对象查找内置标签名，这些名称会命中继承属性。
    private val inherited = setOf("constructor", "__proto__", "propertyIsEnumerable",
        "toString", "toLocaleString", "valueOf", "hasOwnProperty", "isPrototypeOf",
        "__defineGetter__", "__defineSetter__", "__lookupGetter__", "__lookupSetter__")

    internal fun valid(tag: String): Boolean = tag.length in 1..40 && tag !in states && tag !in inherited &&
        tag.none { it.isWhitespace() || it.isISOControl() || it.code == 0xfeff } &&
        tag.toByteArray().toString(Charsets.UTF_8) == tag

    fun restore(db: SQLiteDatabase, cards: Map<String, JSONObject>, automatic: Set<String> = emptySet()) {
        val pendingLeech = automatic.toMutableSet()
        val pendingHold = cards.filterValues { it.has("retentionSource") }.keys.toMutableSet()
        val pendingBurial = cards.filterValues { it.optLong("buriedUntil", 0L) > 0L }.keys.toMutableSet()
        // 与桌面 cardTagsOp 使用相同排序。按卡片流式检查，避免逐卡查询或再建全库标签表。
        db.rawQuery("""SELECT node_id,tag,typeof(tag),length(CAST(tag AS BLOB)) FROM node_tags
            ORDER BY node_id,tag""", null).use { rows ->
            var last: String? = null
            var previous: String? = null
            while (rows.moveToNext()) {
                val id = rows.getString(0)
                val card = checkNotNull(cards[id]) { "标签没有对应的卡片，已停止换库。" }
                check(rows.getString(2) == "text") { "标签类型无效。" }
                val tag = rows.getString(1)
                val leech = tag == "leech" && (pendingLeech.remove(id) || card.get("lapses") == 0)
                val held = tag == "hold" && pendingHold.remove(id)
                val buried = tag == "buried" && pendingBurial.remove(id)
                check(held || buried || leech || tag !in states) { "卡片含尚未核对排程的状态标签，已停止换库。" }
                check((held || buried || leech || valid(tag)) && rows.getString(3).toInt() == tag.toByteArray().size &&
                    (id != last || tag != previous)) { "手动标签无法完整恢复，已停止换库。" }
                card.getJSONArray("tags").put(tag)
                last = id
                previous = tag
            }
        }
        check(pendingLeech.isEmpty()) { "自动难记记录缺少对应标签。" }
        check(pendingBurial.isEmpty()) { "搁置记录缺少对应标签。" }
        check(pendingHold.isEmpty()) { "留存记录缺少对应标签。" }
    }
}
