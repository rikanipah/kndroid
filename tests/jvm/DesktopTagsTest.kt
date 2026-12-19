package com.incremental.reading

fun main() {
    for (tag in listOf("重点", "预习/生词", "a+b", "A", "a", "📚".repeat(20), "题".repeat(40))) {
        check(DesktopTags.valid(tag)) { tag }
    }
    for (tag in listOf("", "a b", "空　格", "a\nb", "a\u0000", "\ufeff", "\ud800", "题".repeat(41),
        "📚".repeat(21), "hold", "buried", "leech", "留存判断", "留存判定", "已搁置", "Buried",
        "toString", "__proto__", "constructor", "hasOwnProperty")) {
        check(!DesktopTags.valid(tag)) { tag }
    }
    println("PASS manual tags, UTF-16 length, state labels, reserved names and invalid characters")
}
