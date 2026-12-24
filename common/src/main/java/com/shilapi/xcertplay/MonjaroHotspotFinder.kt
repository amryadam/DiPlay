package com.shilapi.xcertplay

import android.content.Context
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.shilapi.xcertplay.glance.CarPlayGlance
import com.shilapi.xcertplay.network.MonjaroHeadUnit
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode

/**
 * Looks for the iPhone's Personal Hotspot after CarPlay connects, so the car's own apps get internet. The iPhone
 * shows its hotspot's name only for a short while, and Android soon searches just every 160 seconds.
 */
internal object MonjaroHotspotFinder {
    private const val TAG = "DiPlay-HotspotFinder"

    /** Android allows an app four searches in two minutes; closer ones also disturb wireless CarPlay. */
    const val FIRST_MS = 5_000L
    const val INTERVAL_MS = 30_000L
    const val SEARCHES = 20

    internal var joined: (Context) -> Boolean = { context ->
        @Suppress("DEPRECATION")
        wifi(context)?.connectionInfo?.supplicantState == SupplicantState.COMPLETED
    }
    @Suppress("DEPRECATION")
    internal var search: (Context) -> Boolean = { context -> wifi(context)?.startScan() == true }

    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var done = 0
    private val next = Runnable { step() }
    private val connectionListener: (Boolean) -> Unit = { on -> main.post { if (on) begin() else end() } }

    fun attach(context: Context) {
        if (!MonjaroHeadUnit.detected || app != null) return
        app = context.applicationContext ?: context
        CarPlayGlance.addConnectionListener(connectionListener)
        if (CarPlayGlance.snapshot().connected) main.post { begin() }
    }

    fun release() {
        CarPlayGlance.removeConnectionListener(connectionListener)
        end()
        app = null
    }

    private fun begin() {
        end()
        main.postDelayed(next, FIRST_MS)
    }

    private fun end() {
        main.removeCallbacks(next)
        done = 0
    }

    private fun step() {
        val context = app ?: return
        // The driver asked for no searching while CarPlay runs.
        if (AirPlayPersistence.loadWifiDirectScanPause(context, WirelessHotspotMode.MANUAL)) return
        if (runCatching { joined(context) }.getOrDefault(false)) {
            Log.i(TAG, "joined Wi-Fi after $done searches")
            return
        }
        if (done >= SEARCHES) {
            Log.i(TAG, "no saved Wi-Fi found after $done searches; Android goes on looking")
            return
        }
        done += 1
        val started = runCatching { search(context) }.getOrDefault(false)
        Log.i(TAG, "search $done of $SEARCHES started=$started")
        main.postDelayed(next, INTERVAL_MS)
    }

    private fun wifi(context: Context): WifiManager? =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
}
