package com.shilapi.xcertplay.hud

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.compat.HiddenApiExemptions
import com.shilapi.xcertplay.telecom.PhoneAudioRoute
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The car's Bluetooth phone (HFP client) link, as far as [CarCallLinkDrop] needs it.
 *
 * Ported from pull request #1443 by ghanta1996, with the safety and give-back semantics of
 * [CarMusicLinkDrop] and an active-call guard so a running call is never dropped.
 */
internal interface CarCallLink {
    /** Addresses whose HFP client link is up, or null while the profile can't be read. */
    fun connected(): List<String>?
    /** true accepted, false refused, null when the platform has no such call. */
    fun disconnect(address: String): Boolean?
    fun connect(address: String): Boolean?
    /** Whether the device is still paired with the car, or null when that can't be read. */
    fun bonded(address: String): Boolean?
    /** The car's connection setting (priority) for this device's call link, or null when it can't be read. */
    fun priority(address: String): Int?
    /** true accepted, false refused, null when the platform has no such call. */
    fun setPriority(address: String, priority: Int): Boolean?
    /** True while any call is active on this device or on the head unit; never drop or hold during a call. */
    fun callActive(address: String): Boolean
}

/** What DiPlay changed on the car's call link, kept across an app kill until it is given back. */
internal interface CarCallLinkJournal {
    /** The device whose call link DiPlay dropped. */
    fun dropped(): String?
    fun write(address: String?): Boolean
    /** The car's setting DiPlay turned off. */
    fun held(): HeldPriority?
    fun writeHeld(held: HeldPriority?): Boolean
}

/**
 * Pure decision logic for [CarCallLinkDrop]; no Android calls, so every branch is unit-testable.
 *
 * Ported from pull request #1443 by ghanta1996 and hardened to match upstream [CarMusicLinkGuard]:
 * commits restore notes before mutating the head unit, only holds plain `PRIORITY_ON`, restores
 * priority before reconnecting, and refuses to hold or drop while a call is active.
 */
internal class CarCallLinkGuard(private val journal: CarCallLinkJournal) {
    /** Whether the last [drop] disconnected this session's link; counts toward the re-drop cap. */
    var dropped = false
        private set

    /** Whether [hold] or [drop] skipped action because a call is currently running. */
    var deferredByCall = false
        private set

    /**
     * Keeps the car from connecting this session's HFP link again while CarPlay runs by setting
     * priority to [PRIORITY_OFF] when it is plain [PRIORITY_ON]. Never touches the link during a
     * running call, unless [duringCall] says that this call is CarPlay's.
     */
    fun hold(link: CarCallLink, address: String, duringCall: Boolean = false): String? {
        if (!duringCall && link.callActive(address)) {
            deferredByCall = true
            return "car Bluetooth calls not held off: a call is active"
        }
        val note = runCatching { journal.held() }.getOrNull()
        if (note != null && note.address.equals(address, ignoreCase = true)) return holdAgain(link, address)
        // One note at a time: another iPhone's setting is given back first.
        val staleLine = if (note != null) release(link) else null
        // A refused give-back keeps its note, and a new hold must not overwrite the only record
        // of the other iPhone's setting.
        if (staleLine != null && runCatching { journal.held() }.getOrNull() != null) {
            return "$staleLine; car Bluetooth calls not held off for this session's iPhone; it is dropped each time it comes back"
        }
        return listOfNotNull(staleLine, holdOwn(link, address)).joinToString("; ").ifEmpty { null }
    }

    private fun holdOwn(link: CarCallLink, address: String): String? {
        val before = link.priority(address)
            ?: return "car Bluetooth calls not held off: the car's setting for it can't be read; it is dropped each time it comes back"
        if (before == PRIORITY_OFF) return "car Bluetooth calls already off in the car's setting for this iPhone"
        if (before != PRIORITY_ON) return notGivenBack(before)
        if (!runCatching { journal.writeHeld(HeldPriority(address, before)) }.getOrDefault(false)) {
            return "car Bluetooth calls not held off: the restore note could not be saved"
        }
        return when (link.setPriority(address, PRIORITY_OFF)) {
            true -> "car Bluetooth calls held off for this session's iPhone until CarPlay ends (car setting was $before)"
            false -> {
                clearHeld()
                "car Bluetooth calls hold refused by the head unit; it is dropped each time it comes back"
            }
            null -> {
                clearHeld()
                "car Bluetooth calls hold unavailable on this head unit; it is dropped each time it comes back"
            }
        }
    }

    private fun holdAgain(link: CarCallLink, address: String): String? {
        val now = link.priority(address) ?: return null
        if (now == PRIORITY_OFF) return null
        if (now != PRIORITY_ON) {
            clearHeld()
            return notGivenBack(now)
        }
        if (!runCatching { journal.writeHeld(HeldPriority(address, now)) }.getOrDefault(false)) {
            return "car Bluetooth calls not held off: the restore note could not be saved"
        }
        return when (link.setPriority(address, PRIORITY_OFF)) {
            true -> "car Bluetooth calls held off again for this session's iPhone (the car had set it back to $now)"
            false -> {
                clearHeld()
                "car Bluetooth calls hold refused by the head unit; it is dropped each time it comes back"
            }
            null -> {
                clearHeld()
                "car Bluetooth calls hold unavailable on this head unit; it is dropped each time it comes back"
            }
        }
    }

