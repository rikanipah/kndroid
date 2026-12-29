package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject

/** 约束手机端可声明的刻度、桌面能力和可确认的学习事件。 */
internal object SyncProtocol {
    const val ASCENDING = "ascending-v1"

    fun priorityScale(snapshot: JSONObject): String {
        val declared = snapshot.opt("priorityScale")
        check(declared == null || declared == ASCENDING) { "本机优先度刻度尚未转换，已暂停同步。" }
        val cards = snapshot.getJSONArray("cards")
        for (i in 0 until cards.length()) {
            val card = cards.getJSONObject(i)
            if (card.isNull("priority")) continue
            val priority = card.get("priority")
            check(priority is Int && priority in 0..10 && (declared == ASCENDING || priority == 5)) {
                "无法确认旧卡片的优先度刻度，已暂停同步。"
            }
        }
        return ASCENDING
    }

    fun checkPeer(peer: JSONObject, version: String, device: String, scale: String, now: Long) {
        if (scale == ASCENDING) {
            RustSyncHost.tryCheckPeer(peer, version, device, now)?.let { result ->
                result.getOrThrow()
                return
            }
        }
        val remote = peer.opt("deviceId")
        check(peer.opt("app") == "leafloop" && peer.opt("version") == version &&
            peer.opt("priorityScale") == scale && remote is String && remote.isNotBlank() && remote != device) {
            "对端身份、版本或优先度声明不一致。"
        }
        check(listOf("contentVersions", "studyChanges", "eventReceipts", "discardReceipts")
            .all { peer.opt(it) == 1 }) { "对端未提供完整的内容和事件回执能力。" }
        val clock = peer.opt("now")
        check((clock is Long || clock is Int) && (clock as Number).toLong() in (now - 120000)..(now + 120000)) {
            "对端时间无效或时钟相差超过两分钟，请校准后重试。"
        }
    }

    fun activeIds(reply: JSONObject, protected: Set<String>, saved: JSONArray? = null): Set<String> {
        fun read(key: String): Set<String> {
            val array = reply.getJSONArray(key)
            val result = linkedSetOf<String>()
            for (i in 0 until array.length()) {
                val id = array.get(i)
                check(id is String && id.isNotBlank() && result.add(id)) { "对端事件编号无效或重复。" }
            }
            return result
        }
        val ids = read("ids")
        val retired = read("retiredIds")
        check(ids.containsAll(retired) && protected.none { it in retired }) {
            "对端未确认全部待发记录，或记录已被撤销。"
        }
        MemoryReceipts.verifyRemote(saved, retired)
        return ids - retired
    }

    fun checkIncoming(op: JSONObject) {
        val kind = op.opt("kind")
        if (kind == "fsrs") {
            ReviewReplay.validate(op)
            return
        }
        check(kind == "memory" && op.opt("scope") in
            setOf("review_deck", "review_deck_card", "prerequisite", "relation")) {
            "对端含暂不支持的学习或关系事件，已保留本机记录。"
        }
    }

    fun checkEcho(sent: JSONObject, received: JSONObject) {
        val fields = listOf("id", "kind", "nodeId", "reviewedAt", "action", "rating", "algorithmVersion",
            "beforeState", "afterState", "details", "undoneAt")
        check(sent.opt("kind") in setOf("fsrs", "reading", "schedule") && fields.all { key ->
            val expected = sent.opt(key) ?: JSONObject.NULL
            received.has(key) && expected == received.get(key)
        }) { "对端同编号的学习记录与本机不一致，已保留待发记录。" }
    }
}
