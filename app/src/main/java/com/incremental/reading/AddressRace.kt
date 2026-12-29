package com.incremental.reading

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 多地址并发竞速连接（Happy Eyeballs 策略，对齐 PC address-race.ts）：
 * 仅当候选地址不少于 2 条时错峰并发探测 /sync/health，首个可达地址立即胜出并终止其余等待。
 */
internal object AddressRace {
    const val STAGGER_MS = 150L
    const val PROBE_TIMEOUT_MS = 3000
    const val BUDGET_MS = 6000L

    data class Result(
        val winner: String?,
        val errors: Map<String, Exception>,
    )

    fun firstReachable(
        addresses: List<String>,
        probe: (String, Int) -> Unit,
        staggerMs: Long = STAGGER_MS,
        probeTimeoutMs: Int = PROBE_TIMEOUT_MS,
        budgetMs: Long = BUDGET_MS,
    ): Result {
        if (addresses.size < 2) return Result(null, emptyMap())
        val winner = AtomicReference<String?>(null)
        val errors = ConcurrentHashMap<String, Exception>()
        val settled = AtomicBoolean(false)
        val pending = AtomicInteger(addresses.size)
        val done = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(minOf(6, addresses.size)) { r ->
            Thread(r, "kasaneri-addr-race").apply { isDaemon = true }
        }
        try {
            for ((index, addr) in addresses.withIndex()) {
                pool.execute {
                    try {
                        val delay = index * staggerMs
                        if (delay > 0L) {
                            if (done.await(delay, TimeUnit.MILLISECONDS)) return@execute
                        }
                        if (settled.get()) return@execute
                        probe(addr, probeTimeoutMs)
                        if (settled.compareAndSet(false, true)) {
                            winner.set(addr)
                            done.countDown()
                        }
                    } catch (e: Exception) {
                        errors[addr] = e
                    } finally {
                        if (pending.decrementAndGet() <= 0 && settled.compareAndSet(false, true)) {
                            done.countDown()
                        }
                    }
                }
            }
            done.await(budgetMs, TimeUnit.MILLISECONDS)
            settled.set(true)
            return Result(winner.get(), errors)
        } finally {
            pool.shutdownNow()
        }
    }
}