    private fun notGivenBack(priority: Int): String =
        "car Bluetooth calls not held off: the car's setting for it ($priority) is one an app can't give back; " +
            "it is dropped each time it comes back"

    private fun release(link: CarCallLink): String? {
        val note = runCatching { journal.held() }.getOrNull() ?: return null
        val now = link.priority(note.address)
        if (now != null && now != PRIORITY_OFF && now != note.priority) {
            clearHeld()
            return "car Bluetooth calls setting not given back: the car has set its own value since ($now)"
        }
        return when (link.setPriority(note.address, note.priority)) {
            true -> {
                clearHeld()
                "car Bluetooth calls setting given back (${note.priority})"
            }
            null -> {
                clearHeld()
                "car Bluetooth calls setting can't be given back on this head unit: setPriority() is not available; " +
                    "it stays off until the car's own Bluetooth settings turn it on again"
            }
            false -> if (link.bonded(note.address) == false) {
                clearHeld()
                "car Bluetooth calls setting not given back: the iPhone is no longer paired with the car"
            } else {
                "car Bluetooth calls setting give-back refused; DiPlay tries again when it opens"
            }
        }
    }

    /** Whether DiPlay holds anything of the car's call link that [restore] has to give back. */
    fun pending(): Boolean = runCatching { journal.dropped() != null || journal.held() != null }.getOrDefault(false)

    /** Drops this session's call link if it is up and no call is active, returning the report line. */
    fun drop(link: CarCallLink, address: String, duringCall: Boolean = false): String {
        if (!duringCall && link.callActive(address)) {
            deferredByCall = true
            return "car Bluetooth calls drop skipped: a call is active"
        }
        val up = link.connected() ?: return "car Bluetooth calls drop skipped: the car's call profile can't be read"
        if (up.none { it.equals(address, ignoreCase = true) }) {
            return "car Bluetooth calls not connected for this session's iPhone; nothing to drop yet"
        }
        val stale = runCatching { journal.dropped() }.getOrNull()
        val staleLine = if (stale != null && !stale.equals(address, ignoreCase = true)) reconnect(link) else null
        return listOfNotNull(staleLine, dropOwn(link, address)).joinToString("; ")
    }

    private fun dropOwn(link: CarCallLink, address: String): String {
        if (!runCatching { journal.write(address) }.getOrDefault(false)) {
            return "car Bluetooth calls drop skipped: the restore note could not be saved"
        }
        return when (link.disconnect(address)) {
            true -> {
                dropped = true
                "car Bluetooth calls dropped for this session's iPhone until CarPlay ends"
            }
            false -> {
                clear()
                "car Bluetooth calls drop refused by the head unit; calls may still go to the car's Bluetooth phone"
            }
            null -> {
                clear()
                "car Bluetooth calls drop unavailable on this head unit; calls may still go to the car's Bluetooth phone"
            }
        }
    }

    /**
     * Gives back the car's setting first, then reconnects only a link DiPlay dropped: with the
     * setting still off the car would refuse the link. Returns the report line, or null when
     * nothing was changed.
     */
    fun restore(link: CarCallLink): String? =
        listOfNotNull(release(link), reconnect(link)).joinToString("; ").ifEmpty { null }

    private fun reconnect(link: CarCallLink): String? {
        val address = runCatching { journal.dropped() }.getOrNull() ?: return null
        when (link.bonded(address)) {
            false -> {
                clear()
                return "car Bluetooth calls not restored: the iPhone is no longer paired with the car"
            }
            null -> return "car Bluetooth calls restore postponed: Bluetooth can't be read; DiPlay retries when it opens"
            true -> Unit
        }
        val up = link.connected()
            ?: return "car Bluetooth calls restore postponed: the car's call profile can't be read; DiPlay retries when it opens"
        if (up.any { it.equals(address, ignoreCase = true) }) {
            clear()
            return "car Bluetooth calls back: the link is up again"
        }
        return when (link.connect(address)) {
            true -> {
                clear()
                "car Bluetooth calls reconnect requested"
            }
            null -> {
                clear()
                "car Bluetooth calls can't be reconnected on this head unit: connect() is not available"
            }
            false -> "car Bluetooth calls reconnect refused; DiPlay tries again when it opens"
        }
    }

    private fun clear() {
        runCatching { journal.write(null) }
    }

    private fun clearHeld() {
        runCatching { journal.writeHeld(null) }
    }

