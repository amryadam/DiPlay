package com.shilapi.xcertplay.airplay

import java.util.concurrent.atomic.AtomicReference

/**
 * Separates the driver's wanted CarPlay night mode (written only by [setNightMode]) from the
 * temporary flipped theme sent during a cluster-map refresh (Monjaro KX11).
 *
 * Every state transition and wire send runs under [lock] (the session's event write lock), and a
 * monotonic generation counter ensures an interrupted or delayed timer callback can never overwrite
 * a newer refresh or a real [setNightMode] call.
 */
internal class NightModeController(
    private val lock: Any,
    private val delayMillis: Long = DEFAULT_REFRESH_DELAY_MILLIS,
    private val isClosed: () -> Boolean,
    private val sendCommand: (Boolean) -> Boolean,
    private val log: (String) -> Unit = {},
    private val scheduleRestore: (delayMillis: Long, task: () -> Unit) -> () -> Unit = ::defaultSchedule,
) {
    /** Real desired theme; written only by [setNightMode], never by [refreshForCluster]. */
    private var wanted: Boolean? = null
    /** Theme queued for delivery once the event channel is ready. */
    private var pending: Boolean? = null
    /** Incremented on every [setNightMode] and [refreshForCluster] so stale timers are ignored. */
    private var refreshGeneration = 0L
    /** Non-blocking cancel handle for the active restore timer so [close] never needs [lock]. */
    private val cancelScheduled = AtomicReference<(() -> Unit)?>(null)
    /** Latched by [close] without taking [lock] so no send path can fire afterward. */
    @Volatile private var closed = false

    private fun closedNow(): Boolean = closed || isClosed()

    /** Sets the real desired theme, cancels any in-flight refresh, and sends [night] at once. */
    fun setNightMode(night: Boolean): Boolean = synchronized(lock) {
        wanted = night
        refreshGeneration++
        cancelScheduled.getAndSet(null)?.invoke()
        if (closedNow()) false else sendLocked(night)
    }

    /**
     * Nudges CarPlay's cluster map renderer by sending the opposite of [wanted], then restoring
     * [wanted] after [delayMillis]. A second refresh while one is in flight still flips from
     * [wanted] and restarts the restore delay.
     */
    fun refreshForCluster() {
        val logMessage = synchronized(lock) {
            if (closedNow()) return
            val target = wanted ?: return
            val opposite = !target
            val generation = ++refreshGeneration
            cancelScheduled.getAndSet(null)?.invoke()
            if (!sendCommand(opposite)) {
                // Opposite was never delivered; keep the wanted theme pending and skip scheduling a restore.
                pending = target
                return
            }
            pending = null
            val cancel = scheduleRestore(delayMillis) { restoreIfCurrent(generation) }
            cancelScheduled.set(cancel)
            if (closedNow()) cancelScheduled.getAndSet(null)?.invoke()
            "Cluster map: theme refresh, ${if (opposite) "dark" else "light"} then ${if (target) "dark" else "light"}"
        }
        log(logMessage)
    }

    /** Sends any queued night mode once the event channel connects; caller must hold [lock]. */
    fun flushPendingLocked(): Boolean {
        if (closedNow()) return false
        val night = pending ?: return true
        val sent = sendCommand(night)
        if (sent) pending = null
        return sent
    }

    /** Cancels any pending restore timer without taking [lock]. */
    fun close() {
        closed = true
        cancelScheduled.getAndSet(null)?.invoke()
    }

    private fun restoreIfCurrent(generation: Long) {
        synchronized(lock) {
            if (closedNow() || generation != refreshGeneration) return
            cancelScheduled.set(null)
            val target = wanted ?: return
            sendLocked(target)
        }
    }

    private fun sendLocked(night: Boolean): Boolean {
        pending = night
        return flushPendingLocked()
    }

    companion object {
        const val DEFAULT_REFRESH_DELAY_MILLIS = 300L

        private fun defaultSchedule(delayMillis: Long, task: () -> Unit): () -> Unit {
            val thread = Thread({
                try {
                    Thread.sleep(delayMillis)
                    task()
                } catch (_: InterruptedException) {
                }
            }, "airplay-cluster-theme").apply { isDaemon = true }
            thread.start()
            return { thread.interrupt() }
        }
    }
}
