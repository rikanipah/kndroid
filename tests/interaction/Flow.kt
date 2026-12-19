package com.incremental.reading

import android.app.Activity
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress

// 不打开系统文件选择器。附件草稿从与应用一致的私有目录检查。
internal class CardImages {
    companion object { const val PAGE = "file:///android_asset/mobile/index.html" }
    fun choosing() = false
    fun preserveReferences(json: String) { check(!json.contains("asset:")) }
    fun savedOriginal(id: String): Pair<File, String> = error("不上传附件")
    fun indexDownloaded(id: String) { check(id.matches(Regex("[a-f0-9]{64}"))) }
}

fun main(args: Array<String>) {
    val root = File(args[0])
    val peer = args[1]
    val db = syntheticDb(root)
    val page = LibraryPage()
    val cfg = db.loadSyncConfig().put("enabled", true).put("passphrase", "fixture")
        .put("peers", JSONArray().put(JSONObject().put("name", "桌面").put("addresses", JSONArray().put(peer))))
    db.saveSyncConfig(cfg)
    val local = cfg.pairingId()
    val activity = Activity(root)
    val images = CardImages()
    val assets = PrivateAssets(root)
    fun bridge(owner: LibraryPage) = NativeBridge(owner, db, "test", assets, images) {}
    val old = bridge(page)
    var current = old
    fun ui(step: String): String {
        println(JSONObject().put("step", step))
        while (true) {
            val message = JSONObject(readln())
            if (message.has("result")) return message.getString("result")
            val result = when (val method = message.getString("method")) {
                "loadSnapshot" -> current.loadSnapshot()
                "syncStatus" -> current.syncStatus()
                "saveSnapshot" -> { current.saveSnapshot(message.getString("value")); "" }
                "queueOp" -> { current.queueOp(message.getString("value")); "" }
                "syncRun" -> current.syncRun(message.getBoolean("value"))
                else -> error(method)
            }
            println(JSONObject().put("reply", result))
        }
    }
    val view = WebView(CardImages.PAGE, ::ui)
    val invitations = InvitationDialog(activity, view, db, page, "test")
    val recovery = RecoveryDialog(activity, view, db, page, images, "test")
    ui("open")
    ui("settings")
    val before = old.loadSnapshot()
    check(ui("invite") == "invite")
    invitations.request()
    activity.dispatch()
    val waiting = checkNotNull(activity.dialog)
    check(waiting.title == "接收桌面邀请？" && waiting.message.contains(peer) &&
        waiting.message.contains(local) && waiting.message.contains(cfg.getString("port")))
    activity.click("取消")
    check(activity.dialog == null && old.loadSnapshot() == before)
    // 不开放局域网监听。真实接收器在回环口收到邀请后，通过内置页面处理待确认项。
    val client = SyncClient(peer, "fixture", "test", local, SyncProtocol.ASCENDING)
    InvitationReceiver(root, client, local, 0, InetAddress.getByName("127.0.0.1")) { true }.use {
        println(JSONObject().put("pairingId", local).put("listen", it.localPort))
        check(checkNotNull(it.await()).getString("status") == "pending")
    }
    for (decision in listOf("稍后", "接受", "重发")) {
        check(ui("invite") == "invite")
        invitations.request()
        activity.dispatch()
        val prompt = checkNotNull(activity.dialog)
        check(prompt.message.contains("合成共享库") && prompt.message.contains(peer))
        activity.click(decision)
        if (decision != "稍后") activity.dispatch()
        check(old.loadSnapshot() == before && db.getKv("desktop_restore") == null)
        check(JSONObject(old.syncStatus()).getJSONObject("sync").getBoolean("sharedRestore") == (decision == "重发"))
    }
    System.err.println("PASS 邀请稍后处理、接受、回执不匹配后重发，确认共享未换库")
    ui("draft")
    val saved = old.loadSnapshot()
    val edited = JSONObject(saved).getJSONArray("cards").getJSONObject(0)
    check(edited.get("title") == "换库前的草稿" && edited.get("content") == "保留编辑内容" && edited.get("answer") == "原有答案")
    old.queueOp("""{"id":"old-event","kind":"reading"}""")
    val pending = db.pendingOps().map { it.first }.toSet()
    fun unchanged() {
        check(page.current() && saved == old.loadSnapshot() && db.getKv("desktop_restore") == null)
        check(db.pendingOps().map { it.first }.toSet() == pending && !activity.recreated)
    }
    fun request() {
        check(ui("restore") == "restore")
        recovery.request()
        activity.dispatch()
    }
    val draft = File(root, "attachment-drafts/unsaved.part")
    draft.parentFile!!.mkdirs()
    draft.writeText("保留草稿")
    request()
    check(activity.dialog == null && activity.toast.contains("草稿") && draft.readText() == "保留草稿")
    unchanged()
    check(draft.delete())
    request()
    val confirmation = checkNotNull(activity.dialog)
    check(confirmation.title == "应用桌面回溯快照？" && confirmation.message.contains("合成共享库") &&
        confirmation.message.contains(peer) && confirmation.message.contains("原有 ${pending.size} 条待发记录"))
    activity.click("取消")
    unchanged()
    System.err.println("PASS 草稿返回取消与保存、附件草稿拦截、取消换库保留原库与队列")
    request()
    activity.click("备份并回溯")
    check(activity.dialog?.cancelable == false)
    activity.dispatch()
    check(activity.recreated && activity.dialog == null) { activity.toast }
    check(!page.current() && runCatching { old.saveSnapshot(saved) }.isFailure)
    invitations.close()
    recovery.close()
    page.close()
    val binding = JSONObject(checkNotNull(db.getKv("desktop_restore")))
    check(binding.get("generation") == args[2] && db.pendingOps().isEmpty())
    LibraryPage().use { next ->
        val fresh = bridge(next)
        check(JSONObject(fresh.loadSnapshot()).getJSONArray("cards").getJSONObject(0).get("title") == "合成")
        current = fresh
        ui("open")
        ui("returned")
        check(JSONObject(fresh.loadSnapshot()).getJSONArray("cards").getJSONObject(0)
            .getString("content").startsWith("重连新文"))
        check(!JSONObject(fresh.syncStatus()).getJSONObject("sync").getBoolean("sharedRestore"))
    }
    MobileRecovery(db, root).recover(binding.getString("backup")) { true }
    check(db.loadSnapshot() == saved && db.pendingOps().map { it.first }.toSet() == pending)
    System.err.println("PASS 确认换库、旧页禁写、新页立即同步、读取新正文和返回、反向恢复已保存草稿与队列")
}