    companion object {
        /** BluetoothProfile.PRIORITY_OFF, hidden from the public SDK. */
        const val PRIORITY_OFF = 0
        /** BluetoothProfile.PRIORITY_ON, hidden from the public SDK. */
        const val PRIORITY_ON = 100

        /** Why this session leaves the car's call link alone, or null to drop it. */
        fun skipReason(enabled: Boolean, carBluetoothAudio: Boolean, address: String?): String? = when {
            !enabled -> "off in Settings"
            carBluetoothAudio -> "car Bluetooth calls left on: CarPlay audio plays over the car's Bluetooth"
            address == null -> "car Bluetooth calls left on: no iPhone known for this session"
            else -> null
        }

        /** Whether a state change of [device] means the car's call link to [phone] is (coming) up. */
        fun linkUp(state: Int, device: String?, phone: String?): Boolean =
            phone != null && device.equals(phone, ignoreCase = true) &&
                (state == BluetoothProfile.STATE_CONNECTED || state == BluetoothProfile.STATE_CONNECTING)
    }
}

/** A call as the car's Bluetooth phone (HFP client) reports it. */
internal data class CarCall(val id: Int, val state: Int, val outgoing: Boolean)

/**
 * Decides which calls CarPlay takes from the car's Bluetooth phone while that phone stays connected.
 *
 * CarPlay takes a call that rings, and one that is being dialled on the iPhone or in CarPlay. A call
 * the driver dials on the car's own phone stays there, and so does every call that is already running.
 */
internal class CarCallTaker {
    private var startedInCar = false

    /** [changed] is the call the car just announced; [current] are its calls now, or null when unreadable. */
    fun takes(changed: CarCall?, current: List<CarCall>?): Boolean {
        if (current == null) return false
        val live = current.filter { it.state != TERMINATED }
        if (live.isEmpty()) {
            startedInCar = false
            return false
        }
        if ((live + listOfNotNull(changed)).any { it.outgoing && it.id == STARTED_IN_CAR && it.state != TERMINATED }) {
            startedInCar = true
        }
        return !startedInCar && live.all { it.state == INCOMING || it.state == DIALING || it.state == ALERTING }
    }

    private companion object {
        // BluetoothHeadsetClientCall.CALL_STATE_*, hidden from the public SDK.
        const val DIALING = 2
        const val ALERTING = 3
        const val INCOMING = 4
        const val TERMINATED = 7
        /** HeadsetClientStateMachine.HF_ORIGINATED_CALL_ID. */
        const val STARTED_IN_CAR = -1
    }
}

/**
 * Optional: while a CarPlay session runs, drop the car's own Bluetooth hands-free link (HFP client)
 * to this session's iPhone so calls do not ring in both places, and give it back afterwards.
 *
 * Ported from pull request #1443 by ghanta1996, with the full crash/exit/swipe give-back guarantees
 * of [CarMusicLinkDrop] and an active-call guard so a running call is never dropped.
 *
 * With `callsOnly` the link stays up, so the car's own contacts and dialler work during CarPlay. DiPlay
 * then drops it only for a call that [CarCallTaker] gives to CarPlay, and gives it back after that call.
 * Dropping the link does not hang up: the KX11's Bluetooth closes its own call window and sends the
 * iPhone nothing.
 */
object CarCallLinkDrop {
    private const val TAG = "DiPlay-CarCallLink"
    private const val PREFS = "diplay_car_call_link"
    private const val KEY_DROPPED = "dropped_address"
    private const val KEY_HELD_ADDRESS = "held_address"
    private const val KEY_HELD_PRIORITY = "held_priority"
    /** BluetoothProfile.HEADSET_CLIENT, hidden from the public SDK. */
    private const val PROFILE_HEADSET_CLIENT = 16
    /** BluetoothHeadsetClient.ACTION_CONNECTION_STATE_CHANGED, hidden from the public SDK. */
    private const val ACTION_STATE = "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED"
    /** BluetoothHeadsetClient.ACTION_CALL_CHANGED, hidden from the public SDK. */
    private const val ACTION_CALL_CHANGED = "android.bluetooth.headsetclient.profile.action.AG_CALL_CHANGED"
    /** BluetoothHeadsetClient.ACTION_AUDIO_STATE_CHANGED, hidden from the public SDK. */
    private const val ACTION_AUDIO_STATE_CHANGED = "android.bluetooth.headsetclient.profile.action.AUDIO_STATE_CHANGED"
    /** BluetoothHeadsetClient.STATE_AUDIO_DISCONNECTED, hidden from the public SDK. */
    private const val STATE_AUDIO_DISCONNECTED = 0
    private const val DEBOUNCE_MILLIS = 500L
    /** Re-check interval while a drop is postponed by an active call or non-normal audio mode. */
    private const val CALL_POLL_MILLIS = 2_000L
    private const val EXTRA_CALL = "android.bluetooth.headsetclient.extra.CALL"
    /** Longer than an iPhone rings, for a call that CarPlay never reported. */
    private const val UNSEEN_CALL_MILLIS = 45_000L
    private const val RECONNECT_CHECK_MILLIS = 8_000L
    private const val MAX_RECONNECTS = 2
    /** Tries to give the link back after a call; later ones wait for the session's end. */
    private const val MAX_GIVE_BACKS = 5
    /** Exact hidden members of the Bluetooth phone classes used by this drop on Android 9 and 10. */
    internal val HIDDEN_API_EXEMPTIONS = arrayOf(
        "Landroid/bluetooth/BluetoothHeadsetClient;->connect(Landroid/bluetooth/BluetoothDevice;)Z",
        "Landroid/bluetooth/BluetoothHeadsetClient;->disconnect(Landroid/bluetooth/BluetoothDevice;)Z",
        "Landroid/bluetooth/BluetoothHeadsetClient;->getPriority(Landroid/bluetooth/BluetoothDevice;)I",
        "Landroid/bluetooth/BluetoothHeadsetClient;->setPriority(Landroid/bluetooth/BluetoothDevice;I)Z",
        "Landroid/bluetooth/BluetoothHeadsetClient;->getCurrentCalls(Landroid/bluetooth/BluetoothDevice;)Ljava/util/List;",
        "Landroid/bluetooth/BluetoothHeadsetClient;->getAudioState(Landroid/bluetooth/BluetoothDevice;)I",
        "Landroid/bluetooth/BluetoothHeadsetClientCall;->getId()I",
        "Landroid/bluetooth/BluetoothHeadsetClientCall;->getState()I",
        "Landroid/bluetooth/BluetoothHeadsetClientCall;->isOutgoing()Z",
    )
    private const val RESTORE_DELAY_MILLIS = 20_000L
    private const val PROXY_TIMEOUT_MILLIS = 5_000L
    private const val EXIT_RESTORE_TIMEOUT_MILLIS = 2_000L
    private const val MAX_DROPS_PER_WINDOW = 5
    private const val DROP_WINDOW_MILLIS = 60_000L

