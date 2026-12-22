package com.shilapi.xcertplay

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.view.View
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.network.MonjaroHeadUnit
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Actions assignable to multi-finger CarPlay screen gestures on the Geely Monjaro.
 *
 * Adapted from harms-danil/DiPlay-Monjaro, GPL-3.0.
 */
enum class GestureAction(val value: Int, val key: String, val labelRes: Int) {
    DISABLED(0, "off", R.string.settings_monjaro_gesture_action_off),
    QUICK_SETTINGS(1, "quick_settings", R.string.settings_monjaro_gesture_action_quick),
    GENERAL_SETTINGS(2, "general_settings", R.string.settings_monjaro_gesture_action_general),
    MAP_WINDOW(3, "map_window", R.string.settings_monjaro_gesture_action_map),
    DIM_SCREEN(4, "dim_screen", R.string.settings_monjaro_gesture_action_dim),
    SYSTEM_BARS(5, "system_bars", R.string.settings_monjaro_gesture_action_bars),
    FULLSCREEN(6, "fullscreen", R.string.full_screen),
    RECONNECT(7, "reconnect", R.string.settings_monjaro_gesture_action_reconnect),
    DAY_NIGHT(8, "day_night", R.string.settings_monjaro_gesture_action_day_night),
    SIRI(9, "siri", R.string.settings_monjaro_gesture_action_siri),
    PLAY_PAUSE(10, "play_pause", R.string.settings_monjaro_gesture_action_play_pause),
    MUTE(11, "mute", R.string.settings_monjaro_gesture_action_mute),
    EXIT(12, "exit", R.string.exit_application),
    CAR_HOME(13, "car_home", R.string.settings_monjaro_gesture_action_car_home);

