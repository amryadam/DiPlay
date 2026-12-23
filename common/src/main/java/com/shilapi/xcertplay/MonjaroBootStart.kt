package com.shilapi.xcertplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import com.shilapi.xcertplay.hud.CarCallLinkDrop
import com.shilapi.xcertplay.hud.CarMusicLinkDrop
import com.shilapi.xcertplay.network.MonjaroHeadUnit
import com.shilapi.xcertplay.telecom.PhoneAudioRoute
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Boot-time auto-start helpers for the Geely Monjaro KX11.
 *
 * Ported from pull request #1443 by ghanta1996.
 *
 * The KX11 firmware never delivers `BOOT_COMPLETED` to third-party apps ("will not send to third part
 * app"). On that head unit, DiPlay also listens for `LOCKED_BOOT_COMPLETED` (waiting for user unlock
 * before touching credential-protected storage) and triggers from [WheelKeyService.onServiceConnected]
 * within [ACCESSIBILITY_BOOT_MILLIS] of boot. Whichever path arrives first opens DiPlay at most once
 * per boot when the driver enabled "Start with the car". On every other head unit, both extra paths
 * are ignored so upstream behaviour stays unchanged.
 */
internal object MonjaroBootStart {
    private const val TAG = "xcertplay-boot"
    private const val PREFS = "diplay_boot_start"
    private const val KEY_LAUNCHED_BOOT_COUNT = "launched_boot_count"
    private const val KEY_LAUNCHED_PROCESS = "launched_process"

    /** The accessibility service counts as "just booted" within 3 minutes of the head unit starting. */
    internal const val ACCESSIBILITY_BOOT_MILLIS = 3 * 60_000L

    /**
     * How long the boot broadcast waits for the unlock. The car's boot continues behind it, and Android reports
     * an app that keeps a broadcast for 10 s; the unlock receiver goes on waiting without it.
     */
    internal const val BROADCAST_HOLD_MILLIS = 5_000L

    internal var processToken: String = UUID.randomUUID().toString()

    /** Resets in-process and stored launch markers for tests. */
    @Synchronized
    internal fun resetForTest(context: Context? = null) {
        processToken = UUID.randomUUID().toString()
        context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.clear()?.commit()
    }

    /** Pure decision: whether the wheel-key accessibility bind counts as a Monjaro boot trigger. */
    internal fun shouldTriggerFromAccessibility(monjaro: Boolean, elapsedRealtimeMs: Long): Boolean =
        monjaro && elapsedRealtimeMs in 0L until ACCESSIBILITY_BOOT_MILLIS

    /** Pure decision: whether a boot launch already succeeded during the current boot. */
    internal fun alreadyLaunchedThisBoot(
        currentBootCount: Int,
        savedBootCount: Int,
        currentProcessToken: String,
        savedProcessToken: String?,
    ): Boolean = if (currentBootCount >= 0) {
        savedBootCount == currentBootCount
    } else {
        savedProcessToken != null && savedProcessToken == currentProcessToken
    }