    private val main by lazy { Handler(Looper.getMainLooper()) }

    // Main thread only; [restoreBeforeExit] reads the owner from its own thread.
    @Volatile private var owner: Any? = null
    private var address: String? = null
    private var log: (String) -> Unit = {}
    private var proxy: BluetoothProfile? = null
    private var proxyRequested = false
    private val waiting = mutableListOf<(BluetoothProfile?) -> Unit>()
    private var receiver: BroadcastReceiver? = null
    private var unavailable = false
    private var app: Context? = null
    private var restoreLog: (String) -> Unit = {}
    private var restorePending = false
    private var dropMissedProxy = false
    private var deferredByCall = false
    private var capped = false
    private var lastPromptDrop = -DEBOUNCE_MILLIS
    private val dropTimes = ArrayDeque<Long>()
    private var callsOnly = false
    private var taker = CarCallTaker()
    /** CarPlay has a call for which the link was dropped. */
    private var taken = false
    private var takenSeen = false
    private var takenAt = 0L
    private var giveBacks = 0
    private var reconnects = 0
    internal var callPollRuns = 0
        private set
    private val drop = Runnable { withProxy { dropWith(it) } }
    private val promptDrop = Runnable { withProxy { if (dropWith(it)) scheduleDrop() } }
    private val callPoll = Runnable {
        callPollRuns++
        val currentOwner = owner ?: return@Runnable
        if (!deferredByCall || unavailable || capped) return@Runnable
        withProxy { if (owner === currentOwner) dropWith(it) }
    }
    private val takenPoll = Runnable { checkTakenCall() }
    private val reconnectCheck = Runnable { checkReconnected() }
    private val restoreLater = Runnable { restore(restoreLog) }
    private val proxyTimeout = Runnable { if (proxy == null && waiting.isNotEmpty()) flush(null) }

    /**
     * Drops the HFP client link for [owner]'s session if [enabled]. Never drops during an active
     * call; if a call is active when CarPlay starts, retries after the call ends. With [callsOnly]
     * the link stays up between calls.
     */
    fun start(
        context: Context,
        owner: Any,
        enabled: Boolean,
        carBluetoothAudio: Boolean,
        address: String?,
        stillActive: () -> Boolean,
        callsOnly: Boolean = false,
        log: (String) -> Unit,
    ) {
        val appContext = context.applicationContext
        main.post {
            app = appContext
            if (!stillActive()) return@post
            val skip = CarCallLinkGuard.skipReason(enabled, carBluetoothAudio, address)
                ?: if (unavailable) "car Bluetooth calls drop unavailable on this head unit; calls may still go to the car's Bluetooth phone" else null
            if (skip != null) {
                if (enabled) log(skip)
                if (this.owner != null) end(log) else scheduleRestore(log)
                // A live session started even with this drop skipped: clear any prior wake hold so
                // the driver's phone returning later can still wake CarPlay.
                PhoneWakeHold.sessionStarted(appContext)
                return@post
            }
            main.removeCallbacks(restoreLater)
            restorePending = false
            if (this.owner === owner && this.address.equals(address, ignoreCase = true) && this.callsOnly == callsOnly) {
                if (capped) {
                    resetCap()
                    register(appContext)
                }
                if (!callsOnly) scheduleDrop()
                return@post
            }
            unregister()
            resetCap()
            deferredByCall = false
            forgetTakenCall()
            this.callsOnly = callsOnly
            this.owner = owner
            this.address = address
            this.log = log
            PhoneWakeHold.sessionStarted(appContext)
            register(appContext)
            if (callsOnly) startCallsOnly(appContext, owner) else withProxy { if (this.owner === owner) dropWith(it) }
        }
    }

