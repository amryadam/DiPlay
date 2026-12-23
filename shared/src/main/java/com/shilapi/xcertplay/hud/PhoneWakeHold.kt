package com.shilapi.xcertplay.hud

import android.content.Context
import android.os.SystemClock
import android.provider.Settings

/**
 * Holds off Bluetooth wake-up briefly after the driver ends CarPlay or right before DiPlay gives
 * the car's Bluetooth links back.
 *
 * On the Geely Monjaro KX11, Bluetooth wake and both link drops are on by default. When a session
 * ends or DiPlay exits, giving the car's A2DP/HFP links back calls `setPriority(ON)` and
 * `connect()`, which can raise `ACTION_ACL_CONNECTED` and reopen DiPlay by itself.
 *
 * State lives only in its own SharedPreferences and is written with `commit()` because DiPlay's
 * process may be killed immediately after Disconnect, Exit, or a recents swipe. Uses
 * [SystemClock.elapsedRealtime] (counts sleep and ignores wall-clock jumps) together with
 * [Settings.Global.BOOT_COUNT] so marks from an earlier boot are always void.
 */
object PhoneWakeHold {
    internal const val PREFS = "diplay_phone_wake_hold"
    internal const val DRIVER_HOLD_MILLIS = 2 * 60_000L
    internal const val SESSION_END_WINDOW_MILLIS = 2 * 60_000L
    internal const val GIVE_BACK_HOLD_MILLIS = 60_000L

    private const val KEY_HOLD_BOOT = "hold_boot"
    private const val KEY_HOLD_SET_ELAPSED = "hold_set_elapsed"
    private const val KEY_HOLD_UNTIL_ELAPSED = "hold_until_elapsed"
    private const val KEY_END_BOOT = "end_boot"
    private const val KEY_END_ELAPSED = "end_elapsed"

    /** Pure snapshot of persisted wake-hold marks for unit-testable decision logic. */
    internal data class State(
        val holdBoot: Int = -1,
        val holdSetElapsedMs: Long = -1L,
        val holdUntilElapsedMs: Long = -1L,
        val endBoot: Int = -1,
        val endElapsedMs: Long = -1L,
    )

    @Volatile
    internal var elapsedRealtime: () -> Long = SystemClock::elapsedRealtime

    @Volatile
    internal var bootCountProvider: (Context) -> Int = ::readBootCount

    /** Restores default clock and boot-count providers after unit tests. */
    internal fun resetProvidersForTest() {
        elapsedRealtime = SystemClock::elapsedRealtime
        bootCountProvider = ::readBootCount
    }

    /**
     * Pure check: whether a saved mark belongs to the current boot.
     * When [Settings.Global.BOOT_COUNT] is readable on both sides, the counts must match.
     * When it cannot be read (-1), a saved elapsed time later than [nowElapsedMs] proves a reboot.
     */
    internal fun isSameBootMark(
        savedBoot: Int,
        savedElapsedMs: Long,
        currentBoot: Int,
        nowElapsedMs: Long,
    ): Boolean {
        if (savedElapsedMs < 0L || nowElapsedMs < savedElapsedMs) return false
        if (currentBoot >= 0 && savedBoot >= 0) return savedBoot == currentBoot
        return true
    }

    /** Pure decision: whether [state] holds Bluetooth wake at [nowElapsedMs] during [currentBoot]. */
    internal fun isHeld(state: State, currentBoot: Int, nowElapsedMs: Long): Boolean {
        if (state.holdSetElapsedMs < 0L || state.holdUntilElapsedMs <= state.holdSetElapsedMs) return false
        if (!isSameBootMark(state.holdBoot, state.holdSetElapsedMs, currentBoot, nowElapsedMs)) return false
        return nowElapsedMs < state.holdUntilElapsedMs
    }

    /** Pure transition for [driverEnded]: holds wake for 2 minutes (never shortening) and marks session end. */
    internal fun afterDriverEnded(state: State, currentBoot: Int, nowElapsedMs: Long): State {
        val candidateUntil = nowElapsedMs + DRIVER_HOLD_MILLIS
        val keepExisting = isHeld(state, currentBoot, nowElapsedMs) && state.holdUntilElapsedMs >= candidateUntil
        return State(
            holdBoot = if (keepExisting) state.holdBoot else currentBoot,
            holdSetElapsedMs = if (keepExisting) state.holdSetElapsedMs else nowElapsedMs,
            holdUntilElapsedMs = if (keepExisting) state.holdUntilElapsedMs else candidateUntil,
            endBoot = currentBoot,
            endElapsedMs = nowElapsedMs,
        )
    }

