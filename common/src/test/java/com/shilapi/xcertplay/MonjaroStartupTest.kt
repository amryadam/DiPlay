package com.shilapi.xcertplay

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.MfiTarget
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.MockedConstruction
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mockConstruction
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowSystemClock

/** The first CarPlay start on the KX11 waits, for a bounded time, for what DiPlay reads from the car over ADB. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class MonjaroStartupTest {
    private lateinit var host: CarPlayHostActivity
    private lateinit var controllers: MockedConstruction<CarPlayController>
    private val carAnswers = CountDownLatch(1)

    @Before fun setUp() {
        ShadowBuild.setProduct("kx11_high")
        MonjaroStartup.resetForTest()
        CarPlayBackgroundSession.clear()
        host = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        host.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
        AirPlayPersistence.saveMfiTarget(host, MfiTarget.USB_CH341)
        AirPlayPersistence.saveWirelessEnabled(host, false)
        AirPlayPersistence.saveManualHotspotSsid(host, "Old name")
        controllers = mockConstruction(CarPlayController::class.java) { controller, _ ->
            `when`(controller.nowPlayingSnapshot()).thenReturn(CarPlayNowPlaying())
            `when`(controller.awaitClosed(org.mockito.ArgumentMatchers.anyLong())).thenReturn(true)
        }
        (get("teardownExecutor") as ExecutorService).shutdownNow()
        set("teardownExecutor", PausedExecutorService())
        val size = Class.forName("com.shilapi.xcertplay.CarPlayHostActivity\$DisplaySize")
        set("activeDisplaySize", size.getDeclaredConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.newInstance(1920, 990))
        set("airPlayIdentity", AirPlayIdentity.generate())
        set("vpnReady", true)
        set("microphonePermissionResolved", true)
        invoke("loadConnectionSettings")
        set("wirelessEnabled", false)
    }

    @After fun tearDown() {
        carAnswers.countDown()
        (get("shuttingDown") as AtomicBoolean).set(true)
        (get("mainHandler") as Handler).removeCallbacksAndMessages(null)
        AirPlayPersistence.overlaySettingsListener = null
        com.shilapi.xcertplay.hud.BydNavigationOutputs.setTurnOverlayListener(null)
        (get("controller") as? CarPlayController)?.let(CarPlayMediaKeys::detach)
        (get("sink") as? AndroidMediaSink)?.close()
        for (name in listOf("teardownExecutor", "airPlayCommandExecutor", "iconExecutor")) {
            (get(name) as ExecutorService).shutdownNow()
        }
        CarPlayBackgroundSession.clear()
        controllers.close()
        MonjaroStartup.resetForTest()
        ShadowBuild.setProduct("robolectric")
    }

    @Test fun homeAndCarPlayShareOneRunAndALaterOpeningAsksTheCarAgain() {
        val runs = AtomicInteger()
        fun prepare() = MonjaroStartup.prepare(host, hasSession = false) {
            runs.incrementAndGet(); carAnswers.await(); MonjaroStartup.Result(hotspotChanged = true)
        }!!
        val home = prepare()
        assertFalse(home.finished)
        assertSame(home, prepare())
        carAnswers.countDown()
        assertTrue(home.await().hotspotChanged)
        assertSame(home, prepare())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(6))
        val later = prepare()
        assertNotSame(home, later)
        later.await()
        assertEquals(2, runs.get())
    }

    @Test fun nothingRunsOnOtherCarsOrBesideASessionAndAFailureStillFinishes() {
        val never: (Context) -> MonjaroStartup.Result = { error("must not run") }
        assertNull(MonjaroStartup.prepare(host, hasSession = false, monjaro = false, work = never))
        assertNull(MonjaroStartup.prepare(host, hasSession = true, monjaro = true, work = never))
        assertFalse(MonjaroStartup.prepare(host, hasSession = false, monjaro = true, work = never)!!.await().connectionChanged)
    }

    @Test fun theFirstStartWaitsForTheCarAndUsesWhatItAnswered() {
        prepareWith(MonjaroStartup.Result(hotspotChanged = true)) { AirPlayPersistence.saveManualHotspotSsid(host, "New name") }
        invoke("maybeStartCarPlay")
        assertNull(get("controller"))

        answer()
        assertNotNull(get("controller"))
        assertEquals("New name", get("manualHotspotSsid"))
        // The held-back limit no longer matters, and nothing is started a second time.
        pass(MonjaroStartup.START_WAIT_MILLIS)
        assertEquals(1, controllers.constructed().size)
        assertEquals(0, get("restartGeneration"))
    }

    @Test fun aSlowCarHoldsTheStartOnlyBrieflyAndLateNewDetailsRestartItOnce() {
        prepareWith(MonjaroStartup.Result(hotspotChanged = true)) { AirPlayPersistence.saveManualHotspotSsid(host, "New name") }
        invoke("maybeStartCarPlay")
        pass(MonjaroStartup.START_WAIT_MILLIS - 1)
        assertNull(get("controller"))
        pass(1)
        assertNotNull(get("controller"))
        assertEquals("Old name", get("manualHotspotSsid"))

        answer()
        assertEquals(1, get("restartGeneration"))
        finishTeardown()
        assertEquals(2, controllers.constructed().size)
        assertEquals("New name", get("manualHotspotSsid"))

        // No loop: neither another call nor another answer restarts the new start.
        invoke("maybeStartCarPlay")
        callPrepared(MonjaroStartup.Result(hotspotChanged = true, mapEnabled = true))
        pass(60_000)
        assertEquals(1, get("restartGeneration"))
        assertEquals(2, controllers.constructed().size)
    }

    @Test fun lateDetailsThatChangedNothingLeaveTheStartAlone() {
        prepareWith(MonjaroStartup.Result(permissionsChanged = true)) { }
        invoke("maybeStartCarPlay")
        pass(MonjaroStartup.START_WAIT_MILLIS)
        answer()
        assertEquals(0, get("restartGeneration"))
        assertEquals(1, controllers.constructed().size)
    }

    @Test fun lateDetailsNeverDropASessionThatConnected() {
        prepareWith(MonjaroStartup.Result(hotspotChanged = true)) { }
        invoke("maybeStartCarPlay")
        pass(MonjaroStartup.START_WAIT_MILLIS)
        @Suppress("UNCHECKED_CAST")
        (host.javaClass.getDeclaredMethod("createStatusReporter", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(host, 0) as (CarPlayStatus) -> Unit)(CarPlayStatus.RunningWireless)
        answer()
        assertEquals(0, get("restartGeneration"))
        assertEquals(1, controllers.constructed().size)
    }

    @Test fun anotherCarStartsAtOnce() {
        ShadowBuild.setProduct("robolectric")
        invoke("prepareMonjaroStart")
        assertNull(get("monjaroPreparation"))
        invoke("maybeStartCarPlay")
        assertNotNull(get("controller"))
    }

    private fun prepareWith(result: MonjaroStartup.Result, save: () -> Unit) {
        MonjaroStartup.prepare(host, hasSession = false) { carAnswers.await(); save(); result }
        // Joins the run above, as the CarPlay screen joins Home's.
        invoke("prepareMonjaroStart")
    }

    private fun answer() {
        val preparation = get("monjaroPreparation") as MonjaroStartup.Preparation
        val delivered = CountDownLatch(1)
        // Registered after the host's own listener, so that one has posted by then.
        preparation.onFinished { delivered.countDown() }
        carAnswers.countDown()
        assertTrue(delivered.await(10, java.util.concurrent.TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun callPrepared(result: MonjaroStartup.Result) {
        host.javaClass.getDeclaredMethod("onMonjaroStartPrepared", MonjaroStartup.Result::class.java)
            .apply { isAccessible = true }.invoke(host, result)
    }

    private fun finishTeardown() {
        (get("teardownExecutor") as PausedExecutorService).runAll()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun pass(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
    private fun get(name: String): Any? = host.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(host)
    private fun set(name: String, value: Any?) =
        host.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(host, value)
    private fun invoke(name: String): Any? =
        host.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(host)
}
