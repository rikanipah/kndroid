package com.incremental.reading

import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 安卓端自动同步调度器（对齐 PC round-scheduler.ts + local-changes.ts）：
 * - 活跃期每 45–75 秒定时检查；
 * - 本机卡片/学习改动后防抖 1.5 秒（最长 10 秒）自动推送并唤醒对端；
 * - 收到对端 /sync/notify 后 1 秒内立即拉取；
 * - 失败按 [0, 15s, 60s, 3m, 10m] ±10% 指数退避，手动同步/恢复同步立即清退避。
 */
internal class SyncScheduler(
    private val canAutoSync: () -> Boolean,
    private val runRound: () -> AutoSyncOutcome,
    private val onRemoteChanged: (Boolean) -> Unit,
) : AutoCloseable {

    data class AutoSyncOutcome(
        val ok: Boolean,
        val changed: Boolean,
        val reloaded: Boolean,
        val offline: Boolean,
        val error: String?,
    )

    companion object {
        const val AUTO_SYNC_MIN_MS = 45_000L
        const val AUTO_SYNC_JITTER_MS = 30_000L
        const val LOCAL_CHANGE_DELAY_MS = 1_500L
        const val LOCAL_CHANGE_MAX_DELAY_MS = 10_000L
        const val NUDGE_DELAY_MS = 1_000L
        private val BACKOFF_BASE_MS = longArrayOf(0L, 15_000L, 60_000L, 180_000L, 600_000L)

        fun backoffDelayMs(failures: Int, jitter: Double = ThreadLocalRandom.current().nextDouble()): Long {
            val base = BACKOFF_BASE_MS[failures.coerceIn(0, BACKOFF_BASE_MS.lastIndex)]
            val factor = (1.0 + (jitter * 0.2 - 0.1)).coerceAtLeast(0.0)
            return (base * factor).toLong()
        }
    }

    private val lock = Any()
    private val timerPool: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "kasaneri-sync-sched").apply { isDaemon = true }
    }
    private val runPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kasaneri-sync-auto").apply { isDaemon = true }
    }

    private val closed = AtomicBoolean(false)
    private val foreground = AtomicBoolean(true)
    private val running = AtomicBoolean(false)
    private val rerunAfterCurrent = AtomicBoolean(false)
    private val consecutiveFailures = AtomicInteger(0)
    private val backoffUntilMs = AtomicLong(0L)
    private val lastCheckMs = AtomicLong(0L)
    private val liveStep = AtomicInteger(0)
    private val liveTransfers = AtomicInteger(0)
    @Volatile private var lastErrorText: String = ""

    private var periodicTask: ScheduledFuture<*>? = null
    private var changeTask: ScheduledFuture<*>? = null
    private var nudgeTask: ScheduledFuture<*>? = null
    private var firstChangeAtMs: Long = 0L

    fun isRunning(): Boolean = running.get()

    fun isPendingPush(): Boolean = synchronized(lock) {
        changeTask != null || rerunAfterCurrent.get()
    }

    fun onProgress(step: Int) {
        if (step == -1) liveTransfers.set(1)
        else if (step == -2) liveTransfers.set(0)
        else if (step >= 0) liveStep.set(step)
    }

    fun enterManualRun() {
        running.set(true)
        liveStep.set(0)
        liveTransfers.set(0)
        clearBackoff()
    }

    fun exitManualRun(error: String?, offline: Boolean = false) {
        running.set(false)
        liveTransfers.set(0)
        lastCheckMs.set(System.currentTimeMillis())
        if (error == null) {
            liveStep.set(4)
            clearBackoff()
            lastErrorText = ""
        } else {
            lastErrorText = if (offline) "离线" else error
        }
        if (rerunAfterCurrent.getAndSet(false)) {
            notifyLocalChange()
        }
    }

    fun clearBackoff() {
        consecutiveFailures.set(0)
        backoffUntilMs.set(0L)
    }

    fun setForeground(active: Boolean) {
        val prev = foreground.getAndSet(active)
        if (closed.get()) return
        if (!active) {
            synchronized(lock) {
                periodicTask?.cancel(false)
                periodicTask = null
            }
            return
        }
        schedulePeriodic()
        if (!prev && canAutoSync()) {
            val elapsed = System.currentTimeMillis() - lastCheckMs.get()
            if (elapsed >= 30_000L && System.currentTimeMillis() >= backoffUntilMs.get()) {
                scheduleImmediate(1_500L, bypassBackoff = false)
            }
        }
    }

    fun configure(enabled: Boolean) {
        if (closed.get()) return
        clearBackoff()
        if (!enabled) {
            cancelAllTimers()
            lastErrorText = ""
            return
        }
        schedulePeriodic()
    }

    fun onLibrarySwitched() {
        cancelAllTimers()
        clearBackoff()
        rerunAfterCurrent.set(false)
        lastErrorText = ""
        liveStep.set(0)
        liveTransfers.set(0)
    }

    /** 本机产生可同步写操作后触发防抖推送（1.5s 防抖，最多合并等待 10s）。 */
    fun notifyLocalChange() {
        if (closed.get() || !canAutoSync()) return
        synchronized(lock) {
            if (running.get()) {
                rerunAfterCurrent.set(true)
                return
            }
            val now = System.currentTimeMillis()
            if (changeTask == null) firstChangeAtMs = now
            else changeTask?.cancel(false)
            val remainingMax = (LOCAL_CHANGE_MAX_DELAY_MS - (now - firstChangeAtMs)).coerceAtLeast(0L)
            val delay = minOf(LOCAL_CHANGE_DELAY_MS, remainingMax)
            changeTask = timerPool.schedule({
                synchronized(lock) { changeTask = null }
                dispatchAutoRun(bypassBackoff = true)
            }, delay, TimeUnit.MILLISECONDS)
        }
    }

    /** 收到对端 /sync/notify 唤醒时 1 秒防抖拉取，并清除当前退避。 */
    fun notifyFromPeer() {
        if (closed.get() || !canAutoSync()) return
        clearBackoff()
        scheduleImmediate(NUDGE_DELAY_MS, bypassBackoff = true)
    }

    private fun scheduleImmediate(delayMs: Long, bypassBackoff: Boolean) {
        synchronized(lock) {
            nudgeTask?.cancel(false)
            nudgeTask = timerPool.schedule({
                synchronized(lock) { nudgeTask = null }
                dispatchAutoRun(bypassBackoff)
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun schedulePeriodic() {
        if (closed.get() || !foreground.get()) return
        synchronized(lock) {
            periodicTask?.cancel(false)
            val delay = AUTO_SYNC_MIN_MS + ThreadLocalRandom.current().nextLong(AUTO_SYNC_JITTER_MS)
            periodicTask = timerPool.schedule({
                synchronized(lock) { periodicTask = null }
                dispatchAutoRun(bypassBackoff = false)
                schedulePeriodic()
            }, delay, TimeUnit.MILLISECONDS)
        }
    }

    private fun dispatchAutoRun(bypassBackoff: Boolean) {
        if (closed.get() || !canAutoSync()) return
        if (!bypassBackoff && System.currentTimeMillis() < backoffUntilMs.get()) return
        if (!running.compareAndSet(false, true)) {
            if (bypassBackoff) rerunAfterCurrent.set(true)
            return
        }
        runPool.execute {
            liveStep.set(0)
            liveTransfers.set(0)
            try {
                if (closed.get() || !canAutoSync()) return@execute
                val outcome = runRound()
                lastCheckMs.set(System.currentTimeMillis())
                if (outcome.ok) {
                    liveStep.set(4)
                    clearBackoff()
                    lastErrorText = ""
                    if (outcome.changed || outcome.reloaded) {
                        onRemoteChanged(outcome.reloaded)
                    }
                } else {
                    val fails = consecutiveFailures.incrementAndGet()
                    backoffUntilMs.set(System.currentTimeMillis() + backoffDelayMs(fails))
                    lastErrorText = if (outcome.offline) "离线" else (outcome.error ?: "同步失败")
                }
            } catch (e: Exception) {
                val fails = consecutiveFailures.incrementAndGet()
                backoffUntilMs.set(System.currentTimeMillis() + backoffDelayMs(fails))
                lastErrorText = e.message ?: "同步失败"
            } finally {
                liveTransfers.set(0)
                running.set(false)
                if (!closed.get() && rerunAfterCurrent.getAndSet(false)) {
                    notifyLocalChange()
                }
            }
        }
    }

    private fun cancelAllTimers() {
        synchronized(lock) {
            periodicTask?.cancel(false)
            periodicTask = null
            changeTask?.cancel(false)
            changeTask = null
            nudgeTask?.cancel(false)
            nudgeTask = null
        }
    }

    fun appendStatus(view: JSONObject) {
        view.put("running", running.get())
        view.put("pendingPush", isPendingPush())
        view.put("lastCheck", lastCheckMs.get())
        view.put("backoffUntil", backoffUntilMs.get())
        view.put("transfers", liveTransfers.get())
        if (running.get()) view.put("syncStep", liveStep.get())
        if (lastErrorText.isNotEmpty()) view.put("error", lastErrorText)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        cancelAllTimers()
        runCatching { timerPool.shutdownNow() }
        runCatching { runPool.shutdownNow() }
    }
}
