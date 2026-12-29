package com.incremental.reading

import java.util.concurrent.ConcurrentHashMap

/** 关系型大库核心门面：持有跨模块常量、内存探测缓存与对外导出入口。 */
internal object ScaleStore {
    internal const val META_SNAPSHOT_SIG = "snapshot_sig"

    internal const val MAX_OUTLINE_ROWS = 10_000L

    internal const val SNAPSHOT_SIG_VERSION = "v5"

    internal const val META_EDGES_SIG = "edges_v1"

    internal const val STREAM_SIG = "v2:streaming"

    internal val fastProbeCache = ConcurrentHashMap<String, String>()

    internal val verifiedMigrationPaths = ConcurrentHashMap<String, String>()

    internal val studyConfigCache = ConcurrentHashMap<String, Pair<org.json.JSONObject?, org.json.JSONObject?>>()

    fun invalidateProbeCache(path: String? = null) {
        if (path == null) {
            fastProbeCache.clear()
            verifiedMigrationPaths.clear()
            studyConfigCache.clear()
            quotaByPath.clear()
        } else {
            fastProbeCache.remove(path)
            verifiedMigrationPaths.remove(path)
            studyConfigCache.remove(path)
            quotaByPath.remove(path)
        }
        ScaleSnapshotExport.invalidateCache(path)
    }

    internal const val INF = Long.MAX_VALUE / 4

    internal val quotaByPath = ConcurrentHashMap<String, QuotaConfig>()

    internal val bootCache = java.util.concurrent.ConcurrentHashMap<String, BootCacheEntry>()

    internal val outlineCache = java.util.concurrent.ConcurrentHashMap<String, OutlineCacheEntry>()

    /** 见 ScaleSnapshotExport：以关系表最新数据重建完整 db JSON。 */
    fun exportDb(db: Db, maxCards: Int = Int.MAX_VALUE): String? = ScaleSnapshotExport.export(db, maxCards)
}