    /** Pure transition for [sessionEnded]: records session end only, leaving any active hold untouched. */
    internal fun afterSessionEnded(state: State, currentBoot: Int, nowElapsedMs: Long): State =
        state.copy(endBoot = currentBoot, endElapsedMs = nowElapsedMs)

    /**
     * Pure transition for [linkGiveBack]: holds wake for 60 s only when the last session end is of
     * this boot and at most 2 minutes ago; never shortens a hold already running. Returns null when
     * nothing should change.
     */
    internal fun afterLinkGiveBack(state: State, currentBoot: Int, nowElapsedMs: Long): State? {
        if (!isSameBootMark(state.endBoot, state.endElapsedMs, currentBoot, nowElapsedMs)) return null
        if (nowElapsedMs - state.endElapsedMs > SESSION_END_WINDOW_MILLIS) return null
        val candidateUntil = nowElapsedMs + GIVE_BACK_HOLD_MILLIS
        if (isHeld(state, currentBoot, nowElapsedMs) && state.holdUntilElapsedMs >= candidateUntil) return null
        return state.copy(
            holdBoot = currentBoot,
            holdSetElapsedMs = nowElapsedMs,
            holdUntilElapsedMs = candidateUntil,
        )
    }

    /** The driver pressed Disconnect/Exit or swiped DiPlay away: holds wake for 2 minutes and marks session end. */
    @Synchronized
    fun driverEnded(context: Context) {
        val appContext = context.applicationContext ?: context
        val now = elapsedRealtime()
        val boot = bootCountProvider(appContext)
        write(appContext, afterDriverEnded(read(appContext), boot, now))
    }

    /** A session ended for any reason: records boot and elapsed time only; does not itself hold wake. */
    @Synchronized
    fun sessionEnded(context: Context) {
        val appContext = context.applicationContext ?: context
        val now = elapsedRealtime()
        val boot = bootCountProvider(appContext)
        write(appContext, afterSessionEnded(read(appContext), boot, now))
    }

    /**
     * Called right before DiPlay gives a Bluetooth link back. Holds wake for 60 s only if the last
     * session end is of this boot and at most 2 minutes ago; never shortens a running hold.
     */
    @Synchronized
    fun linkGiveBack(context: Context) {
        val appContext = context.applicationContext ?: context
        val now = elapsedRealtime()
        val boot = bootCountProvider(appContext)
        val updated = afterLinkGiveBack(read(appContext), boot, now) ?: return
        write(appContext, updated)
    }

    /** A CarPlay session started: clears all hold and session-end marks. */
    @Synchronized
    fun sessionStarted(context: Context) {
        val appContext = context.applicationContext ?: context
        prefs(appContext).edit().clear().commit()
    }

    /** Whether Bluetooth wake is currently held off. */
    @Synchronized
    fun holdsWake(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        val now = elapsedRealtime()
        val boot = bootCountProvider(appContext)
        return isHeld(read(appContext), boot, now)
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun read(context: Context): State {
        val p = prefs(context)
        return State(
            holdBoot = p.getInt(KEY_HOLD_BOOT, -1),
            holdSetElapsedMs = p.getLong(KEY_HOLD_SET_ELAPSED, -1L),
            holdUntilElapsedMs = p.getLong(KEY_HOLD_UNTIL_ELAPSED, -1L),
            endBoot = p.getInt(KEY_END_BOOT, -1),
            endElapsedMs = p.getLong(KEY_END_ELAPSED, -1L),
        )
    }

    private fun write(context: Context, state: State) {
        // commit(), not apply(): the process may be killed right after Disconnect, Exit, or a swipe.
        prefs(context).edit()
            .putInt(KEY_HOLD_BOOT, state.holdBoot)
            .putLong(KEY_HOLD_SET_ELAPSED, state.holdSetElapsedMs)
            .putLong(KEY_HOLD_UNTIL_ELAPSED, state.holdUntilElapsedMs)
            .putInt(KEY_END_BOOT, state.endBoot)
            .putLong(KEY_END_ELAPSED, state.endElapsedMs)
            .commit()
    }

    private fun readBootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }
            .getOrDefault(-1)
}