    private fun startCallsOnly(appContext: Context, session: Any) {
        log("car Bluetooth calls stay connected; DiPlay drops them only for a CarPlay call")
        // Left off by an earlier session or by the setting that drops the link all the time.
        if (CarCallLinkGuard(journal(appContext)).pending()) {
            taken = true
            takenSeen = true
            checkTakenCall()
        }
        withProxy { if (owner === session) onCarCalls(null, it) }
    }

    private fun onCarCalls(changed: Any?, open: BluetoothProfile?) {
        val appContext = app ?: return
        val phone = address ?: return
        if (owner == null || !callsOnly || taken || unavailable || capped) return
        val link = ProxyLink(appContext, open)
        if (taker.takes(changed?.let(link::read), link.calls(phone))) takeCall(open)
    }

    /** Drops the link in the middle of a call that is CarPlay's, so that it rings and speaks only there. */
    private fun takeCall(open: BluetoothProfile?) {
        val appContext = app ?: return
        val phone = address ?: return
        val link = ProxyLink(appContext, open)
        val guard = CarCallLinkGuard(journal(appContext))
        val lines = listOfNotNull(guard.hold(link, phone, duringCall = true), guard.drop(link, phone, duringCall = true))
        if (link.missingDisconnect) unavailable = true
        log("CarPlay call: " + lines.joinToString("; "))
        if (!taken) {
            takenSeen = false
            takenAt = SystemClock.elapsedRealtime()
        }
        // Also after a refused drop: the hold has to be given back.
        taken = guard.pending()
        giveBacks = 0
        main.removeCallbacks(reconnectCheck)
        main.removeCallbacks(takenPoll)
        if (taken) main.postDelayed(takenPoll, CALL_POLL_MILLIS)
        if (guard.dropped) countDrop()
    }

    private fun checkTakenCall() {
        val session = owner ?: return
        if (!taken) return
        withProxy { open ->
            val appContext = app
            val phone = address
            if (owner !== session || !taken || appContext == null || phone == null) return@withProxy
            main.removeCallbacks(takenPoll)
            val link = ProxyLink(appContext, open)
            if (link.carPlayCallActive()) takenSeen = true
            val waiting = !takenSeen && SystemClock.elapsedRealtime() - takenAt < UNSEEN_CALL_MILLIS
            if (waiting || link.callActive(phone)) {
                main.postDelayed(takenPoll, CALL_POLL_MILLIS)
                return@withProxy
            }
            val guard = CarCallLinkGuard(journal(appContext))
            guard.restore(link)?.let(log)
            if (guard.pending() && ++giveBacks < MAX_GIVE_BACKS) {
                main.postDelayed(takenPoll, CALL_POLL_MILLIS)
                return@withProxy
            }
            forgetTakenCall()
            main.postDelayed(reconnectCheck, RECONNECT_CHECK_MILLIS)
        }
    }

    /** connect() only asks for the link. Without it the car's contacts stay unavailable, so ask again. */
    private fun checkReconnected() {
        val session = owner ?: return
        withProxy { open ->
            val appContext = app
            val phone = address
            if (owner !== session || taken || appContext == null || phone == null) return@withProxy
            val link = ProxyLink(appContext, open)
            val up = link.connected() ?: return@withProxy
            if (up.any { it.equals(phone, ignoreCase = true) }) return@withProxy
            log("car Bluetooth calls did not come back after the call; connecting again: ${link.connect(phone)}")
            if (++reconnects < MAX_RECONNECTS) main.postDelayed(reconnectCheck, RECONNECT_CHECK_MILLIS)
        }
    }

    private fun forgetTakenCall() {
        main.removeCallbacks(takenPoll)
        main.removeCallbacks(reconnectCheck)
        taken = false
        takenSeen = false
        giveBacks = 0
        reconnects = 0
        taker = CarCallTaker()
    }

    /** Ends [owner]'s drop and later gives back priority and reconnects the link if DiPlay dropped it. */
    fun stop(context: Context, owner: Any, log: (String) -> Unit) {
        val appContext = context.applicationContext
        main.post {
            if (this.owner !== owner) return@post
            app = appContext
            end(log)
        }
    }

    /**
     * Gives back what a session left changed after a crash, process kill, power-off, or refused
     * restore (e.g. car Bluetooth off). Called on app open, Activity resume, and Monjaro boot.
     */
    fun restoreIfNeeded(context: Context) {
        val appContext = context.applicationContext
        main.post {
            app = appContext
            if (owner != null || restorePending) return@post
            scheduleRestore { Log.i(TAG, it) }
        }
    }

    /**
     * Gives everything back at once, whoever owns the drop, when DiPlay's process may not live
     * until the delayed restore (e.g. swiped away in recents). Main thread only.
     */
    fun restoreNow(context: Context, done: () -> Unit = {}) {
        app = context.applicationContext
        if (owner != null) end(log)
        val report: (String) -> Unit = if (restorePending) restoreLog else { line -> Log.i(TAG, line) }
        main.removeCallbacks(restoreLater)
        restore(report, done)
    }

