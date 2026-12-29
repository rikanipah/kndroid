package com.incremental.reading

import org.json.JSONObject

/** 仅适配已验证的本库代次与在线来源，祖先关系由 kn-sync 判定。 */
internal object ForceLineage {
    private fun belongs(binding: JSONObject, sharedId: String): Boolean =
        binding.optJSONObject("route")?.optString("sharedId") == sharedId ||
            (!binding.has("route") && binding.optString("forceSharedId") == sharedId)

    fun generation(sharedId: String, binding: JSONObject?, offer: JSONObject?): String? {
        val current = offer?.takeIf { it.optString("sharedId") == sharedId }
        val source = when {
            binding == null -> current
            belongs(binding, sharedId) -> binding
            // 旧发起端可能只有代次，必须由本库同代分发记录佐证。
            !binding.has("route") && !binding.has("forceSharedId") ->
                current?.takeIf { it.optString("generation") == binding.optString("generation") }
            else -> null
        }
        return source?.optString("generation")?.takeIf { Regex("[a-f0-9]{64}").matches(it) }
    }

    // 仅在原生确认已绑定目标、代次和摘要后，允许同库切换传输来源。
    // 调用方还须核对当前邀请及配对设备，普通恢复不得切换来源。
    fun priorCounts(binding: JSONObject?, route: JSONObject, selectedPeer: String?): JSONObject {
        if (binding == null) return JSONObject()
        val shared = route.getString("sharedId")
        val old = binding.optJSONObject("route")
        val origin = binding.optString("backup").endsWith("-force.kn")
        check(belongs(binding, shared)) { "本机恢复记录与共享库不一致。" }
        if (old != null) check(old.getString("deviceId") == route.getString("deviceId"))
        else check(origin && !binding.has("route"))
        if (selectedPeer != null) check(selectedPeer == route.getString("targetId"))
        else check(old != null && old.getString("targetId") == route.getString("targetId"))
        if (origin && !binding.has("counts")) return JSONObject()
        return binding.getJSONObject("counts")
    }

    /** 只切换本次请求的授权，保留原始恢复来源及本库代次。 */
    fun session(binding: JSONObject, route: JSONObject, local: String, address: String): JSONObject {
        check(belongs(binding, route.getString("sharedId")) && route.getString("deviceId") == local)
        check(route.getString("targetId") != local && route.getString("inviteId").isNotBlank())
        return JSONObject(binding.toString()).put("route", route).put("address", address)
    }

    fun record(binding: JSONObject, offer: JSONObject) {
        if (!offer.optBoolean("force")) return
        check(binding.getString("generation") == offer.getString("generation"))
        binding.put("forceSharedId", offer.getString("sharedId"))
            .put("forceParents", offer.getJSONArray("parents"))
    }

    fun local(sharedId: String, binding: JSONObject?, offer: JSONObject?): JSONObject? {
        val id = generation(sharedId, binding, offer) ?: return null
        val parents = binding?.takeIf { it.optString("forceSharedId") == sharedId }?.optJSONArray("forceParents")
            ?: offer?.takeIf { it.optBoolean("force") && it.optString("sharedId") == sharedId &&
                it.optString("generation") == id }?.optJSONArray("parents") ?: return null
        return JSONObject().put("generation", id).put("parents", parents)
    }

    fun attach(entry: JSONObject, sharedId: String, local: JSONObject?, offer: JSONObject) {
        check(offer.optString("sharedId") == sharedId) { "共享资料库不一致，请重新核对。" }
        entry.put("localLineage", local).put("parents", offer.optJSONArray("parents"))
    }
}
