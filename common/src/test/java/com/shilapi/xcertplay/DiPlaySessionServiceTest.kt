package com.shilapi.xcertplay

import android.app.Service
import android.content.Intent
import com.shilapi.xcertplay.hud.PhoneWakeHold
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** Unit tests for [DiPlaySessionService] wake-hold integration. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DiPlaySessionServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        CarPlayBackgroundSession.clear()
        PhoneWakeHold.sessionStarted(app)
    }

    @After
    fun tearDown() {
        CarPlayBackgroundSession.clear()
        PhoneWakeHold.sessionStarted(app)
    }

    @Test
    fun actionStopLeavesDriverWakeHold() {
        val controller = Robolectric.buildService(DiPlaySessionService::class.java).create()
        val service = controller.get()
        try {
            assertFalse(PhoneWakeHold.holdsWake(app))

            val result = service.onStartCommand(
                Intent(app, DiPlaySessionService::class.java).setAction(DiPlaySessionService.ACTION_STOP),
                0,
                1,
            )

            assertEquals(Service.START_NOT_STICKY, result)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertTrue(PhoneWakeHold.holdsWake(app))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(119))
            assertTrue(PhoneWakeHold.holdsWake(app))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            assertFalse(PhoneWakeHold.holdsWake(app))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun onTaskRemovedLeavesDriverWakeHold() {
        val controller = Robolectric.buildService(DiPlaySessionService::class.java).create()
        val service = controller.get()
        try {
            assertFalse(PhoneWakeHold.holdsWake(app))

            service.onTaskRemoved(Intent())

            assertTrue(shadowOf(service).isStoppedBySelf)
            assertTrue(PhoneWakeHold.holdsWake(app))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(119))
            assertTrue(PhoneWakeHold.holdsWake(app))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            assertFalse(PhoneWakeHold.holdsWake(app))
        } finally {
            controller.destroy()
        }
    }
}