    /**
     * [restoreNow] before DiPlay ends its own process: waits until it was tried, at most
     * [timeoutMillis]. Never call on the main thread, which makes the calls.
     */
    fun restoreBeforeExit(context: Context, timeoutMillis: Long = EXIT_RESTORE_TIMEOUT_MILLIS) {
        val appContext = context.applicationContext
        if (owner == null && !CarCallLinkGuard(journal(appContext)).pending()) return
        val tried = CountDownLatch(1)
        main.post { restoreNow(appContext) { tried.countDown() } }
        if (!runCatching { tried.await(timeoutMillis, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
            Log.w(TAG, "car Bluetooth calls not given back before the exit; DiPlay tries again when it opens")
        }
    }

    private fun resetCap() {
        capped = false
        dropTimes.clear()
    }

    private fun end(log: (String) -> Unit) {
        val appContext = app
        owner = null
        address = null
        this.log = {}
        deferredByCall = false
        forgetTakenCall()
        callsOnly = false
        unregister()
        resetCap()
        main.removeCallbacks(restoreLater)
        restorePending = false
        if (appContext != null) PhoneWakeHold.sessionEnded(appContext)
        scheduleRestore(log)
    }

    private fun scheduleRestore(log: (String) -> Unit) {
        val appContext = app ?: return
        if (restorePending) return
        if (!CarCallLinkGuard(journal(appContext)).pending()) {
            closeProxyIfIdle()
            return
        }
        main.removeCallbacks(restoreLater)
        restorePending = true
        restoreLog = log
        main.postDelayed(restoreLater, RESTORE_DELAY_MILLIS)
    }

    private fun restore(log: (String) -> Unit, done: () -> Unit = {}) {
        restorePending = false
        restoreLog = {}
        val appContext = app ?: return done()
        if (owner != null) return done()
        if (!CarCallLinkGuard(journal(appContext)).pending()) {
            closeProxyIfIdle()
            return done()
        }
        withProxy { open ->
            if (owner == null) {
                val guard = CarCallLinkGuard(journal(appContext))
                // Both restoring priority and calling connect() can make the car raise ACL_CONNECTED.
                if (open != null && guard.pending()) PhoneWakeHold.linkGiveBack(appContext)
                guard.restore(ProxyLink(appContext, open))?.let(log)
            }
            closeProxyIfIdle()
            done()
        }
    }

    /** Returns whether the link was read and not dropped (and not deferred by a call), so one follow-up may retry. */
    private fun dropWith(open: BluetoothProfile?): Boolean {
        val appContext = app ?: return false
        val phone = address ?: return false
        if (owner == null || unavailable || capped) return false
        dropMissedProxy = open == null
        val link = ProxyLink(appContext, open)
        val guard = CarCallLinkGuard(journal(appContext))
        val wasDeferred = deferredByCall
        val holdLine = if (open != null) guard.hold(link, phone) else null
        if (guard.deferredByCall) {
            deferredByCall = true
            if (!wasDeferred) holdLine?.let(log)
            scheduleCallPoll()
            return false
        }
        val line = guard.drop(link, phone)
        if (guard.deferredByCall) {
            deferredByCall = true
            if (!wasDeferred) log(listOfNotNull(holdLine, line).joinToString("; ")) else holdLine?.let(log)
            scheduleCallPoll()
            return false
        }
        deferredByCall = false
        main.removeCallbacks(callPoll)
        if (link.missingDisconnect) unavailable = true
        log(listOfNotNull(holdLine, line).joinToString("; "))
        if (guard.dropped) countDrop()
        return open != null && !guard.dropped && !unavailable
    }

    private fun countDrop() {
        val now = SystemClock.elapsedRealtime()
        dropTimes.addLast(now)
        while (dropTimes.isNotEmpty() && now - dropTimes.first() > DROP_WINDOW_MILLIS) dropTimes.removeFirst()
        if (dropTimes.size >= MAX_DROPS_PER_WINDOW) {
            capped = true
            unregister()
            log("car Bluetooth calls keeps coming back (${dropTimes.size} drops in a minute); " +
                "DiPlay stops dropping it for this session")
        }
    }

    private fun scheduleDrop() {
        main.removeCallbacks(drop)
        main.postDelayed(drop, DEBOUNCE_MILLIS)
    }

    /**
     * Re-checks every [CALL_POLL_MILLIS] while postponed: audio-mode changes do not send HFP
     * broadcasts. Removing any prior callback guarantees at most one re-check loop.
     */
    private fun scheduleCallPoll() {
        main.removeCallbacks(callPoll)
        if (owner != null && deferredByCall && !unavailable && !capped) {
            main.postDelayed(callPoll, CALL_POLL_MILLIS)
        }
    }

    private fun dropNow() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPromptDrop < DEBOUNCE_MILLIS) return scheduleDrop()
        lastPromptDrop = now
        main.removeCallbacks(drop)
        main.post(promptDrop)
    }

