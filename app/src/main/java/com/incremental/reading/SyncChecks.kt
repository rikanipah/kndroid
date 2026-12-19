package com.incremental.reading

internal object SyncChecks {
    private val versionId = Regex("[a-f0-9]{64}")

    fun receipt(size: Int, ok: Any?, error: Boolean, applied: Any?, skipped: Any?, deferred: Any?, conflicts: Int) {
        check((ok == null || ok == true) && !error && deferred == 0 && conflicts == 0 &&
            applied is Int && applied in 0..size && skipped == size - applied) {
            "对端未完整接收事件，已保留待发记录。"
        }
    }

    fun page(previous: String?, ids: List<String>, next: String?): String? {
        var last = previous.orEmpty()
        check(ids.size <= 200)
        for (id in ids) {
            check(versionId.matches(id) && id > last) { "卡片版本分页重复或顺序错误。" }
            last = id
        }
        check(next == null || (ids.isNotEmpty() && next == last)) { "卡片版本分页游标无效。" }
        return next
    }
}