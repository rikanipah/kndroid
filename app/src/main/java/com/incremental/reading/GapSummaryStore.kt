package com.incremental.reading

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 安卓运行态对象级差距/回执索引（对齐桌面 `src/sync/runtime/gap-protocol.ts` 与安卓 `web/src/sync-gap.ts`）。
 *
 * 按 `sharedId + deviceId` 隔离持久化在 `stateDir/gap-index.json`：同代 `confirmed` 取并集、
 * `pending` 刷新，换代清旧进度；损坏文件降级为空索引，不伪造零。无真实对象 id 证据时
 * [summary] 返回 `null`，由状态输出省略 `gapSummary`。
 */
internal class GapSummaryStore(
    private val stateDir: File,
    private val localDeviceId: String? = null,
    private val gapCall: ((String, JSONObject) -> JSONObject)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Receipt(
        val deviceId: String,
        val indexId: String,
        val confirmed: Set<String>,
        val pendingSend: Set<String>,
        val pendingReceive: Set<String>,
        val pendingApply: Set<String>,
        val at: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("deviceId", deviceId)
            .put("indexId", indexId)
            .put("confirmed", jsonArray(confirmed))
            .put("pendingSend", jsonArray(pendingSend))
            .put("pendingReceive", jsonArray(pendingReceive))
            .put("pendingApply", jsonArray(pendingApply))
            .put("at", at)
    }

    data class LocalEvidence(val indexId: String, val confirmed: Set<String>, val pendingSend: Set<String> = emptySet())

    private data class Library(val sharedId: String, val devices: MutableList<Receipt>)

    private val file: File get() = File(stateDir, FILE_NAME)
    private val lock = Any()

    fun recordReceipt(sharedId: String, receipt: Receipt): Receipt {
        require(sharedId.isNotEmpty() && receipt.deviceId.isNotEmpty()) { "sharedId 与 deviceId 不能为空" }
        return synchronized(lock) {
            val index = load()
            val devices = index.firstOrNull { it.sharedId == sharedId }?.devices
                ?: mutableListOf<Receipt>().also { index.add(Library(sharedId, it)) }
            val pos = devices.indexOfFirst { it.deviceId == receipt.deviceId }
            val old = if (pos >= 0) devices[pos] else null
            val rust = callGap("mergeGapReceipt", JSONObject()
                .put("existing", old?.toJson() ?: JSONObject.NULL).put("incoming", receipt.toJson()))
            val parsed = rust?.let {
                Receipt(it.optString("deviceId"), it.optString("indexId"),
                    normalizeIds(it.opt("confirmed")).toSet(), normalizeIds(it.opt("pendingSend")).toSet(),
                    normalizeIds(it.opt("pendingReceive")).toSet(), normalizeIds(it.opt("pendingApply")).toSet(),
                    it.optLong("at"))
            }
            val merged = parsed ?: if (old != null && old.indexId == receipt.indexId) {
                receipt.copy(
                    confirmed = mergeSorted(old.confirmed, receipt.confirmed),
                    at = maxOf(old.at, receipt.at),
                )
            } else receipt.copy(confirmed = receipt.confirmed.toSortedSet())
            if (pos >= 0) devices[pos] = merged else devices.add(merged)
            save(index)
            merged
        }
    }

    /**
     * 按桌面 `recordContentGapReceipt` 口径写入同代回执；缺少真实对象 id 或索引代次时返回 `null`，
     * 不写盘、不伪造零。`peerIds` 为对端索引全量 id，`receivedIds` 为本轮实际读取到的 id，
     * `appliedIds` 为无冲突且无待处理时本机已应用的 id。
     */
    fun recordContentGap(
        sharedId: String,
        localDeviceId: String,
        peerDeviceId: String,
        content: MountedContentExchange.ContentGapFields,
    ): JSONObject? {
        if (sharedId.isBlank() || localDeviceId.isBlank() || peerDeviceId.isBlank()) return null
        val indexId = content.peerIndexId?.trim().orEmpty()
        if (indexId.isEmpty()) return null
        val peerIds = normalizeIds(content.peerIds).toSet()
        val received = normalizeIds(content.receivedIds).toSet()
        val applied = normalizeIds(content.appliedIds).toSet()
        val appliedSet = applied.toSet()
        val at = clock()
        synchronized(lock) {
            recordReceipt(sharedId, Receipt(
                deviceId = peerDeviceId, indexId = indexId, confirmed = peerIds.toSet(),
                pendingSend = emptySet(), pendingReceive = emptySet(),
                pendingApply = received.filter { it !in appliedSet }.toSet(), at = at,
            ))
            recordReceipt(sharedId, Receipt(
                deviceId = localDeviceId, indexId = indexId, confirmed = applied.toSet(),
                pendingSend = emptySet(), pendingReceive = emptySet(), pendingApply = emptySet(), at = at,
            ))
        }
        return summary(sharedId)
    }

    /** 输出与桌面/web `GapSummary` 兼容的 JSON；无回执或本机无有效索引证据时返回 `null`。 */
    fun summary(sharedId: String, local: LocalEvidence? = null): JSONObject? {
        if (sharedId.isBlank()) return null
        val devices = synchronized(lock) {
            load().firstOrNull { it.sharedId == sharedId }?.devices?.map { it.copy() } ?: emptyList()
        }
        if (devices.isEmpty()) return null
        val evidence = localEvidence(devices, local)
        if (evidence.indexId.isEmpty()) return null
        // 本机有效索引 confirmed 与本机新改动 pendingSend 均视为本机已具备，进入逐设备差额与并集（不折零）。
        val localIds = evidence.confirmed + evidence.pendingSend
        val rust = callGap("summarizeGap", JSONObject()
            .put("sharedId", sharedId).put("localIndexId", evidence.indexId)
            .put("localIds", jsonArray(localIds))
            .put("receipts", JSONArray(devices.map { it.toJson() })))
        if (rust != null && rust.has("devices")) return rust
        val rows = JSONArray()
        val sendRows = ArrayList<Pair<String, Set<String>>>()
        val receiveRows = ArrayList<Pair<String, Set<String>>>()
        val applyRows = ArrayList<Pair<String, Set<String>>>()
        var unknownDevices = 0
        for (receipt in devices) {
            if (receipt.indexId != evidence.indexId) {
                rows.put(JSONObject()
                    .put("deviceId", receipt.deviceId)
                    .put("indexId", receipt.indexId)
                    .put("comparable", false)
                    .put("pendingSend", JSONObject.NULL)
                    .put("pendingReceive", JSONObject.NULL)
                    .put("pendingApply", JSONObject.NULL)
                    .put("unknown", true)
                    .put("pendingSendIds", JSONArray())
                    .put("pendingReceiveIds", JSONArray())
                    .put("pendingApplyIds", JSONArray())
                    .put("at", receipt.at))
                unknownDevices++
                continue
            }
            val diff = gapDiff(evidence.indexId, receipt.indexId, localIds, receipt.confirmed)
            val pendingSendIds = mergeSorted(diff.missingRemotely.toSet(), receipt.pendingReceive)
                .filter { it in localIds }.toSortedSet()
            val pendingReceiveIds = mergeSorted(diff.missingLocally.toSet(), receipt.pendingSend)
                .filter { it !in localIds }.toSortedSet()
            val pendingApplyIds = receipt.pendingApply.toSortedSet()
            rows.put(JSONObject()
                .put("deviceId", receipt.deviceId)
                .put("indexId", receipt.indexId)
                .put("comparable", true)
                .put("pendingSend", pendingSendIds.size)
                .put("pendingReceive", pendingReceiveIds.size)
                .put("pendingApply", pendingApplyIds.size)
                .put("unknown", false)
                .put("pendingSendIds", jsonArray(pendingSendIds))
                .put("pendingReceiveIds", jsonArray(pendingReceiveIds))
                .put("pendingApplyIds", jsonArray(pendingApplyIds))
                .put("at", receipt.at))
            sendRows.add(receipt.deviceId to pendingSendIds)
            receiveRows.add(receipt.deviceId to pendingReceiveIds)
            applyRows.add(receipt.deviceId to pendingApplyIds)
        }
        val sendCounts = gapCounts(sendRows.map { Triple(it.first, it.second, emptySet()) })
        val receiveCounts = gapCounts(receiveRows.map { Triple(it.first, it.second, emptySet()) })
        val applyCounts = gapCounts(applyRows.map { Triple(it.first, it.second, emptySet()) })
        val unionCounts = gapCounts(sendRows.indices.map { i ->
            Triple(sendRows[i].first, sendRows[i].second + receiveRows[i].second + applyRows[i].second, emptySet())
        })
        return JSONObject()
            .put("sharedId", sharedId)
            .put("localIndexId", evidence.indexId)
            .put("devices", rows)
            .put("totals", JSONObject()
                .put("pendingSend", sendCounts.first)
                .put("pendingReceive", receiveCounts.first)
                .put("pendingApply", applyCounts.first)
                .put("totalUnion", unionCounts.first)
                .put("unfinishedDevices", unionCounts.second)
                .put("unknownDevices", unknownDevices)
                .put("complete", unknownDevices == 0))
    }

    private fun localEvidence(devices: List<Receipt>, override: LocalEvidence?): LocalEvidence {
        if (override != null) return LocalEvidence(override.indexId, override.confirmed.toSortedSet(), override.pendingSend.toSortedSet())
        val own = localDeviceId?.let { id -> devices.firstOrNull { it.deviceId == id } }
        if (own != null) return LocalEvidence(own.indexId, own.confirmed, own.pendingSend)
        val groups = devices.groupBy { it.indexId }
        val dominant = groups.values.maxWith(compareBy<List<Receipt>> { it.size }
            .thenBy { list -> list.maxOfOrNull { it.at } ?: 0L })
        return LocalEvidence(dominant.first().indexId, dominant.flatMap { it.confirmed }.toSortedSet(),
            dominant.flatMap { it.pendingSend }.toSortedSet())
    }

    private fun callGap(op: String, args: JSONObject): JSONObject? {
        val call = gapCall ?: return null
        val raw = runCatching { call(op, args) }.getOrNull() ?: return null
        return raw.optJSONObject("data") ?: raw
    }

    private fun gapDiff(
        localIndexId: String,
        remoteIndexId: String,
        localIds: Set<String>,
        remoteIds: Set<String>,
    ): GapDiff {
        val call = gapCall
        if (call == null) {
            if (localIndexId.isEmpty() || remoteIndexId.isEmpty() || localIndexId != remoteIndexId) {
                return GapDiff(false, emptyList(), emptyList())
            }
            return GapDiff(
                comparable = true,
                missingLocally = (remoteIds - localIds).toSortedList(),
                missingRemotely = (localIds - remoteIds).toSortedList(),
            )
        }
        val args = JSONObject()
            .put("localIndexId", localIndexId)
            .put("remoteIndexId", remoteIndexId)
            .put("localIds", jsonArray(localIds))
            .put("remoteIds", jsonArray(remoteIds))
        val result = callGap("gapDiff", args) ?: return GapDiff(false, emptyList(), emptyList())
        if (!result.optBoolean("comparable", false)) return GapDiff(false, emptyList(), emptyList())
        return GapDiff(
            comparable = true,
            missingLocally = normalizeIds(result.opt("missingLocally")),
            missingRemotely = normalizeIds(result.opt("missingRemotely")),
        )
    }

    private fun gapCounts(devices: List<Triple<String, Set<String>, Set<String>>>): Pair<Int, Int> {
        val call = gapCall
        if (call != null) {
            val items = JSONArray()
            for ((deviceId, itemsA, itemsB) in devices) {
                items.put(JSONObject()
                    .put("deviceId", deviceId)
                    .put("items", jsonArray(itemsA + itemsB)))
            }
            val result = callGap("gapCounts", JSONObject().put("devices", items))
            val totalUnion = result?.optInt("totalUnion", -1)?.takeIf { it >= 0 }
            val unfinished = result?.optInt("unfinishedDevices", -1)?.takeIf { it >= 0 }
            if (totalUnion != null && unfinished != null) return totalUnion to unfinished
        }
        val perDevice = LinkedHashMap<String, MutableSet<String>>()
        for ((deviceId, itemsA, itemsB) in devices) {
            perDevice.getOrPut(deviceId) { HashSet() }.apply { addAll(itemsA); addAll(itemsB) }
        }
        val union = HashSet<String>()
        var unfinished = 0
        for (ids in perDevice.values) {
            union.addAll(ids)
            if (ids.isNotEmpty()) unfinished++
        }
        return union.size to unfinished
    }

    private fun load(): MutableList<Library> = synchronized(lock) {
        val f = file
        if (!f.isFile) return mutableListOf()
        val parsed = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return mutableListOf()
        if (parsed.optInt("schemaVersion", -1) != SCHEMA_VERSION) return mutableListOf()
        val rawLibraries = parsed.optJSONArray("libraries") ?: return mutableListOf()
        val out = mutableListOf<Library>()
        for (i in 0 until rawLibraries.length()) {
            val lib = rawLibraries.optJSONObject(i) ?: return mutableListOf()
            val sharedId = lib.optString("sharedId", "")
            val rawDevices = lib.optJSONArray("devices") ?: return mutableListOf()
            if (sharedId.isEmpty()) return mutableListOf()
            val devices = mutableListOf<Receipt>()
            for (j in 0 until rawDevices.length()) {
                val receipt = rawDevices.optJSONObject(j)?.let(::normalizeReceipt) ?: return mutableListOf()
                devices.add(receipt)
            }
            out.add(Library(sharedId, devices))
        }
        out
    }

    private fun save(index: List<Library>) = synchronized(lock) {
        val dir = stateDir.apply { mkdirs() }
        val root = JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("libraries", JSONArray().apply {
                for (lib in index) {
                    put(JSONObject()
                        .put("sharedId", lib.sharedId)
                        .put("devices", JSONArray().apply {
                            for (receipt in lib.devices) put(receipt.toJson())
                        }))
                }
            })
        val tmp = File.createTempFile("gap-index-", ".tmp", dir)
        try {
            tmp.writeText(root.toString())
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private data class GapDiff(val comparable: Boolean, val missingLocally: List<String>, val missingRemotely: List<String>)

    companion object {
        private const val FILE_NAME = "gap-index.json"
        private const val SCHEMA_VERSION = 1

        fun normalizeIds(value: Any?): List<String> {
            if (value !is JSONArray) return emptyList()
            val out = HashSet<String>()
            for (i in 0 until value.length()) {
                val id = value.opt(i) as? String
                if (!id.isNullOrEmpty()) out.add(id)
            }
            return out.toSortedList()
        }

        private fun jsonArray(ids: Collection<String>): JSONArray = JSONArray().apply {
            for (id in ids.toSortedSet()) put(id)
        }

        private fun mergeSorted(a: Collection<String>, b: Collection<String>): Set<String> = (a + b).toSortedSet()

        private fun Set<String>.toSortedList(): List<String> = toSortedSet().toList()

        private fun normalizeReceipt(raw: JSONObject): Receipt? {
            val deviceId = raw.optString("deviceId", "")
            val indexId = raw.optString("indexId", "")
            if (deviceId.isEmpty() || raw.opt("indexId") !is String) return null
            return Receipt(
                deviceId = deviceId,
                indexId = indexId,
                confirmed = normalizeIds(raw.opt("confirmed")).toSet(),
                pendingSend = normalizeIds(raw.opt("pendingSend")).toSet(),
                pendingReceive = normalizeIds(raw.opt("pendingReceive")).toSet(),
                pendingApply = normalizeIds(raw.opt("pendingApply")).toSet(),
                at = raw.optLong("at", 0L),
            )
        }
    }
}