    private fun register(appContext: Context) {
        val stateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                when (intent.action) {
                    ACTION_STATE -> {
                        val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                        if (owner != null && CarCallLinkGuard.linkUp(state, device?.address, address)) {
                            if (callsOnly) {
                                // The iPhone may connect again by itself and move the call to the car.
                                if (taken && state == BluetoothProfile.STATE_CONNECTED) {
                                    withProxy { if (owner != null && taken && !capped) takeCall(it) }
                                }
                            } else if (state == BluetoothProfile.STATE_CONNECTED) dropNow() else scheduleDrop()
                        }
                    }
                    ACTION_CALL_CHANGED, ACTION_AUDIO_STATE_CHANGED -> {
                        if (callsOnly) {
                            if (intent.action == ACTION_CALL_CHANGED) {
                                @Suppress("DEPRECATION")
                                val call = runCatching { intent.getParcelableExtra<android.os.Parcelable>(EXTRA_CALL) }.getOrNull()
                                withProxy { onCarCalls(call, it) }
                            }
                        } else if (owner != null && deferredByCall &&
                            (device == null || device.address.equals(address, ignoreCase = true))) {
                            scheduleDrop()
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_STATE)
            addAction(ACTION_CALL_CHANGED)
            addAction(ACTION_AUDIO_STATE_CHANGED)
        }
        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(stateReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(stateReceiver, filter)
            }
        }.isSuccess
        if (registered) receiver = stateReceiver
        else if (callsOnly) log("car Bluetooth calls: can't watch for calls; they may ring in the car too")
        else log("car Bluetooth calls: can't watch the link; it is dropped once per session start only")
    }

    private fun unregister() {
        main.removeCallbacks(drop)
        main.removeCallbacks(promptDrop)
        main.removeCallbacks(callPoll)
        receiver?.let { registered -> runCatching { app?.unregisterReceiver(registered) } }
        receiver = null
    }

    /** Clears in-memory state and queued callbacks for unit tests; SharedPreferences stay intact. */
    internal fun resetForTest() {
        main.removeCallbacks(drop)
        main.removeCallbacks(promptDrop)
        main.removeCallbacks(callPoll)
        main.removeCallbacks(restoreLater)
        main.removeCallbacks(proxyTimeout)
        receiver?.let { registered -> runCatching { app?.unregisterReceiver(registered) } }
        receiver = null
        forgetTakenCall()
        callsOnly = false
        owner = null
        address = null
        log = {}
        proxy = null
        proxyRequested = false
        waiting.clear()
        unavailable = false
        app = null
        restoreLog = {}
        restorePending = false
        dropMissedProxy = false
        deferredByCall = false
        capped = false
        lastPromptDrop = -DEBOUNCE_MILLIS
        dropTimes.clear()
        callPollRuns = 0
    }

