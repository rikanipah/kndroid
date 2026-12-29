package com.incremental.reading

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

// 排除连接时间和网络计数，逐行核对所有业务表。按主键排序，避免把行顺序误判为数据变化。
private fun businessRows(db: Db): List<List<String?>> = buildList {
    for ((query, columns) in listOf(
        "SELECT key,value FROM kv_store WHERE key<>'sync_config' ORDER BY key" to 2,
        "SELECT event_id,op FROM sync_pending ORDER BY event_id" to 2,
        """SELECT event_id,node_id,reviewed_at,rating,algorithm_version,before_state,after_state,details,undone_at
            FROM review_log ORDER BY event_id""" to 9
    )) {
        db.readableDatabase.rawQuery(query, null).use { cursor ->
            while (cursor.moveToNext()) add(List(columns) { if (cursor.isNull(it)) null else cursor.getString(it) })
        }
        add(emptyList())
    }
}

fun main(args: Array<String>) {
    val dir = File(args[0])
    val db = syntheticDb(dir)
    val peer = args[1]
    val retainFirst = args[9].startsWith("复习保留首评")
    val priorGrades = args[9].startsWith("复习跨快照撤销")
    val trash = args[9].startsWith("回收站")
    val named = args[9].contains("具名附件")
    val hidden = args[9].startsWith("回收站未还原")
    val hiddenRead = hidden && args[9].contains("已读")
    val hiddenReview = hidden && args[9].contains("复习")
    val invalidTrash = trash && !named && !hidden
    val stacked = priorGrades || retainFirst || args[9].startsWith("复习逐层撤销")
    val reconnect = priorGrades || (stacked && args[9].endsWith("重连"))
    val regrade = args[9] == "复习逐层撤销再评"
    val stopped = args[9] == "复习撤销后停留" || (reconnect && !priorGrades)
    val tags = args[9].startsWith("手动标签")
    val status = args[9].startsWith("状态标签")
    val leech = args[9].startsWith("手动标签难记")
    val moved = args[9] == "复习后移组" || (tags && args[9].endsWith("与移组"))
    val tree = args[9] == "牌组层级重排"
    val removed = args[9] == "重连删除牌组"
    val revived = args[9] == "已删牌组撤销"
    val compact = args[9] == "牌组历史清理"
    val pruned = args[9] == "关联历史清理"
    val badDeletion = args[9] == "体系目录删除标记错位"
    val excerpt = args[9].startsWith("来源单选")
    val badSource = args[9] == "来源单选印记错位"
    val branch = args[9].startsWith("待办父子")
    val badFolder = args[9] == "待办父子归属错位"
    val mismatch = badSource || badFolder || badDeletion || args[9] == "体系位置错位"
    val gap = invalidTrash || mismatch || status || args[9] == "旧组凭据缺失"
    val settingsOnly = args[9] == "全局学习设置单独重连"
    val globalStudy = args[9].startsWith("全局学习设置")
    val initial = args[9] == "牌组排程首次" || args[9] == "全局学习设置首次" ||
        args[9] == "全局学习设置旧字段首次具名附件"
    val resetBefore = args[9] == "牌组排程取消覆盖"
    val config = globalStudy || resetBefore || initial || args[9] == "牌组排程继承"
    val custom = config || (gap && !mismatch && !trash) || compact || removed || revived || tree || moved || args[9] == "嵌套牌组"
    val ignored = args[9].startsWith("先修旧忽略")
    val linked = ignored || pruned || args[9] == "双向关联与先修"
    val burial = args[9].startsWith("搁置解除")
    val grouped = args[9].startsWith("批量留存")
    val held = grouped || args[9].startsWith("留存解除")
    val activeHold = args[9].startsWith("留存中")
    val holdTopic = activeHold && args[9] !in setOf("留存中复习", "留存中部分退出")
    val holdReview = activeHold && args[9] != "留存中待办"
    val activeBurial = args[9].startsWith("搁置中")
    val rollover = args[9] == "搁置到期清理"
    val beforeStudy = args[9] == "学习前搁置解除"
    val repeated = args[9] == "学习与撤销多次搁置解除"
    val betweenStudy = repeated || args[9] == "学习间搁置解除"
    val automatic = args[9].startsWith("自动难记")
    val undone = automatic && args[9].endsWith("撤销")
    val resumed = args[9] == "自动难记暂停后读完"
    val extraReviews = when (args[9]) {
        "自动难记标注后复习" -> 1
        "自动难记再次触发" -> 2
        else -> 0
    }
    val paused = automatic && !undone && args[9].contains("暂停")
    val converted = args[9].startsWith("留存改型")
    val oldReview = converted && args[9].contains("复习转")
    val readBeforeChange = converted && !oldReview
    val released = converted && args[9].endsWith("退出")
    val review = converted || automatic || beforeStudy || betweenStudy || rollover || activeBurial || activeHold || held || burial || stacked || linked || custom || stopped || args[9] == "混合复习"
    val addOnly = args[9] == "体系新增提取卡默认"
    val system = args[9].startsWith("体系")
    val undo = !trash && !excerpt && !branch && !system && !review && args[9] != "普通读完"
    val reverted = args[9] == "撤销后停留"
    val reps = if (reverted) 0 else 1
    val old = """{"cards":[{"id":"old"}]}"""
    val assets = PrivateAssets(dir)
    val page = LibraryPage()
    fun applyConfirmed() {
        val proposal = RecoveryRequest.prepare(db, dir, page)
        check(proposal.count == 1 && proposal.address == peer && proposal.name == "合成共享库")
        check(runCatching { proposal.install("test") { false } }.isFailure)
        check(page.current() && db.loadSnapshot() == old)
        val draft = File(dir, "attachment-drafts")
        check(draft.isDirectory || draft.mkdir())
        val file = File(draft, "unsaved.part")
        file.writeText("合成草稿")
        check(runCatching { RecoveryRequest.prepare(db, dir, page) }.isFailure)
        check(file.readText() == "合成草稿" && file.delete())
        LibraryPage().use { check(runCatching { RecoveryRequest.prepare(db, dir, page) }.isFailure) }
        val stale = RecoveryRequest.prepare(db, dir, page)
        page.access { db.saveSnapshot("""{"cards":[],"edit":true}""") }
        check(runCatching { stale.install("test") { true } }.isFailure)
        check(db.loadSnapshot().contains("edit"))
        page.access { db.saveSnapshot(old) }
        RecoveryRequest.prepare(db, dir, page).install("test") { true }
        val saved = db.loadSnapshot()
        check(!page.current() && runCatching { page.access { db.saveSnapshot(old) } }.isFailure)
        check(runCatching { page.access { db.queueOp("""{"id":"expired"}""") } }.isFailure)
        check(db.loadSnapshot() == saved && db.pendingOps().isEmpty())
        page.close()
        LibraryPage().use { next -> check(next.access { db.loadSnapshot() } == saved) }
        System.err.println("PASS confirmation, editing, draft, second page and stale page writes")
    }
    val legacy = linked || custom || stopped
    val localId: String
    val inviteId: String
    if (args[8] == "install") {
        val config = db.loadSyncConfig()
        check(config.pairingId() == config.get("deviceId"))
        db.saveSnapshot(old)
        db.queueOp("""{"id":"old-event","kind":"reading"}""")
        if (legacy) db.saveSyncConfig(config.put("deviceId", "android-12345678")
            .put("lastOk", 1760000000000L).put("pushed", 17).put("passphrase", "fixture")
            .put("peers", JSONArray().put(JSONObject().put("addresses", JSONArray().put(peer)))))
        val migrated = db.loadSyncConfig()
        localId = migrated.pairingId()
        if (legacy) {
            check(migrated.get("deviceId") == "android-12345678")
            check(migrated.length() == config.length() + 1)
        }
        check(db.loadSyncConfig().pairingId() == localId && db.loadSnapshot() == old)
        check(db.pendingOps().single().first == "old-event")
        println(JSONObject().put("pairingId", localId).put("before", config).put("after", migrated))
        inviteId = readln()
    } else {
        localId = args[3]
        inviteId = args[5]
        check(db.loadSyncConfig().pairingId() == localId)
    }
    val route = JSONObject().put("sharedId", args[2]).put("deviceId", localId).put("targetId", args[4]).put("inviteId", inviteId)
    val incoming = JSONObject(route.toString()).put("deviceId", args[4]).put("targetId", localId)
        .put("name", "合成共享库").put("status", "pending")
    val grants = ShareInvites(dir)
    if (args[8] == "install") {
        db.saveSyncConfig(db.loadSyncConfig().put("enabled", true)
            .put("passphrase", "fixture").apply { if (legacy) put("restoreBlockedAddress", peer) }
            .put("peers", JSONArray().put(JSONObject().put("addresses", JSONArray().put(peer)))))
        val client = SyncClient(peer, "fixture", "test", localId, SyncProtocol.ASCENDING)
        val tx = RestoreTransfer(client, args[2], localId, args[4], inviteId, null) {}
        InvitationReceiver(dir, client, localId, 0, java.net.InetAddress.getByName("127.0.0.1")) { true }.use { receiver ->
            println(JSONObject().put("listen", receiver.localPort))
            val received = checkNotNull(receiver.await())
            check(received.get("inviteId") == inviteId && received.get("status") == "pending")
        }
        check(grants.waiting(localId, peer)?.get("inviteId") == inviteId)
        System.err.println("PASS desktop challenge and signed incoming invitation")
        check(runCatching { tx.install(db, dir) { true } }.exceptionOrNull()?.message == "共享邀请尚未确认或已撤销。")
        check(runCatching { RecoveryRequest.prepare(db, dir, page) }.isFailure)
        grants.decide(route, peer, "accepted")
        check(runCatching { grants.deliver(client, route) }.isFailure)
        check(runCatching { tx.install(db, dir) { true } }.exceptionOrNull()?.message == "共享邀请尚未确认或已撤销。")
        check(db.loadSnapshot() == old && db.pendingOps().single().first == "old-event")
        ShareInvites(dir).deliver(client, route)
        grants.requireActive(route, peer)
        if (gap) {
            val failure = runCatching { tx.install(db, dir) { true } }.exceptionOrNull()
            val expected = if (invalidTrash) "回收站记录与原卡或删除状态不一致，已停止换库。"
                else if (badSource) "卡片来源选区与原文不一致。"
                else if (badFolder) "待办卡所属文件夹与父链不一致。"
                else if (badDeletion) "体系目录删除标记与最新事件不一致。"
                else if (mismatch) "体系目录或卡片与已确认记录不一致，保留双方内容。"
                else if (status) "卡片含尚未核对排程的状态标签，已停止换库。" else "复习日志与当时的牌组归属不一致。"
            check(failure?.message == expected) { failure.toString() }
            check(page.current() && db.loadSnapshot() == old && db.pendingOps().single().first == "old-event")
            check(!File(dir, "pre-restore").exists() && db.getKv("desktop_restore") == null)
            if (invalidTrash) System.err.println("PASS unsafe trash blocked before swap, old library and queue intact")
            else if (badSource) System.err.println("PASS invalid source stamp blocked before swap, old library and queue intact")
            else if (badFolder) System.err.println("PASS todo folder mismatch blocked before swap, old library and queue intact")
            else if (badDeletion) System.err.println("PASS system deletion mismatch blocked before swap, old library and queue intact")
            else if (mismatch) System.err.println("PASS system position mismatch blocked before swap, old library and queue intact")
            else if (status) System.err.println("PASS state tag blocked before swap, old library and queue intact")
            else System.err.println("PASS missing historical membership blocked before swap, old library and queue intact")
            return
        }
        val attempts = if (linked) 10 else if (moved || compact) 8 else if (custom) 7 else if (review) 4 else if (undo) 5 else 2
        val legacyFaults = if (args[9].startsWith("全局学习设置旧字段")) {
            listOfNotNull(if (initial) null else "旧牌组残留设置与已有版本冲突。",
                "牌组含未支持的排程字段。", "旧牌组设置字段重复。")
        } else emptyList()
        val leechFaults = when (args[9]) {
            "自动难记标注后复习", "自动难记再次触发" -> listOf("复习难记标签与历史不一致。")
            "自动难记暂停后读完" -> listOf("待办难记标签与历史不一致。")
            "自动难记暂停" -> listOf("复习操作快照缺失。", "难记触发条件与评价不一致。", "难记记录与操作快照不一致。",
                "难记暂停来源不一致。", "自动难记记录缺少对应标签。")
            "自动难记暂停撤销" -> listOf("难记撤销前的排程不一致。")
            else -> emptyList()
        }
        val kindFaults = when (args[9]) {
            "留存改型复习转主题退出" -> listOf("改型后的复习资格不一致。", "改型退出的待办来源不一致。")
            "留存改型复习转主题" -> listOf("卡片改型缺少对应的留存记录。")
            else -> emptyList()
        }
        val faults = if (converted) kindFaults.size else if (automatic) leechFaults.size else if (beforeStudy) 3 else if (rollover) 3 else if (args[9] in setOf("留存中混合批次", "搁置中混合")) 4 else if (args[9] == "留存解除" || args[9] == "批量留存逆序退出") 6 else if (burial) 5 else if (ignored) 3 else if (named) 1 + legacyFaults.size else if (!stacked || reconnect) 0 else if (retainFirst) 1 else 2
        repeat(if (injectSqlFaults) attempts + faults else 0) { attempt ->
            val index = if (linked && attempt > 6) attempt - 6 else if ((moved || compact) && attempt > 4) attempt - 4 else if (custom && attempt > 3) attempt - 3 else attempt
            val error = runCatching { tx.install(db, dir) { true } }.exceptionOrNull()
            check(error is IllegalStateException) { error.toString() }
            if (attempt >= attempts) {
                val expected = if (converted) kindFaults[attempt - attempts]
                    else if (automatic) leechFaults[attempt - attempts]
                    else if (beforeStudy) listOf("搁置与待办排程不一致。", "搁置与复习排程不一致。",
                        "学习前搁置尚未解除。")[attempt - attempts]
                    else if (rollover) listOf("搁置到期清理目标不一致。", "搁置到期清理目标不一致。",
                        "搁置到期清理时间或状态不一致。")[attempt - attempts]
                    else if (activeBurial) listOf("复习搁置截止时间与历史不一致。", "待办搁置截止时间与历史不一致。",
                        "搁置记录缺少对应标签。", "搁置截止时间无效。")[attempt - attempts]
                    else if (activeHold) listOf("复习启用状态与历史不一致。", "待办启用状态或入队资格与历史不一致。",
                        "待办启用状态或入队资格与历史不一致。", "留存记录缺少对应标签。")[attempt - attempts]
                    else if (grouped) "留存批次不一致。"
                    else if (held) listOf("留存批次不一致。", "留存批次不一致。", "留存与复习排程不一致。",
                        "留存与待办排程不一致。", "留存事件顺序不一致。", "复习启用状态与历史不一致。")[attempt - attempts]
                    else if (burial) listOf("搁置截止时间无效。", "搁置与待办排程不一致。",
                        "搁置与复习排程不一致。", "搁置事件顺序不一致。", "复习搁置截止时间与历史不一致。")[attempt - attempts]
                    else if (ignored) "旧版忽略先修记录异常。"
                    else if (named && attempt > attempts) legacyFaults[attempt - attempts - 1]
                    else if (named) "附件名称与正文记录不一致。"
                    else if (attempt == attempts) "复习历史前序评价不一致。" else "撤销目标与最近的有效复习评价不一致。"
                check(error.message == expected) { error.stackTraceToString() }
                System.err.println("PASS " + expected)
            } else if (linked && attempt in 1..6) {
                check(error.message == listOf("先修选区与事件不一致。","关联选区与事件不一致。","关系事件摘要不一致。","关联方向或角色与事件不一致。",
                    "存在未落入关联表的事件。","手动先修与事件不一致。")[attempt-1]) { error.stackTraceToString() }
            } else if (custom && attempt in 1..3) {
                check(error.message == listOf(if (revived) "牌组删除标记与最新事件不一致。" else "牌组层级存在循环。","牌组事件摘要不一致。","复习卡归属与牌组事件不一致。")[attempt-1]) { error.stackTraceToString() }
            } else if ((moved || compact) && attempt == 4) {
                check(error.message == "复习日志与当时的牌组归属不一致。") { error.stackTraceToString() }
            } else if (review && index in 1..2) {
                check(error.stackTrace.first().className.endsWith("DesktopReviews")) { error.stackTraceToString() }
                if (index == 2) check(error.message == "重放结果与桌面复习排程不一致。") { error.stackTraceToString() }
            } else when (index) {
                0 -> check(error.stackTrace.first().className.endsWith("DesktopImport")) { error.stackTraceToString() }
                (if (custom || linked) 3 else attempts - 1) -> check(error.message == "重放结果与桌面待办排程不一致。")
                1 -> check(error.message == "桌面阅读日志与操作排程不一致。")
                2 -> check(error.message == "缺少原待办评价。" || error.message == "待办评价缺少对应撤销凭据。")
                3 -> check(error.message == "待办撤销与原评价排程不一致。")
            }
            check(db.loadSnapshot() == old && db.pendingOps().single().first == "old-event")
            check(!File(dir, "pre-restore").exists())
        }
        var interrupted = false
        val failure = runCatching { tx.install(db, dir) {
            interrupted = db.getKv("desktop_restore") != null
            if (interrupted && !injectSqlFaults) {
                check(db.pendingOps().isEmpty() && db.loadSnapshot() != old)
                interruptSynthetic(db)
            }
            !interrupted
        } }.exceptionOrNull()
        if (!interrupted) throw failure ?: error("missed rollback")
        check(failure != null && db.loadSnapshot() == old && db.pendingOps().single().first == "old-event")
        check(db.getKv("desktop_restore") == null && db.loadSyncConfig().has("restoreBlockedAddress") == legacy)
        applyConfirmed()
        check(runCatching { tx.install(db, dir) { true } }.isFailure)
    }
    if (args[8] == "retry") {
        check(!injectSqlFaults)
        check(db.getKv("desktop_restore") == null && db.loadSyncConfig().has("restoreBlockedAddress") == legacy)
        check(db.loadSnapshot() == old && db.pendingOps().single().first == "old-event")
        val staging = File(dir, "restore-staging")
        val left = checkNotNull(staging.listFiles())
        check(left.any { it.name.endsWith(".part") } && left.any { it.name.startsWith("check-") })
        val backups = File(dir, "pre-restore")
        val saved = checkNotNull(backups.list()).single()
        RecoveryStore(dir).open(saved) {}
        applyConfirmed()
        check(staging.list()!!.toList() == listOf("active.lock"))
        RecoveryStore(dir).open(saved) {}
        System.err.println("PASS rollback, original queue, pre-restore backup, cleanup and retry")
    }
    val binding = JSONObject(db.getKv("desktop_restore")!!)
    check(binding.get("generation") == args[6] && db.pendingOps().isEmpty() && assets.verified(args[7]))
    val events = db.knownOpIds()
    check(events.size == if (hiddenRead) 2 else if (hiddenReview) 3 else if (converted) 6 + (if (released) 1 else 0) + (if (readBeforeChange) 1 else 0) else if (automatic) (if (undone || resumed) 5 else 4 + extraReviews) else if (repeated) 19 else if (betweenStudy) 11 else if (beforeStudy) 9 else if (activeBurial) (if (args[9] == "搁置中混合") 7 else 6) else if (activeHold) when (args[9]) {
        "留存中混合批次" -> 7
        "留存中部分退出" -> 8
        else -> 6
    } else if (args[9] == "留存解除后搁置") 13 else if (held || burial || rollover) 9 else if (regrade) 7 else if (stacked && !reconnect) 6 else if (linked) 7 else if (reverted) 2 else if (stopped || priorGrades) 4 else if (undo || review) 5 else 1)
    fun verifyHistory(renamed: Boolean = false) {
        val extended = reconnect && renamed
        val added = when {
            priorGrades -> if (args[9].endsWith("再评")) 3 else 2
            retainFirst -> 4
            else -> 5
        }
        if (extended) check(db.knownOpIds().containsAll(events) && db.knownOpIds().size == events.size + added)
        else check(db.knownOpIds() == events)
        val stored = JSONObject(db.getKv("desktop_restore")!!)
        val retired = stored.getJSONArray("retiredMemory")
        check(retired.length() == if (compact) 3 else if (pruned) 4 else 0)
        check(retired.toString() == binding.getJSONArray("retiredMemory").toString())
        val active = stored.getJSONArray("deckEvents")
        val imported = (0 until active.length()).map { active.getString(it) }.toSet()
        check((0 until retired.length()).none { retired.getString(it) in imported || retired.getString(it) in events })
        val snapshot = JSONObject(db.loadSnapshot())
        if (hidden) {
            val deleted = binding.getJSONObject("trash")
            val subtree = args[9].contains("子树")
            val nested = args[9].contains("单独目录")
            check(deleted.length() == if (nested) 3 else if (subtree) 2 else 1)
            val id = deleted.keys().asSequence().map { it as String }.single { deleted.getJSONObject(it).get("kind") != "folder" }
            val row = deleted.getJSONObject(id)
            val saved = row.getJSONObject("card")
            val extra = (assets.cachedIds() - args[7]).single()
            check(assets.verified(extra) && saved.get("content") == "原文😀![[asset:" + extra + "]]")
            check(saved.get("answer") == "保留答案" && saved.get("title") == "仍在回收站")
            check(row.getLong("deletedAt") > 0 && row.getString("version").length == 64)
            if (hiddenReview) {
                check(saved.getBoolean("enabled") && saved.getJSONObject("state").getInt("reps") == 1)
                check(snapshot.getJSONArray("logs").length() == 1)
            } else if (args[9] != "回收站未还原") {
                check(saved.getBoolean("readingEnabled") && saved.getInt("readingReps") == if (hiddenRead) 1 else 0)
            }
            if (args[9].contains("提取")) check(saved.get("systemFolderId") == SystemTree.standard)
            val live = snapshot.getJSONArray("cards")
            val returned = renamed && args[9].endsWith("重连还原")
            check(live.length() == if (returned && !nested) 2 else 1)
            if (returned) {
                val separate = args[9].contains("子树单独")
                if (separate) {
                    val folder = deleted.keys().asSequence().map { it as String }.single { it != id && (!nested || it != saved.getString("folderId")) }
                    val remaining = stored.getJSONObject("trash")
                    check(remaining.length() == (if (nested) 2 else 1) && remaining.getJSONObject(folder).toString() == deleted.getJSONObject(folder).toString())
                    if (nested) {
                        val folders = snapshot.getJSONArray("folders")
                        val child = (0 until folders.length()).map { folders.getJSONObject(it) }.single { it.get("id") == saved.get("folderId") }
                        check(child.get("title") == "恢复内层" && child.get("parentId") == "folder:unfiled")
                        check(remaining.getJSONObject(id).toString() == row.toString())
                        check(!snapshot.toString().contains(extra))
                    } else {
                        val expected = JSONObject(saved.toString()).put("folderId", "folder:unfiled").put("parentId", JSONObject.NULL)
                        check(live.getJSONObject(1).toString() == expected.toString())
                    }
                    check(!snapshot.toString().contains("已删目录"))
                    check(JSONObject(db.getKv("content_heads")!!).has(id) == !nested)
                } else check(!stored.has("trash") && live.getJSONObject(1).toString() == saved.toString())
                if (subtree && !separate) {
                    val folderId = deleted.keys().asSequence().map { it as String }.single { it != id }
                    val folders = snapshot.getJSONArray("folders")
                    val folder = (0 until folders.length()).map { folders.getJSONObject(it) }.single { it.get("id") == folderId }
                    check(folder.get("title") == "已删目录" && live.getJSONObject(1).get("folderId") == folderId)
                }
            } else {
                check(stored.getJSONObject("trash").toString() == deleted.toString())
                check(!snapshot.toString().contains(extra) && !snapshot.toString().contains("已删目录"))
                check(!JSONObject(db.getKv("content_heads")!!).has(id))
            }
        }
        if (review) {
            val card = snapshot.getJSONArray("cards").getJSONObject(1)
            if (converted) {
                val changed = snapshot.getJSONArray("cards").getJSONObject(if (oldReview) 1 else 2)
                val kind = when {
                    args[9].contains("转提取") -> "material"
                    args[9].contains("转检测") -> "cloze"
                    else -> "topic"
                }
                check(changed.get("kind") == kind && !changed.getBoolean("enabled") && changed.getBoolean("readingEnabled") == released)
                check(changed.getInt("readingReps") == if (oldReview) 0 else 1)
                check(changed.getJSONArray("tags").toString() == if (released) "[]" else """["hold"]""")
                check(if (released) !changed.has("retentionSource") else changed.get("retentionSource") == if (oldReview) "convertedReview" else "todo")
                if (kind == "material") check(!changed.isNull("systemFolderId"))
                if (oldReview || kind == "topic") check(changed.get("content") == "提问\n\n---\n\n回答" && changed.get("answer") == "")
            }
            if (!oldReview) check(card.get("kind") == "cloze" && card.getBoolean("enabled") == (!holdReview && !paused) && card.getBoolean("readingEnabled") == paused)
            if (automatic) {
                check(card.getJSONObject("readingOrigin").get("paused") == paused)
                check(card.getInt("lapses") == if (undone) 0 else if (extraReviews == 2) 2 else 1)
                check(card.getJSONArray("tags").toString() == if (undone) "[]" else """["leech"]""")
                check(card.getInt("readingReps") == (if (resumed) 1 else 0) && card.isNull("readingLastAt") == !resumed)
                if (resumed) check(card.getLong("readingDueAt") > card.getLong("readingLastAt"))
            }
            if (activeBurial || rollover || beforeStudy || betweenStudy) {
                val topic = snapshot.getJSONArray("cards").getJSONObject(0)
                check(topic.getBoolean("readingEnabled") && !topic.getBoolean("enabled"))
                for ((item, buried) in listOf(topic to (activeBurial && args[9] != "搁置中复习"), card to (activeBurial && args[9] != "搁置中待办"))) {
                    val until = item.getLong("buriedUntil")
                    check((until > 0) == buried && item.optLong("readingBuriedUntil", 0L) == until)
                    val names = item.getJSONArray("tags")
                    check((0 until names.length()).count { names.get(it) == "buried" } == if (buried) 1 else 0)
                }
            }
            if (activeHold) {
                val topic = snapshot.getJSONArray("cards").getJSONObject(0)
                check(!topic.getBoolean("enabled") && topic.getBoolean("readingEnabled") == !holdTopic)
                for ((item, source) in listOf(topic to (if (holdTopic) "todo" else null),
                    card to (if (holdReview) "review" else null))) {
                    check(if (source == null) !item.has("retentionSource") else item.get("retentionSource") == source)
                    val names = item.getJSONArray("tags")
                    check((0 until names.length()).count { names.get(it) == "hold" } == if (source == null) 0 else 1)
                }
            }
            if (!oldReview) check(card.get("content") == "提问" && card.get("answer") == "回答")
            if (!extended) check(card.getLong("dueAt") == args[10].toLong())
            val retained = (automatic && !undone) || (priorGrades && !extended) || (retainFirst && (!reconnect || extended))
            val live = when {
                priorGrades -> !extended || args[9].endsWith("再评")
                stacked -> retained || regrade || extended
                else -> !stopped
            }
            check(card.getJSONObject("state").getInt("reps") == if (retained) 2 + extraReviews else if (live) 1 else 0)
            if (stacked) check(card.getInt("stage") == if (live) 2 else 0)
            if (removed || revived) {
                val deleted = if (renamed) removed else revived
                val decks = snapshot.getJSONArray("decks")
                check(decks.length() == if (deleted) 1 else 3)
                val proof = JSONObject(db.getKv("desktop_restore")!!)
                val titles = proof.getJSONObject("deckTitles")
                val ids = titles.keys().asSequence().map { it as String }.toList()
                val leafId = ids.single { titles.getJSONObject(it).get("title") == "日语" }
                val parentId = ids.single { titles.getJSONObject(it).get("title") == "外语" }
                check(titles.getJSONObject(leafId).get("parentId") == parentId)
                check(listOf(leafId,parentId).all { titles.getJSONObject(it).optBoolean("deleted") == deleted })
                check(card.get("deckId") == if (deleted) DeckTree.standard else leafId)
                val members = proof.getJSONObject("deckMemberships")
                check(members.getJSONObject(card.getString("id")).get("deck") == card.get("deckId"))
                check(proof.getJSONArray("deckEvents").length() == (if (revived) 6 else 3) + (if (renamed) 3 else 0))
                DeckRename.checkLocal(snapshot,proof)
            } else if (custom) {
                val decks = snapshot.getJSONArray("decks")
                check(decks.length() == if (tree && renamed) 5 else 3)
                val rows = (0 until decks.length()).map { decks.getJSONObject(it) }.associateBy { it.getString("id") }
                val leaf = rows.values.single { it.opt("title") == if (renamed && !config) "日语 / 新名" else "日语" }
                if (tree && renamed) {
                    val group = rows.values.single { it.get("title") == "语言" }
                    val child = rows.values.single { it.get("title") == "口语" }
                    val parent = rows.values.single { it.get("title") == "外语" }
                    check(group.isNull("parentId") && parent.get("parentId") == leaf.get("id"))
                    check(leaf.get("parentId") == group.get("id") && child.get("parentId") == group.get("id"))
                    check(child.getInt("position") == 0 && leaf.getInt("position") == 1)
                    check(card.get("deckId") == child.get("id"))
                } else {
                    check(card.get("deckId") == if (moved && renamed) leaf.get("parentId") else leaf.get("id"))
                    check(rows.getValue(leaf.getString("parentId")).get("title") == "外语")
                }
                val membership = JSONObject(db.getKv("desktop_restore")!!).getJSONObject("deckMemberships")
                check(membership.getJSONObject(card.getString("id")).get("deck") == card.get("deckId"))
                check(leaf.get("title") == if (renamed && !config) "日语 / 新名" else "日语")
                val proof = JSONObject(db.getKv("desktop_restore")!!).getJSONArray("deckEvents")
                if (config) {
                    val heads = stored.getJSONObject("deckProfiles")
                    val overrides = snapshot.getJSONObject("deckSettings")
                    val group = overrides.getJSONObject(leaf.getString("parentId"))
                    val reset = renamed && !initial && !resetBefore && !settingsOnly
                    check(group.getDouble("desiredRetention") == if (reset) 0.93 else 0.88)
                    check(group.getInt("newPerDay") == if (reset) 11 else 6)
                    check(overrides.has(leaf.getString("id")) != (reset || resetBefore))
                    if (!reset && !resetBefore) check(overrides.getJSONObject(leaf.getString("id")).getInt("newPerDay") == 3)
                    check(heads.length() == 2 && heads.getJSONObject(leaf.getString("id")).has("version") == ((!initial && !resetBefore) || renamed))
                    DeckProfiles.checkLocal(snapshot, heads)
                    if (globalStudy) {
                        val updated = renamed && !initial
                        val settings = snapshot.getJSONObject("settings")
                        val proofs = stored.getJSONObject("studyProfiles")
                        for (key in StudyProfiles.retired) check(!settings.has(key) && !proofs.has(key))
                        check(!overrides.has("review-deck:default") && !heads.has("review-deck:default"))
                        check(proofs.length() == if (updated) 10 else 9)
                        check(proofs.getJSONObject("dayStartHour").has("version") == (!initial || renamed))
                        check(!settings.has("fontSize") && !settings.has("customCss") && !settings.has("theme"))
                        check(settings.getInt("dayStartHour") == if (updated) 5 else 6)
                        check(settings.getDouble("readingInitialDays") == 1.5)
                        check(settings.getInt("readingLaterDays") == if (updated) 7 else 4)
                        check(settings.getInt("learnAheadMinutes") == if (updated) 20 else 42)
                        check(settings.getBoolean("reviewFuzz") == updated)
                        check(settings.getInt("leechThreshold") == if (updated) 14 else 11)
                        check(settings.get("reviewOrder") == if (updated) "forgetting" else "due")
                        check(settings.getJSONArray("easyDays").getDouble(5) == 0.6)
                        if (updated) check(settings.get("readingPerDay") === JSONObject.NULL &&
                            settings.getInt("readingPendingDays") == 3)
                        else check(settings.getInt("readingPerDay") == 9)
                        StudyProfiles.checkLocal(snapshot, proofs)
                    }
                }
                check(proof.length() == if (config) 3 else if (compact && renamed) 4 else if (tree && renamed) 12 else if (moved) (if (renamed) 8 else 4) else if (renamed) 5 else 3)
            }
            if (linked) {
                val cards = snapshot.getJSONArray("cards")
                val a = cards.getJSONObject(0).getString("id")
                val b = card.getString("id")
                val c = cards.getJSONObject(2).getString("id")
                val d = cards.getJSONObject(3).getString("id")
                val relations = snapshot.getJSONArray("relations")
                val edges = (0 until relations.length()).map { relations.getJSONObject(it) }
                check(edges.size == 5 && edges.all { it.get("kind") == "related" })
                val marked = edges.single { it.has("anchor") }
                check(marked.get("sourceId") == cards.getJSONObject(4).get("id"))
                check(marked.getJSONObject("anchor").get("quote") == if (renamed) "案" else "答")
                val pairs = edges.filter { it.opt("relatedRole") == "parent" }
                val original = setOf(a to b, b to a)
                val surviving = a to b
                check(pairs.map { it.getString("parentId") to it.getString("childId") }.toSet() ==
                    if (renamed) setOf(surviving) else original)
                fun ends(row: JSONObject) = setOf(row.getString("parentId"), row.getString("childId"))
                val siblings = edges.filter { it.opt("relatedRole") == "sibling" }.map(::ends).toSet()
                check(siblings == if (renamed) setOf(setOf(a,c), setOf(a,d)) else setOf(setOf(a,c)))
                check(ends(edges.single { !it.has("relatedRole") && !it.has("anchor") }) == if (renamed) setOf(c,d) else setOf(a,d))
                val pre = snapshot.getJSONArray("prerequisites")
                val dependency = pre.getJSONObject(0)
                check(dependency.getJSONObject("dependentAnchor").get("quote") == if (renamed) "题" else "提")
                check(dependency.getJSONObject("prerequisiteAnchor").get("quote") == "答")
                check(pre.length() == 1 && pre.getJSONObject(0).get("prerequisiteId") == c &&
                    pre.getJSONObject(0).get("dependentId") == if (renamed) cards.getJSONObject(4).get("id") else b)
                val proof = JSONObject(db.getKv("desktop_restore")!!)
                check(proof.getJSONArray("deckEvents").length() == (if (renamed) 20 else 12) - (if (pruned) 4 else 0))
            }
            val reviews = snapshot.getJSONArray("logs")
            if (priorGrades) {
                db.readableDatabase.rawQuery("SELECT event_id,reviewed_at,undone_at FROM review_log ORDER BY reviewed_at", null).use { rows ->
                    for (index in 0 until reviews.length()) {
                        val log = reviews.getJSONObject(index)
                        check(rows.moveToNext() && rows.getString(0) == log.getString("eventId"))
                        check(rows.getString(1).toLong() == log.getLong("reviewedAt"))
                        if (log.isNull("undoneAt")) check(rows.isNull(2))
                        else check(rows.getString(2).toLong() == log.getLong("undoneAt"))
                    }
                    check(!rows.moveToNext())
                }
            }
            if (automatic) {
                check(reviews.length() == 2 + extraReviews && reviews.getJSONObject(0).get("rating") == 4 &&
                    reviews.getJSONObject(0).isNull("undoneAt") && reviews.getJSONObject(1).get("rating") == 1 &&
                    reviews.getJSONObject(1).isNull("undoneAt") == !undone)
                for (i in 0 until extraReviews) {
                    val item = reviews.getJSONObject(i + 2)
                    check(item.isNull("undoneAt") && item.get("rating") == if (i == 0) 4 else 1)
                }
            } else if (priorGrades && !extended) {
                check(reviews.length() == 2)
                for (i in 0..1) check(reviews.getJSONObject(i).isNull("undoneAt") &&
                    reviews.getJSONObject(i).getInt("rating") == 3 + i)
            } else if (stacked && (!reconnect || extended)) {
                val offset = if (extended && !priorGrades) 1 else 0
                check(reviews.length() == offset + if (live) 3 else 2)
                val first = reviews.getJSONObject(offset)
                val second = reviews.getJSONObject(offset + 1)
                check(first.getInt("rating") == 3 && second.getInt("rating") == 4)
                check(second.getInt("beforeStage") == 1)
                if (retained) {
                    val replacement = reviews.getJSONObject(offset + 2)
                    check(first.isNull("undoneAt") && second.getLong("undoneAt") < replacement.getLong("reviewedAt"))
                    check(replacement.getInt("beforeStage") == 1 && replacement.getInt("rating") == 4)
                } else check(first.getLong("undoneAt") > second.getLong("undoneAt"))
                if (live) check(reviews.getJSONObject(offset + 2).isNull("undoneAt"))
            } else check(reviews.length() == (if (stopped) 1 else 2) && !reviews.getJSONObject(0).isNull("undoneAt") &&
                (stopped || reviews.getJSONObject(1).isNull("undoneAt")))
        }
        if (excerpt) verifyExcerpt(snapshot, args[9], renamed)
        if (branch) verifyTodoHistory(snapshot, stored, args[9], renamed)
        if (system) verifySystemHistory(snapshot, stored, args[9], renamed)
        if (tags) {
            val items = snapshot.getJSONArray("cards")
            fun read(index: Int): List<String> {
                val values = items.getJSONObject(index).getJSONArray("tags")
                return (0 until values.length()).map { values.getString(it) }
            }
            val extra = if (leech) listOf("leech") else emptyList()
            check(read(0) == (extra + listOf("A/B", "C++", "日本語", "重点", "📚")).sorted())
            if (review) check(read(1) == extra + listOf("复习", "重点", "题".repeat(40)))
        }
        val logs = snapshot.getJSONArray("readingLogs")
        check(logs.length() == if (hiddenRead || betweenStudy || resumed || readBeforeChange) 2 else if (undo && !reverted) 3 else 1)
        for (i in 0 until logs.length()) {
            val log = logs.getJSONObject(i)
            check(log.get("action") == if (i == 1 && !hiddenRead && !betweenStudy && !resumed && !readBeforeChange) "later" else "read")
            check(db.getKv("readingFact:" + log.getString("eventId")) != null)
            if (reverted) check(log.getLong("undoneAt") >= log.getLong("reviewedAt"))
            else if (hiddenRead || resumed || readBeforeChange || i == logs.length() - 1) check(log.isNull("undoneAt"))
            else check(log.getLong("undoneAt") in log.getLong("reviewedAt") until
                logs.getJSONObject(i + 1).getLong("reviewedAt"))
        }
    }
    verifyHistory()
    fun card(): JSONObject {
        val rows = JSONObject(db.loadSnapshot()).getJSONArray("cards")
        return if (branch || excerpt) (0 until rows.length()).map { rows.getJSONObject(it) }.single { it.get("title") == "合成" }
            else rows.getJSONObject(0)
    }
    val token = "![[asset:" + args[7] + "]]"
    val label = "![[asset:" + args[7] + "|ir-name=%E6%B5%8B%20%E8%AF%95%2B!~'()%25.pdf]]"
    val expectedContent = if (named) "例😀$label $token" else token
    fun verifyAttachments() {
        if (!named) return
        check(card().getString("answer") == label)
        check(assets.cachedIds() == setOf(args[7]) && assets.verified(args[7]))
    }
    check(card().getInt("readingReps") == reps && card().getString("content") == expectedContent)
    verifyAttachments()
    if (args[8] == "restart") {
        if (system) {
            val original = db.loadSnapshot()
            val changed = JSONObject(original)
            changed.getJSONArray("cards").getJSONObject(1).put("systemPosition", 900)
            db.saveSnapshot(changed.toString())
            val result = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
            check(result?.contains("体系目录或卡片") == true) { result.toString() }
            check(db.loadSnapshot() == changed.toString() && db.getKv("desktop_restore") == binding.toString())
            db.saveSnapshot(original)
        }
        if (custom) {
            val oldSnapshot = db.loadSnapshot()
            val copy = JSONObject(oldSnapshot)
            val decks = copy.getJSONArray("decks")
            val local = if (revived) {
                val titles = binding.getJSONObject("deckTitles")
                val id = titles.keys().asSequence().map { it as String }.single { titles.getJSONObject(it).get("title") == "日语" }
                JSONObject(titles.getJSONObject(id).toString()).put("id",id).also { decks.put(it) }
            } else (0 until decks.length()).map { decks.getJSONObject(it) }.single { it.get("title") == "日语" }
            if (globalStudy) {
                val changed = JSONObject(oldSnapshot)
                changed.getJSONObject("settings").put("dayStartHour", 18)
                db.saveSnapshot(changed.toString())
                val issue = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
                check(issue?.contains("本机全局学习设置已变化") == true) { issue.toString() }
                check(db.loadSnapshot() == changed.toString() && db.getKv("desktop_restore") == binding.toString())
                db.saveSnapshot(oldSnapshot)
            }
            if (config) {
                val changed = JSONObject(oldSnapshot)
                changed.getJSONObject("deckSettings").getJSONObject(local.getString("parentId")).put("newPerDay", 19)
                db.saveSnapshot(changed.toString())
                val issue = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
                check(issue?.contains("本机牌组排程已变化") == true) { issue.toString() }
                check(db.loadSnapshot() == changed.toString() && db.getKv("desktop_restore") == binding.toString())
                db.saveSnapshot(oldSnapshot)
            }
            if (removed) {
                val protectedCopy = JSONObject(oldSnapshot).put("deckSettings", JSONObject().put(local.getString("id"),JSONObject()))
                db.saveSnapshot(protectedCopy.toString())
                val issue = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
                check(issue?.contains("本机牌组排程已变化") == true) { issue.toString() }
                check(db.loadSnapshot() == protectedCopy.toString() && db.getKv("desktop_restore") == binding.toString())
                db.saveSnapshot(oldSnapshot)
            }
            if (moved || removed) {
                val changed = JSONObject(oldSnapshot)
                changed.getJSONArray("cards").getJSONObject(1).put("deckId", "review-deck:default")
                db.saveSnapshot(changed.toString())
                val failure = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
                check(failure?.contains("本机复习卡归属已变化") == true) { failure.toString() }
                check(db.loadSnapshot() == changed.toString() && db.getKv("desktop_restore") == binding.toString())
                db.saveSnapshot(oldSnapshot)
            }
            if (tree) local.put("parentId", JSONObject.NULL) else local.put("title", "本机改名")
            db.saveSnapshot(copy.toString())
            val problem = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
            check(problem?.contains("本机牌组已变化") == true)
            check(db.loadSnapshot() == copy.toString() && db.getKv("desktop_restore") == binding.toString())
            db.saveSnapshot(oldSnapshot)
        }
        if (linked) {
            val original = db.loadSnapshot()
            val changed = JSONObject(original)
            val marked = changed.getJSONArray("relations")
            (0 until marked.length()).map { marked.getJSONObject(it) }.single { it.has("anchor") }
                .getJSONObject("anchor").put("stamp", "changed")
            db.saveSnapshot(changed.toString())
            val rejected = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
            check(rejected?.contains("本机关联选区已变化") == true) { rejected.toString() }
            check(db.loadSnapshot() == changed.toString() && db.getKv("desktop_restore") == binding.toString())
            val local = JSONObject(original)
            val rows = local.getJSONArray("relations")
            (0 until rows.length()).map { rows.getJSONObject(it) }.single { !it.has("relatedRole") && !it.has("anchor") }
                .put("relatedRole", "parent")
            db.saveSnapshot(local.toString())
            val result = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
            check(result?.contains("本机关联已变化") == true) { result.toString() }
            check(db.loadSnapshot() == local.toString() && db.getKv("desktop_restore") == binding.toString())
            val swapped = JSONObject(original)
            val row = swapped.getJSONArray("prerequisites").getJSONObject(0)
            row.put("dependentAnchor", row.getJSONObject("prerequisiteAnchor"))
            db.saveSnapshot(swapped.toString())
            val refused = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
            check(refused?.contains("本机先修已变化") == true) { refused.toString() }
            check(db.loadSnapshot() == swapped.toString() && db.getKv("desktop_restore") == binding.toString())
            val modified = JSONObject(original).put("prerequisites", JSONArray())
            db.saveSnapshot(modified.toString())
            val conflict = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
            check(conflict?.contains("本机先修已变化") == true) { conflict.toString() }
            check(db.loadSnapshot() == modified.toString() && db.getKv("desktop_restore") == binding.toString())
            db.saveSnapshot(original)
        }
        if (compact || pruned) {
            val before = db.loadSnapshot()
            val changed = JSONObject(binding.toString())
            changed.getJSONArray("retiredMemory").put("memory:" + "0".repeat(64))
            db.setKv("desktop_restore", changed.toString())
            val rejected = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
            check(rejected?.contains("清理回执与回溯记录不一致") == true) { rejected.toString() }
            check(db.loadSnapshot() == before && db.getKv("desktop_restore") == changed.toString())
            db.setKv("desktop_restore", binding.toString())
        }
        if (addOnly || args[9] == "体系新增提取卡嵌套") checkSystemRollback(db, assets)
        if (branch || excerpt) checkSystemRollback(db, assets, folderChange = true)
        if (reconnect) {
            checkSystemRollback(db, assets, folderChange = true)
            verifyHistory()
        }
        if (args[9] in setOf("体系目录删除", "体系已删再恢复", "体系目录删除后撤销")) {
            checkSystemRollback(db, assets, folderChange = true)
        }
        var confirmed: List<List<String?>>? = null
        if (args[9].contains("子树单独拒绝")) {
            val before = db.loadSnapshot()
            val heads = db.getKv("content_heads")
            val known = db.knownOpIds()
            val pending = db.pendingOps().map { it.first }
            val result = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
            check(result?.contains("回收站记录与原卡或删除状态不一致") == true) { result.toString() }
            check(db.loadSnapshot() == before && db.getKv("desktop_restore") == binding.toString())
            check(db.getKv("content_heads") == heads && db.knownOpIds() == known && db.pendingOps().map { it.first } == pending)
            return
        }
        repeat(2) {
            val result = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
            check(result == null) { result!! }
            check(card().getString("content") == (if (settingsOnly || addOnly || holdTopic) "" else "重连新文 ") + expectedContent)
            verifyAttachments()
            verifyHistory(true)
            check(card().getInt("readingReps") == reps)
            check(db.pendingOps().isEmpty() && assets.verified(args[7]))
            val current = businessRows(db)
            if (confirmed == null) confirmed = current
            else check(confirmed == current) { "重复重连改变了业务记录。" }
        }
        if (settingsOnly) {
            val edited = JSONObject(db.loadSnapshot())
            edited.getJSONObject("settings").put("readingPendingDays", 12)
                .put("laterFolders",JSONObject().put("folder:unfiled",JSONObject().put("threshold",3).put("action","tag")))
            val groups = edited.getJSONObject("deckSettings")
            val key = groups.keys().next() as String
            groups.getJSONObject(key).put("newPerDay", 37)
            edited.put("deckEdited", JSONObject().put(key,true))
            db.commitProfiles(edited.toString())
            check(JSONObject(checkNotNull(db.getKv("desktop_restore"))).has("profileDraft"))
            val staged = checkNotNull(db.getKv("desktop_restore"))
            val stagedData = db.loadSnapshot()
            val prior = JSONObject(staged).getJSONObject("studyProfiles").getJSONObject("readingPendingDays")
            val conflict = JSONObject().put("key","readingPendingDays").put("value", 13)
                .put("valueHash", StudyProfiles.digest("readingPendingDays",13))
                .put("deviceId","pc").put("updatedAt",prior.getLong("updatedAt")+1)
                .put("ancestors",JSONArray().put(prior.get("version")))
            val failure = runCatching {
                ProfileEdits.plan(edited, JSONObject(staged), JSONArray().put(conflict), false)
            }.exceptionOrNull()
            check(failure?.message?.contains("两端均修改") == true)
            check(db.loadSnapshot() == stagedData && db.getKv("desktop_restore") == staged)
            repeat(3) { attempt ->
                // 对端已保存而本机事务尚未提交，重试应只确认既有版本。
                if (attempt == 1) {
                    db.setKv("desktop_restore",staged)
                    db.saveSnapshot(stagedData)
                }
                val result = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
                check(result == null) { result!! }
                val actual = JSONObject(db.loadSnapshot())
                check(!actual.has("deckEdited") && actual.getJSONObject("settings").getInt("readingPendingDays") == 12)
                check(actual.getJSONObject("deckSettings").getJSONObject(key).getInt("newPerDay") == 37)
                check(!JSONObject(checkNotNull(db.getKv("desktop_restore"))).has("profileDraft"))
            }
            val restored = JSONObject(db.loadSnapshot())
            restored.getJSONObject("deckSettings").remove(key)
            restored.put("deckEdited",JSONObject().put(key,true))
            db.commitProfiles(restored.toString())
            val issue = db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {})
            check(issue == null) { issue!! }
            check(!JSONObject(db.loadSnapshot()).getJSONObject("deckSettings").has(key))
        }
        val syncedEvents = db.knownOpIds()
        val stale = JSONObject(binding.toString()).put("generation", "a".repeat(64))
        db.setKv("desktop_restore", stale.toString())
        check(db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {}) != null)
        check(db.loadSyncConfig().get("restoreBlockedAddress") == peer)
        check(db.knownOpIds() == syncedEvents && assets.verified(args[7]))
        db.setKv("desktop_restore", binding.toString())
        val beforeRevoke = db.loadSnapshot()
        check(grants.receiveVerified(localId, args[4], peer, incoming.put("status", "revoked")) == "revoked")
        check(ShareInvites(dir).receiveVerified(localId, args[4], peer, incoming.put("status", "pending")) == "revoked")
        val bound = SyncClient(peer, "fixture", "test", localId, SyncProtocol.ASCENDING, binding, assets.invites)
        check(runCatching { bound.assertClockAligned() }.exceptionOrNull()?.message == "共享邀请尚未确认或已撤销。")
        check(db.runMobileSync(db.loadSyncConfig(), "test", true, assets, null, {}) != null)
        check(db.loadSyncConfig().get("restoreBlockedAddress") == peer)
        check(db.loadSnapshot() == beforeRevoke && db.knownOpIds() == syncedEvents)
        MobileRecovery(db, dir).recover(binding.getString("backup")) { true }
        check(!page.current())
        check(db.loadSnapshot() == old && db.pendingOps().single().first == "old-event")
        check(db.getKv("local_recovery_hold") != null && db.getKv("desktop_restore") == null)
        check(runCatching { ShareInvites(dir).requireActive(route, peer) }.isFailure)
        check(db.loadSyncConfig().pairingId() == localId)
        if (legacy) check(db.loadSyncConfig().get("deviceId") == "android-12345678")
    }
}
