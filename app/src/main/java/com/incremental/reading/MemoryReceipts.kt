package com.incremental.reading

import org.json.JSONArray

/** 桌面清理旧事件只保留编号。核对同步索引时，原始索引行与重建后的行可能使用不同类别。 */
internal class MemoryReceipts(active: Set<String>) {
    private val live = active.toMutableSet()
    private val retired = hashSetOf<String>()
    val ids = JSONArray()

    fun add(id: String?) {
        check(id != null && pattern.matches(id) && id !in live && retired.add(id)) {
            "已清理事件编号无效、重复或仍在使用。"
        }
        ids.put(id)
    }

    fun consume(kind: String?, id: String?): Boolean = when (kind) {
        "memory" -> live.remove(id) || retired.remove(id)
        "retired" -> retired.remove(id)
        else -> false
    }

    fun verify() {
        check(live.isEmpty() && retired.isEmpty()) { "关系事件或清理回执缺少同步索引。" }
    }

    companion object {
        private val pattern = Regex("memory:[0-9a-f]{64}")

        fun verifyRemote(saved: JSONArray?, remote: Set<String>) {
            if (saved == null) return
            val seen = hashSetOf<String>()
            for (i in 0 until saved.length()) {
                val id = saved.get(i)
                check(id is String && pattern.matches(id) && seen.add(id) && id in remote) {
                    "桌面清理回执与回溯记录不一致，已停止同步。"
                }
            }
        }
    }
}