    private fun withProxy(block: (BluetoothProfile?) -> Unit) {
        proxy?.let { return block(it) }
        val appContext = app ?: return block(null)
        waiting += block
        main.removeCallbacks(proxyTimeout)
        main.postDelayed(proxyTimeout, PROXY_TIMEOUT_MILLIS)
        if (proxyRequested) return
        proxyRequested = true
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, connectedProxy: BluetoothProfile) {
                main.post {
                    main.removeCallbacks(proxyTimeout)
                    val held = proxy
                    if (held != null && held !== connectedProxy) {
                        runCatching { adapter?.closeProfileProxy(PROFILE_HEADSET_CLIENT, connectedProxy) }
                        return@post
                    }
                    proxy = connectedProxy
                    flush(connectedProxy)
                    if (owner != null && dropMissedProxy) scheduleDrop()
                    closeProxyIfIdle()
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                main.post {
                    proxy = null
                    proxyRequested = false
                }
            }
        }
        val asked = adapter != null && try {
            adapter.getProfileProxy(appContext, listener, PROFILE_HEADSET_CLIENT)
        } catch (error: Exception) {
            Log.w(TAG, "car Bluetooth calls profile not reachable", error)
            false
        }
        if (!asked) {
            main.removeCallbacks(proxyTimeout)
            proxyRequested = false
            flush(null)
        }
    }

    private fun flush(open: BluetoothProfile?) {
        val blocks = waiting.toList()
        waiting.clear()
        blocks.forEach { it(open) }
    }

    private fun closeProxyIfIdle() {
        if (owner != null || waiting.isNotEmpty()) return
        val open = proxy ?: return
        runCatching { BluetoothAdapter.getDefaultAdapter()?.closeProfileProxy(PROFILE_HEADSET_CLIENT, open) }
        proxy = null
        proxyRequested = false
    }

    private fun journal(appContext: Context): CarCallLinkJournal {
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return object : CarCallLinkJournal {
            override fun dropped(): String? = prefs.getString(KEY_DROPPED, null)
            override fun write(address: String?): Boolean = prefs.edit().putString(KEY_DROPPED, address).commit()
            override fun held(): HeldPriority? {
                val address = prefs.getString(KEY_HELD_ADDRESS, null) ?: return null
                if (!prefs.contains(KEY_HELD_PRIORITY)) return null
                return HeldPriority(address, prefs.getInt(KEY_HELD_PRIORITY, 0))
            }
            override fun writeHeld(held: HeldPriority?): Boolean = prefs.edit().apply {
                if (held == null) remove(KEY_HELD_ADDRESS).remove(KEY_HELD_PRIORITY)
                else putString(KEY_HELD_ADDRESS, held.address).putInt(KEY_HELD_PRIORITY, held.priority)
            }.commit()
        }
    }

    /** The hidden HeadsetClient calls, by reflection, plus active-call detection. */
    private class ProxyLink(
        private val appContext: Context,
        private val proxy: BluetoothProfile?,
    ) : CarCallLink {
        var missingDisconnect = false
            private set

        private val adapter get() = BluetoothAdapter.getDefaultAdapter()

        override fun connected(): List<String>? {
            val open = proxy ?: return null
            return runCatching { open.connectedDevices.orEmpty().map { it.address } }.getOrNull()
        }

        override fun disconnect(address: String): Boolean? = call("disconnect", address)
        override fun connect(address: String): Boolean? = call("connect", address)

        override fun priority(address: String): Int? {
            val open = proxy ?: return null
            return try {
                val device = adapter?.getRemoteDevice(address) ?: return null
                clientMethod(open, "getPriority", BluetoothDevice::class.java).invoke(open, device) as? Int
            } catch (error: Exception) {
                Log.w(TAG, "car Bluetooth calls: getPriority() unavailable", error)
                null
            }
        }

        override fun setPriority(address: String, priority: Int): Boolean? {
            val open = proxy ?: return false
            return try {
                val device = adapter?.getRemoteDevice(address) ?: return false
                clientMethod(open, "setPriority", BluetoothDevice::class.java, Int::class.javaPrimitiveType!!)
                    .invoke(open, device, priority) as? Boolean ?: false
            } catch (error: NoSuchMethodException) {
                Log.w(TAG, "car Bluetooth calls: no setPriority() here", error)
                null
            } catch (error: Exception) {
                Log.w(TAG, "car Bluetooth calls: setPriority() refused", error)
                false
            }
        }

        override fun bonded(address: String): Boolean? = runCatching {
            adapter?.takeIf { it.isEnabled }?.bondedDevices?.any { it.address.equals(address, ignoreCase = true) }
        }.getOrNull()

        fun carPlayCallActive(): Boolean =
            BydNavigationOutputs.carPlayCall() != null || PhoneAudioRoute.ownCarPlayCallActive()

        /** The car's calls with this device, or null when one of them can't be read. */
        fun calls(address: String): List<CarCall>? {
            val open = proxy ?: return null
            val device = runCatching { adapter?.getRemoteDevice(address) }.getOrNull() ?: return null
            val calls = runCatching {
                clientMethod(open, "getCurrentCalls", BluetoothDevice::class.java).invoke(open, device) as? Collection<*>
            }.getOrNull() ?: return null
            return calls.map { read(it ?: return null) ?: return null }
        }

        fun read(call: Any): CarCall? = runCatching {
            CarCall(
                id = clientMethod(call, "getId").invoke(call) as Int,
                state = clientMethod(call, "getState").invoke(call) as Int,
                outgoing = clientMethod(call, "isOutgoing").invoke(call) as Boolean,
            )
        }.onFailure { Log.w(TAG, "car Bluetooth calls: a call can't be read", it) }.getOrNull()

        override fun callActive(address: String): Boolean {
            if (carPlayCallActive()) return true
            val audioMode = runCatching {
                (appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode
            }.getOrNull()
            if (audioMode != null && audioMode != AudioManager.MODE_NORMAL) return true
            val open = proxy ?: return false
            val device = runCatching { adapter?.getRemoteDevice(address) }.getOrNull() ?: return false
            val calls = runCatching {
                clientMethod(open, "getCurrentCalls", BluetoothDevice::class.java).invoke(open, device) as? Collection<*>
            }.getOrNull()
            if (!calls.isNullOrEmpty()) return true
            val audioState = runCatching {
                clientMethod(open, "getAudioState", BluetoothDevice::class.java).invoke(open, device) as? Int
            }.getOrNull()
            return audioState != null && audioState != STATE_AUDIO_DISCONNECTED
        }

        private fun call(name: String, address: String): Boolean? {
            val open = proxy ?: return false
            return try {
                val device = adapter?.getRemoteDevice(address) ?: return false
                clientMethod(open, name, BluetoothDevice::class.java).invoke(open, device) as? Boolean ?: false
            } catch (error: NoSuchMethodException) {
                if (name == "disconnect") missingDisconnect = true
                Log.w(TAG, "car Bluetooth calls: no $name() here", error)
                null
            } catch (error: Exception) {
                Log.w(TAG, "car Bluetooth calls: $name() refused", error)
                false
            }
        }

        private fun clientMethod(open: Any, name: String, vararg types: Class<*>): Method = try {
            open.javaClass.getMethod(name, *types)
        } catch (missing: NoSuchMethodException) {
            if (!HiddenApiExemptions.add(HIDDEN_API_EXEMPTIONS)) throw missing
            open.javaClass.getMethod(name, *types)
        }
    }
}
