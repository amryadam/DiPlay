package com.shilapi.xcertplay

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class MonjaroGesturesTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val width = 1920f

    @After fun clear() = MonjaroGestures.clearForTest(app)

    @Test fun slotsKeepStableKeysAndUpstreamDefaults() {
        assertEquals(
            listOf("down", "up", "edge_left", "edge_right", "long_press"),
            GestureSlot.entries.map { it.key },
        )
        assertEquals(GestureAction.QUICK_SETTINGS, GestureSlot.SWIPE_DOWN.defaultAction)
        assertEquals(GestureAction.SYSTEM_BARS, GestureSlot.SWIPE_UP.defaultAction)
        assertEquals(GestureAction.DISABLED, GestureSlot.EDGE_LEFT.defaultAction)
        assertEquals(GestureAction.DISABLED, GestureSlot.EDGE_RIGHT.defaultAction)
        assertEquals(GestureAction.DISABLED, GestureSlot.LONG_PRESS.defaultAction)

        for (slot in GestureSlot.entries) {
            assertEquals(slot, GestureSlot.fromKey(slot.key))
        }
        assertNull(GestureSlot.fromKey(null))
        assertNull(GestureSlot.fromKey(""))
        assertNull(GestureSlot.fromKey("swipe_left"))
    }

    @Test fun actionsRoundTripByIntAndKeyAndRejectBadValues() {
        assertEquals(14, GestureAction.entries.size)
        assertEquals(GestureAction.entries.toSet(), MonjaroGestures.menuActions.toSet())
        assertEquals(GestureAction.entries.size, MonjaroGestures.menuActions.size)

        for (action in GestureAction.entries) {
            assertEquals(action, GestureAction.fromInt(action.value))
            assertEquals(action, GestureAction.fromKey(action.key))
        }
        assertNull(GestureAction.fromInt(-1))
        assertNull(GestureAction.fromInt(999))
        assertNull(GestureAction.fromKey(null))
        assertNull(GestureAction.fromKey(""))
        assertNull(GestureAction.fromKey("unknown_action"))
    }

    @Test fun persistenceSavesAndLoadsEverySlotAndFallsBackOnBadValues() {
        // Fresh preferences return each slot's default.
        for (slot in GestureSlot.entries) {
            assertEquals(slot.defaultAction, MonjaroGestures.loadAction(app, slot))
        }

        MonjaroGestures.saveAction(app, GestureSlot.SWIPE_DOWN, GestureAction.MAP_WINDOW)
        MonjaroGestures.saveAction(app, GestureSlot.EDGE_LEFT, GestureAction.DIM_SCREEN)
        MonjaroGestures.saveAction(app, GestureSlot.LONG_PRESS, GestureAction.SIRI)

        assertEquals(GestureAction.MAP_WINDOW, MonjaroGestures.loadAction(app, GestureSlot.SWIPE_DOWN))
        assertEquals(GestureAction.DIM_SCREEN, MonjaroGestures.loadAction(app, GestureSlot.EDGE_LEFT))
        assertEquals(GestureAction.SIRI, MonjaroGestures.loadAction(app, GestureSlot.LONG_PRESS))
        assertEquals(GestureAction.SYSTEM_BARS, MonjaroGestures.loadAction(app, GestureSlot.SWIPE_UP))

        // Corrupt stored values (out-of-range ints and wrong types) fall back to slot defaults.
        val prefs = app.getSharedPreferences("diplay_monjaro_gestures", Context.MODE_PRIVATE)
        prefs.edit()
            .putInt(MonjaroGestures.prefKey(GestureSlot.SWIPE_DOWN), 999)
            .putInt(MonjaroGestures.prefKey(GestureSlot.SWIPE_UP), -42)
            .putString(MonjaroGestures.prefKey(GestureSlot.EDGE_LEFT), "not_an_int")
            .putBoolean(MonjaroGestures.prefKey(GestureSlot.EDGE_RIGHT), true)
            .putLong(MonjaroGestures.prefKey(GestureSlot.LONG_PRESS), 123456789L)
            .commit()

        assertEquals(GestureAction.QUICK_SETTINGS, MonjaroGestures.loadAction(app, GestureSlot.SWIPE_DOWN))
        assertEquals(GestureAction.SYSTEM_BARS, MonjaroGestures.loadAction(app, GestureSlot.SWIPE_UP))
        assertEquals(GestureAction.DISABLED, MonjaroGestures.loadAction(app, GestureSlot.EDGE_LEFT))
        assertEquals(GestureAction.DISABLED, MonjaroGestures.loadAction(app, GestureSlot.EDGE_RIGHT))
        assertEquals(GestureAction.DISABLED, MonjaroGestures.loadAction(app, GestureSlot.LONG_PRESS))
    }

    @Test fun nonMonjaroHeadUnitsAlwaysUseUpstreamDefaults() {
        MonjaroGestures.saveAction(app, GestureSlot.SWIPE_DOWN, GestureAction.SIRI)
        MonjaroGestures.saveAction(app, GestureSlot.EDGE_LEFT, GestureAction.MAP_WINDOW)
        MonjaroGestures.saveAction(app, GestureSlot.LONG_PRESS, GestureAction.DIM_SCREEN)

        assertEquals(GestureAction.QUICK_SETTINGS, MonjaroGestures.effectiveAction(app, GestureSlot.SWIPE_DOWN, monjaroDetected = false))
        assertEquals(GestureAction.SYSTEM_BARS, MonjaroGestures.effectiveAction(app, GestureSlot.SWIPE_UP, monjaroDetected = false))
        assertEquals(GestureAction.DISABLED, MonjaroGestures.effectiveAction(app, GestureSlot.EDGE_LEFT, monjaroDetected = false))
        assertEquals(GestureAction.DISABLED, MonjaroGestures.effectiveAction(app, GestureSlot.LONG_PRESS, monjaroDetected = false))
        assertFalse(MonjaroGestures.hasEdgeActions(app, monjaroDetected = false))
        assertFalse(MonjaroGestures.hasLongPressAction(app, monjaroDetected = false))
        assertFalse(MonjaroGestures.hidesQuickSettingsHint(app, monjaroDetected = false))
        assertFalse(MonjaroGestures.hasReachableAction(app, fingerCount = 3, action = GestureAction.DIM_SCREEN, monjaroDetected = false))

        assertEquals(GestureAction.SIRI, MonjaroGestures.effectiveAction(app, GestureSlot.SWIPE_DOWN, monjaroDetected = true))
        assertTrue(MonjaroGestures.hasEdgeActions(app, monjaroDetected = true))
        assertTrue(MonjaroGestures.hasLongPressAction(app, monjaroDetected = true))
        assertTrue(MonjaroGestures.hidesQuickSettingsHint(app, monjaroDetected = true))
        assertTrue(MonjaroGestures.hasReachableAction(app, fingerCount = 3, action = GestureAction.DIM_SCREEN, monjaroDetected = true))
        assertFalse(MonjaroGestures.hasReachableAction(app, fingerCount = 0, action = GestureAction.DIM_SCREEN, monjaroDetected = true))
    }

    @Test fun verticalSwipesRequireDistanceAndDominantVerticalDirection() {
        assertEquals(GestureSlot.SWIPE_DOWN, GestureSwipes.swipe(900f, 100f, 900f, 172f, width, density = 1f))
        assertEquals(GestureSlot.SWIPE_UP, GestureSwipes.swipe(900f, 400f, 910f, 328f, width, density = 1f))
        assertNull(GestureSwipes.swipe(900f, 100f, 900f, 171f, width, density = 1f))

        // Density scales the 72 dp threshold.
        assertNull(GestureSwipes.swipe(900f, 100f, 900f, 172f, width, density = 2f))
        assertEquals(GestureSlot.SWIPE_DOWN, GestureSwipes.swipe(900f, 100f, 900f, 244f, width, density = 2f))

        // Nearly diagonal swipe (|dy| < |dx| * 1.15) does not match.
        assertNull(GestureSwipes.swipe(900f, 100f, 975f, 180f, width, density = 1f))
    }

    @Test fun edgeSwipesMustStartNearOuterEdgeAndMoveInwards() {
        assertEquals(GestureSlot.EDGE_LEFT, GestureSwipes.swipe(100f, 300f, 180f, 310f, width, density = 1f))
        assertEquals(GestureSlot.EDGE_RIGHT, GestureSwipes.swipe(1850f, 300f, 1770f, 300f, width, density = 1f))

        // Outside the 110 dp edge zone.
        assertNull(GestureSwipes.swipe(120f, 300f, 220f, 300f, width, density = 1f))
        assertNull(GestureSwipes.swipe(1800f, 300f, 1700f, 300f, width, density = 1f))
        assertNull(GestureSwipes.swipe(900f, 300f, 1020f, 300f, width, density = 1f))

        // Moving outwards instead of inwards.
        assertNull(GestureSwipes.swipe(100f, 300f, 20f, 300f, width, density = 1f))
        assertNull(GestureSwipes.swipe(1850f, 300f, 1920f, 300f, width, density = 1f))

        // Disabled edges ignore horizontal edge swipes while keeping vertical swipes.
        assertNull(GestureSwipes.swipe(100f, 300f, 180f, 310f, width, density = 1f, edgesEnabled = false))
        assertEquals(GestureSlot.SWIPE_DOWN, GestureSwipes.swipe(100f, 100f, 100f, 180f, width, density = 1f, edgesEnabled = false))

        // Unmeasured width or non-positive density never matches an edge.
        assertNull(GestureSwipes.swipe(0f, 300f, -80f, 300f, width = 0f, density = 1f))
        assertNull(GestureSwipes.swipe(100f, 300f, 180f, 300f, width = width, density = 0f))
    }

    @Test fun fingerCountAppliesToAllSlotsAndZeroDisablesGestures() {
        for (pointers in 0..5) {
            assertFalse(GestureSwipes.matchesFingerCount(configuredFingers = 0, pointerCount = pointers))
        }
        for (configured in listOf(2, 3, 4)) {
            assertTrue(GestureSwipes.matchesFingerCount(configured, configured))
            assertFalse(GestureSwipes.matchesFingerCount(configured, configured - 1))
            assertFalse(GestureSwipes.matchesFingerCount(configured, configured + 1))
        }
    }

    @Test fun longPressAllowsUpTo24DpOfMovementAndUses700MsHold() {
        assertEquals(700L, GestureSwipes.LONG_PRESS_MILLIS)
        assertFalse(GestureSwipes.movedBeyondLongPressSlop(100f, 100f, 116f, 116f, density = 1f))
        assertFalse(GestureSwipes.movedBeyondLongPressSlop(100f, 100f, 124f, 100f, density = 1f))
        assertTrue(GestureSwipes.movedBeyondLongPressSlop(100f, 100f, 125f, 100f, density = 1f))
        assertTrue(GestureSwipes.movedBeyondLongPressSlop(100f, 100f, 118f, 118f, density = 1f))
        // Scales with density.
        assertFalse(GestureSwipes.movedBeyondLongPressSlop(100f, 100f, 148f, 100f, density = 2f))
        assertTrue(GestureSwipes.movedBeyondLongPressSlop(100f, 100f, 149f, 100f, density = 2f))
    }
}
