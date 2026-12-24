package com.shilapi.xcertplay.network

import android.content.SharedPreferences

/**
 * The driver's "pause the car's Wi-Fi search" setting, one stored value for Wi-Fi Direct and the car hotspot.
 *
 * On by default, except beside the car hotspot on the Geely Monjaro KX11: there the car's own Wi-Fi client is
 * often its internet connection (the phone's hotspot), and the pause would keep it from joining. A stored
 * choice always wins.
 */
object WifiScanPauseSetting {
    const val KEY = "wifi_direct_scan_pause"

    fun enabled(
        prefs: SharedPreferences,
        carHotspot: Boolean,
        monjaro: Boolean = MonjaroHeadUnit.detected,
    ): Boolean = prefs.getBoolean(KEY, enabledByDefault(carHotspot, monjaro))

    internal fun enabledByDefault(carHotspot: Boolean, monjaro: Boolean): Boolean = !(monjaro && carHotspot)
}
