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

    /** The session's end and the give-back can themselves drop the phone's link for a moment within this time. */
    internal const val RETURN_SETTLE_MILLIS = 15_000L

    /** Shorter absences are a link that flapped, not a phone that left the car. */
    internal const val RETURN_ABSENCE_MILLIS = 10_000L

    private const val KEY_HOLD_BOOT = "hold_boot"
    private const val KEY_HOLD_SET_ELAPSED = "hold_set_elapsed"
    private const val KEY_HOLD_UNTIL_ELAPSED = "hold_until_elapsed"
    private const val KEY_END_BOOT = "end_boot"
    private const val KEY_END_ELAPSED = "end_elapsed"
    private const val KEY_GIVE_BACK_BOOT = "give_back_boot"
    private const val KEY_GIVE_BACK_ELAPSED = "give_back_elapsed"
    private const val KEY_LEFT_BOOT = "left_boot"
    private const val KEY_LEFT_ELAPSED = "left_elapsed"

    /** Pure snapshot of persisted wake-hold marks for unit-testable decision logic. */
    internal data class State(
        val holdBoot: Int = -1,
        val holdSetElapsedMs: Long = -1L,
        val holdUntilElapsedMs: Long = -1L,
        val endBoot: Int = -1,
        val endElapsedMs: Long = -1L,
        val giveBackBoot: Int = -1,
        val giveBackElapsedMs: Long = -1L,
        val leftBoot: Int = -1,
        val leftElapsedMs: Long = -1L,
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
        return state.copy(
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
     * this boot and at most 2 minutes ago; never shortens a hold already running. Notes the time either
     * way, for [isReturn]. Returns null when nothing should change.
     */
    internal fun afterLinkGiveBack(state: State, currentBoot: Int, nowElapsedMs: Long): State? {
        if (!isSameBootMark(state.endBoot, state.endElapsedMs, currentBoot, nowElapsedMs)) return null
        if (nowElapsedMs - state.endElapsedMs > SESSION_END_WINDOW_MILLIS) return null
        val candidateUntil = nowElapsedMs + GIVE_BACK_HOLD_MILLIS
        val noted = state.copy(giveBackBoot = currentBoot, giveBackElapsedMs = nowElapsedMs)
        if (isHeld(state, currentBoot, nowElapsedMs) && state.holdUntilElapsedMs >= candidateUntil) return noted
        return noted.copy(
            holdBoot = currentBoot,
            holdSetElapsedMs = nowElapsedMs,
            holdUntilElapsedMs = candidateUntil,
        )
    }

    /**
     * Pure decision: whether the phone connecting at [nowElapsedMs] came back to the car, rather than being
     * reached by DiPlay's give-back. Only a phone that left counts: its link dropped well after both the
     * session's end and the last give-back, and stayed away for a while. In doubt this is false, so CarPlay
     * does not reopen by itself while the driver stays in the car after Disconnect or Exit. A phone that
     * left sooner than [RETURN_SETTLE_MILLIS] after them is therefore not recognised until the hold ends.
     */
    internal fun isReturn(state: State, currentBoot: Int, nowElapsedMs: Long): Boolean {
        if (!isSameBootMark(state.leftBoot, state.leftElapsedMs, currentBoot, nowElapsedMs)) return false
        if (nowElapsedMs - state.leftElapsedMs < RETURN_ABSENCE_MILLIS) return false
        val end = state.endElapsedMs.takeIf { isSameBootMark(state.endBoot, it, currentBoot, nowElapsedMs) } ?: return false
        val giveBack = state.giveBackElapsedMs
            .takeIf { isSameBootMark(state.giveBackBoot, it, currentBoot, nowElapsedMs) } ?: end
        return state.leftElapsedMs - maxOf(end, giveBack) >= RETURN_SETTLE_MILLIS
    }

    /** The selected phone's Bluetooth link to the car dropped. Only matters, and is only noted, during a hold. */
    @Synchronized
    fun phoneLeft(context: Context) {
        val appContext = context.applicationContext ?: context
        val now = elapsedRealtime()
        val boot = bootCountProvider(appContext)
        val state = read(appContext)
        if (isHeld(state, boot, now)) write(appContext, state.copy(leftBoot = boot, leftElapsedMs = now))
    }

    /** The selected phone connected during a hold: whether it came back to the car (see [isReturn]). */
    @Synchronized
    fun phoneReturned(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        val state = read(appContext)
        if (state.leftElapsedMs < 0L) return false
        val returned = isReturn(state, bootCountProvider(appContext), elapsedRealtime())
        // Connected now: a later connection needs a new absence.
        write(appContext, state.copy(leftBoot = -1, leftElapsedMs = -1L))
        return returned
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
            giveBackBoot = p.getInt(KEY_GIVE_BACK_BOOT, -1),
            giveBackElapsedMs = p.getLong(KEY_GIVE_BACK_ELAPSED, -1L),
            leftBoot = p.getInt(KEY_LEFT_BOOT, -1),
            leftElapsedMs = p.getLong(KEY_LEFT_ELAPSED, -1L),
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
            .putInt(KEY_GIVE_BACK_BOOT, state.giveBackBoot)
            .putLong(KEY_GIVE_BACK_ELAPSED, state.giveBackElapsedMs)
            .putInt(KEY_LEFT_BOOT, state.leftBoot)
            .putLong(KEY_LEFT_ELAPSED, state.leftElapsedMs)
            .commit()
    }

    private fun readBootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }
            .getOrDefault(-1)
}