    companion object {
        fun fromInt(value: Int): GestureAction? = entries.firstOrNull { it.value == value }

        fun fromKey(key: String?): GestureAction? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Configurable multi-finger gesture slots on the CarPlay projection surface.
 *
 * Adapted from harms-danil/DiPlay-Monjaro, GPL-3.0.
 */
enum class GestureSlot(val key: String, val defaultAction: GestureAction, val titleRes: Int) {
    SWIPE_DOWN("down", GestureAction.QUICK_SETTINGS, R.string.settings_monjaro_gesture_slot_down),
    SWIPE_UP("up", GestureAction.SYSTEM_BARS, R.string.settings_monjaro_gesture_slot_up),
    EDGE_LEFT("edge_left", GestureAction.DISABLED, R.string.settings_monjaro_gesture_slot_edge_left),
    EDGE_RIGHT("edge_right", GestureAction.DISABLED, R.string.settings_monjaro_gesture_slot_edge_right),
    LONG_PRESS("long_press", GestureAction.DISABLED, R.string.settings_monjaro_gesture_slot_long_press);

    companion object {
        fun fromKey(key: String?): GestureSlot? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Pure multi-finger gesture classification: vertical swipes, inward edge swipes, finger count
 * matching, and long-press movement slop.
 *
 * Adapted from harms-danil/DiPlay-Monjaro, GPL-3.0.
 */
object GestureSwipes {
    const val SWIPE_DISTANCE_DP = 72
    const val EDGE_ZONE_DP = 110
    const val DIRECTION_RATIO = 1.15f
    const val LONG_PRESS_MILLIS = 700L
    const val LONG_PRESS_SLOP_DP = 24

    /** True when gestures are enabled ([configuredFingers] > 0) and [pointerCount] matches. */
    fun matchesFingerCount(configuredFingers: Int, pointerCount: Int): Boolean =
        configuredFingers > 0 && pointerCount == configuredFingers

    /**
     * Classifies a multi-finger movement into a swipe slot, or returns `null` when it does not
     * meet the distance, direction dominance, or inward-edge criteria.
     */
    fun slotFor(
        startX: Float,
        deltaX: Float,
        deltaY: Float,
        width: Float,
        distancePx: Float,
        edgeZonePx: Float,
        directionRatio: Float = DIRECTION_RATIO,
        edgesEnabled: Boolean = true,
    ): GestureSlot? {
        if (distancePx <= 0f) return null
        val absX = abs(deltaX)
        val absY = abs(deltaY)
        if (absY >= distancePx && absY >= absX * directionRatio) {
            return if (deltaY > 0f) GestureSlot.SWIPE_DOWN else GestureSlot.SWIPE_UP
        }
        if (!edgesEnabled || width <= 0f || edgeZonePx <= 0f) return null
        if (absX < distancePx || absX < absY * directionRatio) return null
        if (startX <= edgeZonePx && deltaX > 0f) return GestureSlot.EDGE_LEFT
        if (startX >= width - edgeZonePx && deltaX < 0f) return GestureSlot.EDGE_RIGHT
        return null
    }

    /** Convenience wrapper taking start/current coordinates and display [density]. */
    fun swipe(
        startX: Float,
        startY: Float,
        x: Float,
        y: Float,
        width: Float,
        density: Float,
        edgesEnabled: Boolean = true,
    ): GestureSlot? {
        if (density <= 0f) return null
        return slotFor(
            startX = startX,
            deltaX = x - startX,
            deltaY = y - startY,
            width = width,
            distancePx = SWIPE_DISTANCE_DP * density,
            edgeZonePx = EDGE_ZONE_DP * density,
            directionRatio = DIRECTION_RATIO,
            edgesEnabled = edgesEnabled,
        )
    }

    /** True once the pointer centroid moved farther than [slopPx], cancelling a pending long press. */
    fun movedBeyondLongPressSlop(deltaX: Float, deltaY: Float, slopPx: Float): Boolean =
        hypot(deltaX.toDouble(), deltaY.toDouble()) > slopPx

    /** Convenience wrapper using coordinates and display [density]. */
    fun movedBeyondLongPressSlop(
        startX: Float,
        startY: Float,
        x: Float,
        y: Float,
        density: Float,
    ): Boolean = movedBeyondLongPressSlop(x - startX, y - startY, LONG_PRESS_SLOP_DP * density)
}

/**
 * Persistence, settings rows, and host action dispatch for Monjaro configurable gestures.
 *
 * Adapted from harms-danil/DiPlay-Monjaro, GPL-3.0.
 */
internal object MonjaroGestures {
    private const val PREFS = "diplay_monjaro_gestures"
    private const val KEY_PREFIX = "gesture_action_"

    /** 65% black dimming scrim (matches G3.2). */
    const val SCREEN_DIM_ALPHA = 165

    /** Order of choices shown in the Vehicle settings picker. */
    val menuActions: List<GestureAction> = listOf(
        GestureAction.DISABLED,
        GestureAction.QUICK_SETTINGS,
        GestureAction.GENERAL_SETTINGS,
        GestureAction.MAP_WINDOW,
        GestureAction.DIM_SCREEN,
        GestureAction.FULLSCREEN,
        GestureAction.RECONNECT,
        GestureAction.DAY_NIGHT,
        GestureAction.SIRI,
        GestureAction.PLAY_PAUSE,
        GestureAction.MUTE,
        GestureAction.CAR_HOME,
        GestureAction.EXIT,
        GestureAction.SYSTEM_BARS,
    )

    fun prefKey(slot: GestureSlot): String = KEY_PREFIX + slot.key

    fun loadAction(context: Context, slot: GestureSlot): GestureAction {
        val raw = runCatching {
            prefs(context).getInt(prefKey(slot), slot.defaultAction.value)
        }.getOrNull() ?: return slot.defaultAction
        return GestureAction.fromInt(raw) ?: slot.defaultAction
    }

    fun saveAction(context: Context, slot: GestureSlot, action: GestureAction) {
        prefs(context).edit().putInt(prefKey(slot), action.value).apply()
    }

    /**
     * Effective action for [slot]. Outside the Monjaro head unit, always returns the upstream
     * default ([GestureSlot.defaultAction]) regardless of any stored value.
     */
    fun effectiveAction(
        context: Context,
        slot: GestureSlot,
        monjaroDetected: Boolean = MonjaroHeadUnit.detected,
    ): GestureAction = if (monjaroDetected) loadAction(context, slot) else slot.defaultAction

    fun hasEdgeActions(
        context: Context,
        monjaroDetected: Boolean = MonjaroHeadUnit.detected,
    ): Boolean =
        effectiveAction(context, GestureSlot.EDGE_LEFT, monjaroDetected) != GestureAction.DISABLED ||
            effectiveAction(context, GestureSlot.EDGE_RIGHT, monjaroDetected) != GestureAction.DISABLED

    fun hasLongPressAction(
        context: Context,
        monjaroDetected: Boolean = MonjaroHeadUnit.detected,
    ): Boolean = effectiveAction(context, GestureSlot.LONG_PRESS, monjaroDetected) != GestureAction.DISABLED

    fun hasReachableAction(
        context: Context,
        fingerCount: Int,
        action: GestureAction,
        monjaroDetected: Boolean = MonjaroHeadUnit.detected,
    ): Boolean {
        if (fingerCount <= 0 || !monjaroDetected) return false
        return GestureSlot.entries.any { loadAction(context, it) == action }
    }

    fun hidesQuickSettingsHint(
        context: Context,
        monjaroDetected: Boolean = MonjaroHeadUnit.detected,
    ): Boolean =
        monjaroDetected && loadAction(context, GestureSlot.SWIPE_DOWN) != GestureAction.QUICK_SETTINGS

    fun createDimmerOverlay(context: Context): View = View(context).apply {
        setBackgroundColor(Color.argb(SCREEN_DIM_ALPHA, 0, 0, 0))
        visibility = View.GONE
        isClickable = false
        isFocusable = false
    }

    fun addSettingsControls(
        context: Context,
        addChoice: (title: String, options: List<String>, current: Int, onSave: (Int) -> Unit) -> Unit,
        addHint: (String) -> Unit,
    ) {
        val optionLabels = menuActions.map { context.getString(it.labelRes) }
        for (slot in GestureSlot.entries) {
            val current = menuActions.indexOf(loadAction(context, slot)).coerceAtLeast(0)
            addChoice(context.getString(slot.titleRes), optionLabels, current) { index ->
                saveAction(context, slot, menuActions[index])
            }
        }
        addHint(context.getString(R.string.settings_monjaro_gesture_actions_hint))
    }

    /** Executes [action] using callbacks provided by the CarPlay host screen. */
    fun execute(
        context: Context,
        action: GestureAction,
        onQuickSettings: () -> Unit,
        onGeneralSettings: () -> Unit,
        onToggleDim: () -> Unit,
        onSystemBars: () -> Unit,
        onToggleFullScreen: () -> Unit,
        onReconnect: () -> Unit,
        onToggleDayNight: () -> Unit,
        onSiri: () -> Boolean,
        onPlayPause: () -> Boolean,
        onConfirmExit: () -> Unit,
        releaseTouches: () -> Unit,
        log: (String) -> Unit,
    ) {
        log("Gesture action: $action")
        when (action) {
            GestureAction.DISABLED -> Unit
            GestureAction.QUICK_SETTINGS -> onQuickSettings()
            GestureAction.GENERAL_SETTINGS -> onGeneralSettings()
            GestureAction.MAP_WINDOW -> {
                if (!MonjaroClusterMap.toggleMap()) {
                    log("Gesture action: no map window on this head unit")
                }
            }
            GestureAction.DIM_SCREEN -> onToggleDim()
            GestureAction.SYSTEM_BARS -> onSystemBars()
            GestureAction.FULLSCREEN -> onToggleFullScreen()
            GestureAction.RECONNECT -> onReconnect()
            GestureAction.DAY_NIGHT -> onToggleDayNight()
            GestureAction.SIRI -> log("Gesture: Siri sent=${onSiri()}")
            GestureAction.PLAY_PAUSE -> log("Gesture: play/pause sent=${onPlayPause()}")
            GestureAction.MUTE -> {
                runCatching {
                    val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0)
                }.onFailure { log("Gesture: mute failed: ${it.message}") }
            }
            GestureAction.CAR_HOME -> {
                releaseTouches()
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_HOME)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.onFailure { log("Car home screen could not open: ${it.javaClass.simpleName}") }
            }
            GestureAction.EXIT -> onConfirmExit()
        }
    }

    fun showExitConfirmation(
        context: Context,
        appNight: Boolean,
        onConfirm: () -> Unit,
    ): AlertDialog = AlertDialog.Builder(
        context,
        if (appNight) R.style.Theme_Xcertplay_Dialog_Dark else R.style.Theme_Xcertplay_Dialog_Light,
    )
        .setMessage(R.string.exit_application)
        .setPositiveButton(R.string.exit_application) { _, _ -> onConfirm() }
        .setNegativeButton(android.R.string.cancel, null)
        .show()

    internal fun clearForTest(context: Context) {
        prefs(context).edit().clear().commit()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
