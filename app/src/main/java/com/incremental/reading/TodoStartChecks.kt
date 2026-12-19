package com.incremental.reading

import java.math.BigDecimal
import java.security.MessageDigest

/** 首次待办排程独立绑定正文编号，不能把它当成卡片当前到期时间。 */
internal object TodoStartChecks {
    private fun integer(raw: Any?, range: LongRange): Long {
        check(raw is Int || raw is Long)
        return (raw as Number).toLong().also { check(it in range) }
    }

    private fun originJson(origin: Map<*, *>): String {
        val fields = setOf("read", "later", "sort", "paused")
        check(origin.keys == fields || origin.keys == fields + "pending")
        // Android JSON 对象迭代顺序不固定，按桌面 todoOrigin 的构造顺序重建。
        val ordered = if ("pending" in origin) fields + "pending" else fields
        return ordered.joinToString(",", "{", "}") { key ->
            val raw = origin[key]
            val value = when (key) {
                "read" -> {
                    check(raw is Number && raw.toDouble() in 1.0..3650.0)
                    BigDecimal.valueOf(raw.toDouble()).stripTrailingZeros().toPlainString()
                }
                "paused" -> {
                    check(raw == false)
                    "false"
                }
                "pending" -> integer(raw, 1L..3650L).toString()
                else -> integer(raw, 1L..36500L).toString()
            }
            ContentChecks.quote(key) + ":" + value
        }
    }

    fun validateSeed(seed: Map<*, *>) {
        check(seed.keys == setOf("origin", "due"))
        integer(seed["due"], -8640000000000000L..8640000000000000L)
        originJson(seed["origin"] as Map<*, *>)
    }

    fun validate(id: String, value: Map<*, *>) {
        if (!value.containsKey("todoStart")) return
        val seed = value["todoStart"]
        check(value["kind"] != "folder" && value["priorityScale"] == "ascending-v1" &&
            seed is Map<*, *> && seed.keys == setOf("origin", "due", "checksum"))
        val due = integer(seed["due"], -8640000000000000L..8640000000000000L)
        val origin = seed["origin"]
        check(origin is Map<*, *>)
        val text = """["todo-start-v1","$id",$due,${originJson(origin)}]"""
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        check(seed["checksum"] == digest) { "首次待办排程与卡片版本不匹配。" }
    }
}
