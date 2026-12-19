package com.incremental.reading

// 与 SyncChecks.kt 一起用 kotlinc 编译执行，无需 Android 设备。
fun main() {
    fun rejected(block: () -> Unit) = check(runCatching(block).exceptionOrNull() is IllegalStateException)
    fun ack(a: Any?, s: Any?, d: Any? = 0, conflicts: Int = 0, ok: Boolean? = null, error: Boolean = false) =
        SyncChecks.receipt(2, ok, error, a, s, d, conflicts)
    ack(2, 0)
    ack(0, 2)
    ack(1, 1)
    rejected { ack(1, 0) }
    rejected { ack(2, 0, ok = false) }
    rejected { ack(2, 0, error = true) }
    rejected { ack(1, 1, conflicts = 1) }
    rejected { ack(1, 1, d = 1) }
    rejected { ack(null, null) }
    rejected { ack("2", 0) }
    rejected { ack(-1, 3) }
    val ids = (1..202).map { it.toString(16).padStart(64, '0') }
    var cursor: String? = null
    for (id in ids) cursor = SyncChecks.page(cursor, listOf(id), id)
    check(SyncChecks.page(cursor, emptyList(), null) == null)
    check(SyncChecks.page(null, ids.take(200), null) == null)
    rejected { SyncChecks.page(null, ids, null) }
    rejected { SyncChecks.page(null, listOf("bad"), null) }
    rejected { SyncChecks.page(ids[0], ids.take(1), null) }
    rejected { SyncChecks.page(null, ids.take(2).reversed(), null) }
    rejected { SyncChecks.page(null, ids.take(2), ids[0]) }
    rejected { SyncChecks.page(null, emptyList(), ids[0]) }
    println("PASS receipt and cursor checks")
}