package com.incremental.reading

import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** 使用合成目录与本机回环端口验证接收窗口的生命周期。 */
fun main() {
    val dir = Files.createTempDirectory("mobile-invitation-").toFile()
    val local = UUID.randomUUID().toString()
    val loop = InetAddress.getByName("127.0.0.1")
    val address = "127.0.0.1:38641"
    val client = SyncClient(address, "fixture", "test", local, SyncProtocol.ASCENDING)
    try {
        for (mode in listOf("cancel", "background", "incomplete")) {
            val enabled = AtomicBoolean(true)
            val started = CountDownLatch(1)
            val accepted = CountDownLatch(1)
            var calls = 0
            val receiver = InvitationReceiver(dir, client, local, 0, loop) {
                if (++calls >= 2) accepted.countDown()
                started.countDown()
                enabled.get()
            }
            val port = receiver.localPort
            var failure: Throwable? = null
            val worker = thread {
                try {
                    receiver.use { check(it.await() == null) }
                } catch (e: Throwable) {
                    if (e !is SocketException || enabled.get()) failure = e
                }
            }
            try {
                check(started.await(2, TimeUnit.SECONDS))
                if (mode == "incomplete") {
                    Socket(loop, port).use {
                        it.getOutputStream().write("POST /sync/share HTTP/1.1\r\n".toByteArray())
                        check(accepted.await(2, TimeUnit.SECONDS))
                        enabled.set(false)
                        receiver.close()
                    }
                } else {
                    enabled.set(false)
                    if (mode == "cancel") receiver.close()
                }
                worker.join(2500)
                check(!worker.isAlive && failure == null) { failure.toString() }
                check(runCatching { Socket(loop, port).close() }.isFailure)
                check(ShareInvites(dir).waiting(local, address) == null)
            } finally {
                receiver.close()
            }
        }
        println("PASS invitation cancellation, inactive page, unfinished request and listener shutdown")
    } finally {
        check(dir.delete())
    }
}
