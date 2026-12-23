package com.shilapi.xcertplay.media

/**
 * Reference-counted owner for a native handle so [close] can mark it unusable and return at once
 * without freeing native memory while another thread is still inside a blocking native call.
 *
 * Multiple callers may hold references at the same time (for example, `stop()` waking a blocked
 * `read()`). The last thread to finish — either [close] when idle or the final active [withHandle]
 * call after [close] — invokes [onFree] exactly once, outside the internal lock.
 */
internal class RefCountedNativeHandle(
    private val handle: Long,
    private val onFree: (Long) -> Unit,
) {
    private val lock = Any()
    @Volatile private var closed = handle == 0L
    private var activeUsers = 0
    private var freed = handle == 0L

    /** True until [close] has been called (and false if constructed with a zero handle). */
    val isOpen: Boolean get() = !closed

    /**
     * Runs [block] with the live native handle, or returns [closedValue] without invoking [block]
     * once [close] has been called.
     */
    fun <T> withHandle(closedValue: T, block: (Long) -> T): T {
        val acquired = acquire()
        if (acquired == 0L) return closedValue
        return try {
            block(acquired)
        } finally {
            releaseUse()
        }
    }

    /**
     * Marks the handle closed so no further [withHandle] calls enter native code, and returns at once.
     * Frees immediately if no call is in flight; otherwise the last in-flight call frees it on exit.
     */
    fun close() {
        val toFree = synchronized(lock) {
            if (closed) return
            closed = true
            if (activeUsers == 0 && !freed) {
                freed = true
                handle
            } else {
                0L
            }
        }
        if (toFree != 0L) onFree(toFree)
    }

    private fun acquire(): Long = synchronized(lock) {
        if (closed) return 0L
        activeUsers++
        handle
    }

    private fun releaseUse() {
        val toFree = synchronized(lock) {
            check(activeUsers > 0) { "native handle released without a matching acquire" }
            activeUsers--
            if (closed && activeUsers == 0 && !freed) {
                freed = true
                handle
            } else {
                0L
            }
        }
        if (toFree != 0L) onFree(toFree)
    }
}
