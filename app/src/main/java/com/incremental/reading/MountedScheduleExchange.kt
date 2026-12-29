package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/**
 * 排程裁决的双向网络批次适配：对齐桌面 `src/sync/runtime/peer-protocol.ts` 第 358 段的 `/sync/decisions` 流程。
 *
 * 与桌面一致，先读双方快照：本机裁决由 Rust `mobileSyncDecisionsCollect`（入参 `{}`）收集为 JSONArray；
 * 对端裁决由 `POST /sync/decisions {choiceRounds:1,studyChanges:1}` 的 `decisions` 字段返回。
 * 先互推本方快照（本机 → `POST /sync/decisions {decisions:...}`，对端 → Rust
 * `mobileSyncDecisionsApply {decisions:...}`），再按同一快照双向应用，单批上限 200 条。
 * 仅做批次编排与回执校验；裁决合法性、冲突与争议处理全部由共享 Rust 核心决定，错误与无效回执不吞、累积后统一抛出。
 *
 * @param post 已鉴权 POST：`{ path, body -> client.post(path, body) }`，或注入的已鉴权替身。
 * @param storage 受会话保护的存储回调：`{ op, args -> data }`，调用 Rust 决策入口并返回 `data`。
 */
internal class MountedScheduleExchange(
    private val post: (String, JSONObject) -> JSONObject,
    private val storage: (String, JSONObject) -> Any,
) {
    /** 执行一次双向排程裁决交换，返回本机实际已应用条数；任一批次错误或异常回执不吞，累积后抛出。 */
    fun exchange(): Int {
        val own = storage(OP_COLLECT, JSONObject()) as? JSONArray ?: throw IllegalStateException(INVALID)
        val remote = post(DECISIONS, JSONObject().put("choiceRounds", 1).put("studyChanges", 1))
            .opt("decisions") as? JSONArray ?: throw IllegalStateException(INVALID)
        val errors = LinkedHashSet<String>()
        // 桌面先读双方快照再互推，避免边推边拉造成裁决回合撕裂；两侧各自按 200 条分批。
        for (start in 0 until own.length() step BATCH) {
            val batch = JSONArray()
            for (i in start until minOf(start + BATCH, own.length())) batch.put(own.get(i))
            val reply = post(DECISIONS, JSONObject().put("decisions", batch))
            collectErrors(reply, errors)
            readApplied(reply)
        }
        var pulled = 0
        for (start in 0 until remote.length() step BATCH) {
            val batch = JSONArray()
            for (i in start until minOf(start + BATCH, remote.length())) batch.put(remote.get(i))
            val reply = storage(OP_APPLY, JSONObject().put("decisions", batch)) as? JSONObject
                ?: throw IllegalStateException(INVALID)
            collectErrors(reply, errors)
            pulled += readApplied(reply)
        }
        if (errors.isNotEmpty()) throw IllegalStateException(errors.joinToString(" "))
        return pulled
    }

    private fun readApplied(result: JSONObject): Int {
        val value = result.opt("applied")
        if (value == null || value == JSONObject.NULL) throw IllegalStateException(INVALID)
        val number = MountedSyncTransport.safeInteger(value) ?: throw IllegalStateException(INVALID)
        check(number in 0..Int.MAX_VALUE.toLong()) { INVALID }
        return number.toInt()
    }

    private fun collectErrors(result: JSONObject, errors: MutableSet<String>) {
        val list = result.opt("errors") ?: return
        check(list is JSONArray) { INVALID }
        for (i in 0 until list.length()) {
            val value = list.get(i)
            check(value is String) { INVALID }
            if (value.isNotEmpty()) errors.add(value)
        }
    }

    companion object {
        private const val DECISIONS = "/sync/decisions"
        private const val OP_COLLECT = "mobileSyncDecisionsCollect"
        private const val OP_APPLY = "mobileSyncDecisionsApply"
        const val BATCH = 200
        private const val INVALID = "同步数据无效。"
    }
}
