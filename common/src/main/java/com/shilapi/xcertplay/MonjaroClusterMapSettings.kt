package com.shilapi.xcertplay

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.shilapi.xcertplay.network.MonjaroHeadUnit

/**
 * Persistence and defaults for Geely Monjaro KX11 (ECARX) driver-screen and HUD map settings.
 *
 * Stored in the existing `xcertplay_airplay` preferences file with the same keys used by G3.2.
 * Auto-enabling the cluster map after overlay permission is granted is gated on
 * [MonjaroHeadUnit.detected] and runs at most once so any later driver choice wins.
 */
internal object MonjaroClusterMapSettings {
    private const val TAG = "DiPlay-MonjaroMap"
    private const val PREFS = "xcertplay_airplay"
    private const val DIPLAY_PREFS = "diplay"

    private const val KEY_HIDE_CARDS = "cluster_hide_cards"
    private const val KEY_MAP_TARGET = "cluster_map_target"
    private const val KEY_HUD_PREFIX = "hud_map_"
    private const val KEY_CLUSTER_AUTO = "cluster_map_auto_enabled"

    const val TARGET_DRIVER = 0
    const val TARGET_HUD = 1

    const val KEY_W = "w"
    const val KEY_H = "h"
    const val KEY_X = "x"
    const val KEY_Y = "y"
    const val KEY_ZOOM = "zoom"
    const val KEY_PAN_X = "pan_x"
    const val KEY_PAN_Y = "pan_y"
    const val KEY_SOFT = "soft"
    const val KEY_FIT = "fit"

    const val DEFAULT_W = 290
    const val DEFAULT_H = 190
    const val DEFAULT_X = 0
    const val DEFAULT_Y = 0
    const val DEFAULT_ZOOM = 250
    const val DEFAULT_PAN_X = 0
    const val DEFAULT_PAN_Y = 25
    const val DEFAULT_SOFT = 10
    const val DEFAULT_FIT = 0

    const val MIN_W = 100
    const val MAX_W = 728
    const val MIN_H = 40
    const val MAX_H = 190
    const val MIN_ZOOM = 100
    const val MAX_ZOOM = 400
    const val STEP_ZOOM = 5
    const val MIN_PAN = -50
    const val MAX_PAN = 50
    const val MIN_SOFT = 0
    const val MAX_SOFT = 100

    const val FIT_FILL = 0
    const val FIT_CONTAIN = 1

    fun loadHideCards(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_HIDE_CARDS, true)

    fun saveHideCards(context: Context, hide: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_HIDE_CARDS, hide)
            .apply()
    }

    fun loadMapTarget(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_MAP_TARGET, TARGET_DRIVER)
            .coerceIn(TARGET_DRIVER, TARGET_HUD)

    fun saveMapTarget(context: Context, target: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_MAP_TARGET, target.coerceIn(TARGET_DRIVER, TARGET_HUD))
            .apply()
    }

    fun loadHudValue(context: Context, key: String, default: Int): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_HUD_PREFIX + key, default)

    fun saveHudValue(context: Context, key: String, value: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_HUD_PREFIX + key, value)
            .apply()
    }

    fun resetHudValues(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_HUD_PREFIX + KEY_W, DEFAULT_W)
            .putInt(KEY_HUD_PREFIX + KEY_H, DEFAULT_H)
            .putInt(KEY_HUD_PREFIX + KEY_X, DEFAULT_X)
            .putInt(KEY_HUD_PREFIX + KEY_Y, DEFAULT_Y)
            .putInt(KEY_HUD_PREFIX + KEY_ZOOM, DEFAULT_ZOOM)
            .putInt(KEY_HUD_PREFIX + KEY_PAN_X, DEFAULT_PAN_X)
            .putInt(KEY_HUD_PREFIX + KEY_PAN_Y, DEFAULT_PAN_Y)
            .putInt(KEY_HUD_PREFIX + KEY_SOFT, DEFAULT_SOFT)
            .putInt(KEY_HUD_PREFIX + KEY_FIT, DEFAULT_FIT)
            .apply()
    }

    /** Pure decision for one-time auto-enabling the cluster map after overlay permission exists. */
    internal fun shouldEnableClusterMapOnce(
        monjaro: Boolean,
        canDrawOverlays: Boolean,
        alreadyApplied: Boolean,
        currentlyEnabled: Boolean,
    ): Boolean = monjaro && canDrawOverlays && !alreadyApplied && !currentlyEnabled

    /**
     * Switches the cluster map on once by default on Geely Monjaro after overlay permission exists.
     * Any later choice by the driver wins.
     */
    fun enableClusterMapOnce(context: Context): Boolean {
        if (!MonjaroHeadUnit.detected || !Settings.canDrawOverlays(context)) return false
        val prefs = context.getSharedPreferences(DIPLAY_PREFS, Context.MODE_PRIVATE)
        val alreadyApplied = prefs.getBoolean(KEY_CLUSTER_AUTO, false)
        if (alreadyApplied) return false
        prefs.edit().putBoolean(KEY_CLUSTER_AUTO, true).apply()
        if (!shouldEnableClusterMapOnce(
                monjaro = true,
                canDrawOverlays = true,
                alreadyApplied = false,
                currentlyEnabled = AirPlayPersistence.loadClusterMapEnabled(context),
            )
        ) {
            return false
        }
        AirPlayPersistence.saveClusterMapEnabled(context, true)
        Log.i(TAG, "driver-screen map switched on once after overlay permission")
        return true
    }

    /** Records an explicit driver toggle so one-time auto-enable never overrides it later. */
    fun markUserClusterMapChoice(context: Context) {
        if (!MonjaroHeadUnit.detected) return
        context.getSharedPreferences(DIPLAY_PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_CLUSTER_AUTO, true)
            .apply()
    }
}
