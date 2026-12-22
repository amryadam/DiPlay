package com.shilapi.xcertplay

import android.content.Context
import android.util.Log
import com.shilapi.xcertplay.network.CarHotspotConfigRead
import com.shilapi.xcertplay.network.CarHotspotSavedCredentials
import com.shilapi.xcertplay.network.CarHotspotSettings
import com.shilapi.xcertplay.network.MonjaroHeadUnit
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.ManualHotspotValidation
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode

/**
 * Keeps DiPlay's saved car hotspot details aligned with the Monjaro's own hotspot configuration.
 * Runs off the main thread when DiPlay or CarPlay opens in wireless manual-hotspot mode with no
 * active session, filling in first-run missing details as well as updating changed ones, and never
 * overwriting with an invalid result or logging the Wi-Fi passphrase.
 */
internal object CarHotspotSync {
    private const val TAG = "DiPlay-Hotspot"

    internal fun valid(saved: CarHotspotSavedCredentials?): Boolean {
        if (saved == null) return false
        if (ManualHotspotValidation.error(saved.ssid, saved.passphrase) != null) return false
        return (saved.security == ManualHotspotSecurity.OPEN) == saved.passphrase.isEmpty()
    }

    fun differs(
        saved: CarHotspotSavedCredentials?,
        ssid: String,
        passphrase: String,
        security: ManualHotspotSecurity,
    ): Boolean {
        if (!valid(saved)) return false
        val candidate = saved!!
        return candidate.ssid != ssid || candidate.passphrase != passphrase || candidate.security != security
    }

    fun eligible(context: Context, hasSession: Boolean): Boolean = eligible(
        monjaro = MonjaroHeadUnit.detected,
        hasSession = hasSession,
        readSupported = CarHotspotConfigRead.readSupported(),
        wirelessEnabled = AirPlayPersistence.loadWirelessEnabled(context),
        hotspotMode = AirPlayPersistence.loadWirelessHotspotMode(context),
        configWrite = CarHotspotSettings.configWrite(context),
    )

    internal fun eligible(
        monjaro: Boolean,
        hasSession: Boolean,
        readSupported: Boolean,
        wirelessEnabled: Boolean,
        hotspotMode: WirelessHotspotMode,
        configWrite: Boolean,
    ): Boolean = monjaro &&
        !hasSession &&
        readSupported &&
        wirelessEnabled &&
        hotspotMode == WirelessHotspotMode.MANUAL &&
        !configWrite

    /** Blocking read and conditional persistence update; run off the main thread. */
    fun sync(context: Context, hasSession: Boolean): Boolean {
        val app = context.applicationContext
        if (!eligible(app, hasSession)) return false
        return syncWith(app) {
            CarHotspotConfigRead.read(app, mayAsk = false, log = { Log.i(TAG, "sync: $it") })
        }
    }

    internal fun syncWith(context: Context, read: () -> CarHotspotConfigRead.Outcome): Boolean {
        val app = context.applicationContext
        val outcome = read()
        val credentials = outcome.credentials
        if (credentials == null) {
            Log.i(TAG, "sync: nothing read from the car (${outcome.reason}); the saved details stay")
            return false
        }
        val currentSsid = AirPlayPersistence.loadManualHotspotSsid(app)
        val currentPassphrase = AirPlayPersistence.loadManualHotspotPassphrase(app)
        val currentSecurity = AirPlayPersistence.loadManualHotspotSecurity(app)
        if (!differs(credentials, currentSsid, currentPassphrase, currentSecurity)) return false
        val changed = listOfNotNull(
            "network".takeIf { currentSsid != credentials.ssid },
            "key".takeIf { currentPassphrase != credentials.passphrase },
            "security".takeIf { currentSecurity != credentials.security },
        ).joinToString(", ")
        AirPlayPersistence.saveManualHotspotSsid(app, credentials.ssid)
        AirPlayPersistence.saveManualHotspotPassphrase(app, credentials.passphrase)
        AirPlayPersistence.saveManualHotspotSecurity(app, credentials.security)
        Log.i(TAG, "sync: updated saved car hotspot details ($changed)")
        return true
    }

    fun syncInBackground(context: Context, hasSession: () -> Boolean, onUpdated: () -> Unit) {
        val app = context.applicationContext
        if (!eligible(app, hasSession())) return
        Thread({
            if (runCatching { sync(app, hasSession()) }.getOrDefault(false)) {
                onUpdated()
            }
        }, "diplay-hotspot-sync").start()
    }
}
