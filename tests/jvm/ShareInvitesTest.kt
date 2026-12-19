package com.incremental.reading

import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.json.JSONObject

fun main() {
    val root = Files.createTempDirectory("synthetic-invites-").toFile()
    try {
        fun id() = UUID.randomUUID().toString()
        val local = id()
        val paired = id()
        val address = "127.0.0.1:38641"
        val grants = ShareInvites(root)
        val route = JSONObject().put("sharedId", id()).put("deviceId", local).put("targetId", paired).put("inviteId", id())
        fun message(status: String) = JSONObject(route.toString()).put("deviceId", paired).put("targetId", local)
            .put("name", "合成库").put("status", status)
        fun incoming(status: String) = ShareInvites(root).receiveVerified(local, paired, address, message(status))
        fun denied(action: () -> Unit) = check(runCatching(action).isFailure)
        grants.requireUnmanaged(address)
        denied { grants.requireActive(route, address) }
        denied { grants.receiveVerified(local, id(), address, message("pending")) }
        denied { grants.receiveVerified(id(), paired, address, message("pending")) }
        denied { incoming("accepted") }
        check(incoming("revoked") == "revoked" && incoming("pending") == "revoked")
        denied { grants.decide(route, address, "accepted") }
        denied { grants.requireUnmanaged(address) }
        route.put("inviteId", id())
        check(incoming("pending") == "pending")
        denied { grants.decide(route, "wrong", "accepted") }
        denied { grants.receiveVerified(local, paired, address, message("pending").put("inviteId", id())) }
        grants.decide(route, address, "rejected")
        check(incoming("pending") == "rejected")
        denied { grants.decide(route, address, "accepted") }
        route.put("inviteId", id())
        check(incoming("pending") == "pending")
        grants.decide(route, address, "accepted")
        denied { ShareInvites(root).requireActive(route, address) }
        grants.decide(route, address, "revoked")
        check(incoming("pending") == "revoked")
        denied { grants.requireActive(route, address) }
        File(root, "share-invites.json").writeText("{")
        denied { grants.requireUnmanaged(address) }
        denied { incoming("pending") }
        println("PASS wrong peer, early revocation, duplicate invite, rejection, queued decision and damaged state")
    } finally {
        File(root, "share-invites.json").delete()
        root.delete()
    }
}