    /** Handles `LOCKED_BOOT_COMPLETED`: ignored off the Monjaro, waits for unlock before touching CE storage. */
    fun onLockedBootCompleted(
        receiver: BroadcastReceiver,
        context: Context,
        monjaro: Boolean = MonjaroHeadUnit.detected,
    ) {
        if (!monjaro) return
        if (isUserUnlocked(context)) {
            launchAfterBoot(context, monjaro = true)
            return
        }
        // Credential-protected storage is unavailable until ACTION_USER_UNLOCKED; never read prefs yet.
        val app = context.applicationContext ?: context
        val pending = receiver.goAsync()
        val released = AtomicBoolean(false)
        val main = Handler(Looper.getMainLooper())
        val finishBroadcast = Runnable { if (released.compareAndSet(false, true)) pending?.finish() }
        fun finishNow() {
            main.removeCallbacks(finishBroadcast)
            finishBroadcast.run()
        }
        val handled = AtomicBoolean(false)
        val unlockReceiver = object : BroadcastReceiver() {
            override fun onReceive(unlocked: Context, unlock: Intent) {
                if (!handled.compareAndSet(false, true)) return
                runCatching { app.unregisterReceiver(this) }
                try {
                    launchAfterBoot(app, monjaro = true)
                } finally {
                    finishNow()
                }
            }
        }
        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_UNLOCKED), Context.RECEIVER_EXPORTED)
            } else {
                app.registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_UNLOCKED))
            }
        }.isSuccess
        if (!registered) {
            finishNow()
            return
        }
        main.postDelayed(finishBroadcast, BROADCAST_HOLD_MILLIS)
        // Close the race where the user unlocked between the check above and registerReceiver().
        if (isUserUnlocked(app) && handled.compareAndSet(false, true)) {
            runCatching { app.unregisterReceiver(unlockReceiver) }
            try {
                launchAfterBoot(app, monjaro = true)
            } finally {
                finishNow()
            }
        }
    }

    /**
     * Called from [WheelKeyService.onServiceConnected]: Android binds an enabled accessibility service
     * on every boot regardless of vendor `BOOT_COMPLETED` filters. Only active on the Monjaro KX11
     * within [ACCESSIBILITY_BOOT_MILLIS] of boot, and never touches credential-protected storage while locked.
     */
    fun onWheelKeyServiceConnected(
        context: Context,
        monjaro: Boolean = MonjaroHeadUnit.detected,
        elapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
    ) {
        if (!shouldTriggerFromAccessibility(monjaro, elapsedRealtimeMs)) return
        if (!isUserUnlocked(context)) return
        launchAfterBoot(context, monjaro = true)
    }

    /**
     * Runs the boot startup check and launches [DiPlayActivity] if "Start with the car" is enabled.
     * Opens DiPlay at most once per boot across `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, and
     * [WheelKeyService.onServiceConnected]. A disabled setting or refused launch leaves a later path
     * free to try.
     */
    @Synchronized
    fun launchAfterBoot(
        context: Context,
        monjaro: Boolean = MonjaroHeadUnit.detected,
        bootCountProvider: (Context) -> Int = ::readBootCount,
    ) {
        // Other head units have one path, BOOT_COMPLETED after the unlock, and keep upstream's behaviour.
        val bootCount = if (monjaro) bootCountProvider(context) else -1
        if (monjaro && (!isUserUnlocked(context) || hasLaunchedThisBoot(context, bootCount))) return
        // Starts the watcher for other apps' calls when that setting is on, even without opening DiPlay.
        PhoneAudioRoute.attach(context)
        // If the previous drive ended by power-off mid-session, give the car's Bluetooth phone and
        // music links back even when "Start with the car" is off.
        if (monjaro) {
            CarCallLinkDrop.restoreIfNeeded(context)
            CarMusicLinkDrop.restoreIfNeeded(context)
        }
        val launchEnabled = AirPlayPersistence.loadAutoStartOnBoot(context)
        StartupDiagnosticSnapshot.received(context, launchEnabled)
        if (!launchEnabled) return

        // Shaped like the launcher icon's intent: a USB authenticator or iPhone plugged in can open CarPlay
        // before this broadcast, and DiPlayActivity then returns to that session instead of showing Home over it.
        val launch = Intent(context, DiPlayActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
        WheelKeyServiceReset.bootLaunch()
        try {
            context.startActivity(launch)
            if (monjaro) markLaunchedThisBoot(context, bootCount)
            StartupDiagnosticSnapshot.launchResult(context)
        } catch (error: RuntimeException) {
            StartupDiagnosticSnapshot.launchResult(context, error)
            Log.w(TAG, "Boot auto-start could not launch DiPlayActivity", error)
        }
    }

    internal fun isUserUnlocked(context: Context): Boolean =
        runCatching { context.getSystemService(UserManager::class.java)?.isUserUnlocked == true }
            .getOrDefault(false)

    private fun readBootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }
            .getOrDefault(-1)

    private fun hasLaunchedThisBoot(context: Context, bootCount: Int): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return alreadyLaunchedThisBoot(
            currentBootCount = bootCount,
            savedBootCount = prefs.getInt(KEY_LAUNCHED_BOOT_COUNT, -1),
            currentProcessToken = processToken,
            savedProcessToken = prefs.getString(KEY_LAUNCHED_PROCESS, null),
        )
    }

    private fun markLaunchedThisBoot(context: Context, bootCount: Int) {
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAUNCHED_PROCESS, processToken)
        if (bootCount >= 0) editor.putInt(KEY_LAUNCHED_BOOT_COUNT, bootCount)
        editor.commit()
    }
}
