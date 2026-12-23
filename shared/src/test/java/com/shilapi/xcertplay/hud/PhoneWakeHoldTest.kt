package com.shilapi.xcertplay.hud

import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** Unit tests for [PhoneWakeHold]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PhoneWakeHoldTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences(PhoneWakeHold.PREFS, Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        PhoneWakeHold.resetProvidersForTest()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        PhoneWakeHold.resetProvidersForTest()
        prefs.edit().clear().commit()
    }

    @Test
    fun driverEndedHoldsFromPreferencesOnlyAndReleasesAfterTwoMinutes() {
        assertFalse(PhoneWakeHold.holdsWake(app))

        PhoneWakeHold.driverEnded(app)

        assertTrue(prefs.all.isNotEmpty())
        val freshContext = ContextWrapper(app)
        assertTrue(PhoneWakeHold.holdsWake(freshContext))

        ShadowSystemClock.advanceBy(Duration.ofMillis(PhoneWakeHold.DRIVER_HOLD_MILLIS - 1L))
        assertTrue(PhoneWakeHold.holdsWake(freshContext))

        ShadowSystemClock.advanceBy(Duration.ofMillis(1L))
        assertFalse(PhoneWakeHold.holdsWake(freshContext))

        // Clearing SharedPreferences immediately clears the hold, proving no in-memory cache exists.
        PhoneWakeHold.driverEnded(app)
        assertTrue(PhoneWakeHold.holdsWake(app))
        prefs.edit().clear().commit()
        assertFalse(PhoneWakeHold.holdsWake(app))
    }

    @Test
    fun driverHoldIsVoidWhenBootCountChanges() {
        PhoneWakeHold.driverEnded(app)
        assertTrue(PhoneWakeHold.holdsWake(app))

        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 8)

        assertFalse(PhoneWakeHold.holdsWake(app))
    }

    @Test
    fun driverHoldWithUnreadableBootCountIsVoidWhenSavedElapsedTimeIsLaterThanNow() {
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
        var nowMs = 600_000L
        PhoneWakeHold.elapsedRealtime = { nowMs }

        PhoneWakeHold.driverEnded(app)
        assertTrue(PhoneWakeHold.holdsWake(app))

        nowMs = 660_000L
        assertTrue(PhoneWakeHold.holdsWake(app))

        // After a reboot without BOOT_COUNT, elapsedRealtime restarts below the saved timestamp.
        nowMs = 599_999L
        assertFalse(PhoneWakeHold.holdsWake(app))
    }

    @Test
    fun linkGiveBackHoldsSixtySecondsShortlyAfterSessionEndOfThisBoot() {
        PhoneWakeHold.sessionEnded(app)
        assertFalse(PhoneWakeHold.holdsWake(app))

        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        PhoneWakeHold.linkGiveBack(app)
        assertTrue(PhoneWakeHold.holdsWake(app))

        ShadowSystemClock.advanceBy(Duration.ofMillis(PhoneWakeHold.GIVE_BACK_HOLD_MILLIS - 1L))
        assertTrue(PhoneWakeHold.holdsWake(app))

        ShadowSystemClock.advanceBy(Duration.ofMillis(1L))
        assertFalse(PhoneWakeHold.holdsWake(app))
    }

    @Test
    fun linkGiveBackDoesNotHoldWithNoSessionEndAfterSleepOrAfterReboot() {
        // No prior session end.
        PhoneWakeHold.linkGiveBack(app)
        assertFalse(PhoneWakeHold.holdsWake(app))

        // More than 2 minutes later across deep sleep: elapsedRealtime counts sleep.
        PhoneWakeHold.sessionEnded(app)
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(PhoneWakeHold.SESSION_END_WINDOW_MILLIS + 1L))
        PhoneWakeHold.linkGiveBack(app)
        assertFalse(PhoneWakeHold.holdsWake(app))

        // After a reboot (BOOT_COUNT changed).
        prefs.edit().clear().commit()
        PhoneWakeHold.sessionEnded(app)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 8)
        PhoneWakeHold.linkGiveBack(app)
        assertFalse(PhoneWakeHold.holdsWake(app))

        // After a reboot with unreadable BOOT_COUNT (-1) and elapsedRealtime reset backwards.
        prefs.edit().clear().commit()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
        var nowMs = 300_000L
        PhoneWakeHold.elapsedRealtime = { nowMs }
        PhoneWakeHold.sessionEnded(app)
        nowMs = 20_000L
        PhoneWakeHold.linkGiveBack(app)
        assertFalse(PhoneWakeHold.holdsWake(app))
    }

    @Test
    fun linkGiveBackNeverShortensDriversHold() {
        PhoneWakeHold.driverEnded(app)

        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        PhoneWakeHold.linkGiveBack(app)

        // Past where a 60 s give-back hold would end (+80 s), the driver's 2-minute hold still applies.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(60))
        assertTrue(PhoneWakeHold.holdsWake(app))

        ShadowSystemClock.advanceBy(Duration.ofMillis(40_000L - 1L))
        assertTrue(PhoneWakeHold.holdsWake(app))

        ShadowSystemClock.advanceBy(Duration.ofMillis(1L))
        assertFalse(PhoneWakeHold.holdsWake(app))
    }

    @Test
    fun sessionEndedAloneHoldsNothingAndPreservesExistingDriverHold() {
        PhoneWakeHold.sessionEnded(app)
        assertFalse(PhoneWakeHold.holdsWake(app))

        PhoneWakeHold.driverEnded(app)
        PhoneWakeHold.sessionEnded(app)
        assertTrue(PhoneWakeHold.holdsWake(app))
    }

    @Test
    fun sessionStartedClearsActiveHoldAndSessionEndMark() {
        PhoneWakeHold.driverEnded(app)
        assertTrue(PhoneWakeHold.holdsWake(app))

        PhoneWakeHold.sessionStarted(app)

        assertFalse(PhoneWakeHold.holdsWake(app))
        // The session-end mark was cleared too, so a subsequent linkGiveBack does not re-arm a hold.
        PhoneWakeHold.linkGiveBack(app)
        assertFalse(PhoneWakeHold.holdsWake(app))
    }

    private fun pass(seconds: Long) = ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))

    @Test
    fun aPhoneThatLeftAfterTheGiveBackAndCameBackIsAReturn() {
        PhoneWakeHold.driverEnded(app)
        pass(20)
        PhoneWakeHold.linkGiveBack(app)
        pass(15)
        PhoneWakeHold.phoneLeft(app)
        pass(10)
        assertTrue(PhoneWakeHold.holdsWake(app))
        assertTrue(PhoneWakeHold.phoneReturned(app))
        // One absence is one return.
        assertFalse(PhoneWakeHold.phoneReturned(app))
    }

    @Test
    fun theGiveBackItselfIsNeverAReturn() {
        // No drop at all: the give-back only brought a link up.
        PhoneWakeHold.driverEnded(app)
        pass(20)
        PhoneWakeHold.linkGiveBack(app)
        pass(3)
        assertFalse(PhoneWakeHold.phoneReturned(app))

        // The link dropped with the session; the give-back, or the car's own retry long after it, brought it up.
        PhoneWakeHold.sessionStarted(app)
        PhoneWakeHold.driverEnded(app)
        pass(2)
        PhoneWakeHold.phoneLeft(app)
        pass(18)
        PhoneWakeHold.linkGiveBack(app)
        pass(40)
        assertTrue(PhoneWakeHold.holdsWake(app))
        assertFalse(PhoneWakeHold.phoneReturned(app))

        // The iPhone refused the give-back a few seconds in, and the car tried again later.
        PhoneWakeHold.sessionStarted(app)
        PhoneWakeHold.driverEnded(app)
        PhoneWakeHold.linkGiveBack(app)
        pass(7)
        PhoneWakeHold.phoneLeft(app)
        pass(60)
        assertTrue(PhoneWakeHold.holdsWake(app))
        assertFalse(PhoneWakeHold.phoneReturned(app))
    }

    @Test
    fun aLinkThatOnlyFlappedAndAnAbsenceFromAnotherBootAreNoReturn() {
        PhoneWakeHold.driverEnded(app)
        PhoneWakeHold.linkGiveBack(app)
        pass(30)
        PhoneWakeHold.phoneLeft(app)
        pass(9)
        assertFalse(PhoneWakeHold.phoneReturned(app))

        PhoneWakeHold.phoneLeft(app)
        pass(20)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 8)
        assertFalse(PhoneWakeHold.phoneReturned(app))
    }

    @Test
    fun aDropOutsideAHoldIsNotNoted() {
        PhoneWakeHold.phoneLeft(app)
        assertTrue(prefs.all.isEmpty())
    }
}
