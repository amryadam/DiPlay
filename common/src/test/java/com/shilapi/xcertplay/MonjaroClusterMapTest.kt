package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Looper
import com.shilapi.xcertplay.MonjaroClusterMap.DisplayInfo
import com.shilapi.xcertplay.MonjaroClusterMap.Geometry
import com.shilapi.xcertplay.glance.CarPlayGlance
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import com.shilapi.xcertplay.orchestration.CarPlayController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowSettings
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class MonjaroClusterMapTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val addedDisplays = mutableListOf<Int>()

    @Before
    fun setUp() {
        resetState()
    }

    @After
    fun tearDown() {
        resetState()
    }

    private fun resetState() {
        MonjaroClusterMap.release()
        CarPlayGlance.setConnected(false)
        shadowOf(Looper.getMainLooper()).idle()
        addedDisplays.forEach(ShadowDisplayManager::removeDisplay)
        addedDisplays.clear()
        ShadowSettings.setCanDrawOverlays(false)
        ShadowBuild.setProduct("robolectric")
        ShadowBuild.setDevice("robolectric")
        ShadowBuild.setModel("robolectric")
        app.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app).clearBroadcastIntents()
    }

    private fun addDisplay(name: String = "HDMI"): Int {
        val id = ShadowDisplayManager.addDisplay("w1920dp-h720dp-mdpi")
        addedDisplays += id
        shadowOf(app.getSystemService(DisplayManager::class.java).getDisplay(id)).setName(name)
        return id
    }

    private fun receiversFor(action: String) =
        shadowOf(app).registeredReceivers.filter { it.intentFilter?.hasAction(action) == true }

    @Test
    fun hasClusterDisplayRequiresDisplay2AndNoFissionBg() {
        assertTrue(
            MonjaroClusterMap.hasClusterDisplay(
                listOf(
                    DisplayInfo(0, "Built-in Screen"),
                    DisplayInfo(2, "HDMI"),
                ),
            ),
        )
        assertFalse(
            MonjaroClusterMap.hasClusterDisplay(
                listOf(
                    DisplayInfo(0, "Built-in Screen"),
                    DisplayInfo(1, "Secondary"),
                ),
            ),
        )
        assertFalse(
            MonjaroClusterMap.hasClusterDisplay(
                listOf(
                    DisplayInfo(0, "Built-in Screen"),
                    DisplayInfo(2, "HDMI"),
                    DisplayInfo(3, "byd_fission_bg_0"),
                ),
            ),
        )
        assertTrue(
            MonjaroClusterMap.hasClusterDisplay(
                listOf(DisplayInfo(2, null)),
            ),
        )
    }

    @Test
    fun clampHudGeometryUsesStripBoundsAndTopOffset720() {
        // Default G3.2 HUD window: x=0, y=0, w=290, h=190 inside 728x190 strip at y=720.
        assertEquals(
            Geometry(x = 0, y = 720, width = 290, height = 190),
            MonjaroClusterMap.clampHudGeometry(
                x = MonjaroClusterMapSettings.DEFAULT_X,
                y = MonjaroClusterMapSettings.DEFAULT_Y,
                width = MonjaroClusterMapSettings.DEFAULT_W,
                height = MonjaroClusterMapSettings.DEFAULT_H,
            ),
        )

        // Position within strip stays exact with y offset by 720.
        assertEquals(
            Geometry(x = 120, y = 760, width = 200, height = 100),
            MonjaroClusterMap.clampHudGeometry(x = 120, y = 40, width = 200, height = 100),
        )

        // X and Y clamp so the window never spills past 728x190.
        assertEquals(
            Geometry(x = 728 - 290, y = 720 + (190 - 120), width = 290, height = 120),
            MonjaroClusterMap.clampHudGeometry(x = 999, y = 500, width = 290, height = 120),
        )

        // Oversized width and height clamp to full strip and force x=0, y=720.
        assertEquals(
            Geometry(x = 0, y = 720, width = 728, height = 190),
            MonjaroClusterMap.clampHudGeometry(x = 50, y = 50, width = 1000, height = 400),
        )

        // Zero/negative dimensions and offsets clamp to minimum valid values.
        assertEquals(
            Geometry(x = 0, y = 720, width = 1, height = 1),
            MonjaroClusterMap.clampHudGeometry(x = -20, y = -10, width = 0, height = -5),
        )
    }

    @Test
    fun windowGeometrySwitchesBetweenDriverScreenAndHudStrip() {
        assertEquals(
            Geometry(x = 0, y = 0, width = 1920, height = 720),
            MonjaroClusterMap.windowGeometry(hudTarget = false, x = 100, y = 20, width = 290, height = 190),
        )
        assertEquals(
            Geometry(x = 100, y = 740, width = 290, height = 150),
            MonjaroClusterMap.windowGeometry(hudTarget = true, x = 100, y = 20, width = 290, height = 150),
        )
    }

    @Test
    fun broadcastActionMatchesDriverScreenAndHudTargets() {
        assertEquals("hud.AAMAP_SHOWN", MonjaroClusterMap.broadcastAction(shown = true, hudTarget = false))
        assertEquals("hud.AAMAP_END", MonjaroClusterMap.broadcastAction(shown = false, hudTarget = false))
        assertEquals("hud.AAMAP_HUD_SHOWN", MonjaroClusterMap.broadcastAction(shown = true, hudTarget = true))
        assertEquals("hud.AAMAP_HUD_END", MonjaroClusterMap.broadcastAction(shown = false, hudTarget = true))
    }

    @Test
    fun computeHudCropAppliesFillContainZoomAndPan() {
        // 290x190 is narrower than 8:3 (2.6667), so fill expands X and contain shrinks Y.
        val fill = MonjaroClusterMap.computeHudCrop(
            viewWidth = 290,
            viewHeight = 190,
            fitContain = false,
            zoomPercent = 250,
            panXPercent = 0,
            panYPercent = 25,
        )
        assertEquals((1920f / 720f) / (290f / 190f) * 2.5f, fill.scaleX, 0.001f)
        assertEquals(2.5f, fill.scaleY, 0.001f)
        assertEquals(0f, fill.translateX, 0.001f)
        assertEquals(47.5f, fill.translateY, 0.001f)

        val contain = MonjaroClusterMap.computeHudCrop(
            viewWidth = 290,
            viewHeight = 190,
            fitContain = true,
            zoomPercent = 100,
            panXPercent = -10,
            panYPercent = 0,
        )
        assertEquals(1f, contain.scaleX, 0.001f)
        assertEquals((290f / 190f) / (1920f / 720f), contain.scaleY, 0.001f)
        assertEquals(-29f, contain.translateX, 0.001f)
        assertEquals(0f, contain.translateY, 0.001f)

        // Zoom is clamped to 100..400 %.
        val clampedHigh = MonjaroClusterMap.computeHudCrop(728, 190, fitContain = false, zoomPercent = 900, panXPercent = 0, panYPercent = 0)
        assertEquals(4f, clampedHigh.scaleX, 0.001f)
        val clampedLow = MonjaroClusterMap.computeHudCrop(728, 190, fitContain = false, zoomPercent = 20, panXPercent = 0, panYPercent = 0)
        assertEquals(1f, clampedLow.scaleX, 0.001f)
    }

    @Test
    fun shouldEnableClusterMapOnceRunsOnlyOnceOnMonjaroWithOverlayPermission() {
        assertTrue(
            MonjaroClusterMapSettings.shouldEnableClusterMapOnce(
                monjaro = true,
                canDrawOverlays = true,
                alreadyApplied = false,
                currentlyEnabled = false,
            ),
        )
        assertFalse(
            MonjaroClusterMapSettings.shouldEnableClusterMapOnce(
                monjaro = false,
                canDrawOverlays = true,
                alreadyApplied = false,
                currentlyEnabled = false,
            ),
        )
        assertFalse(
            MonjaroClusterMapSettings.shouldEnableClusterMapOnce(
                monjaro = true,
                canDrawOverlays = false,
                alreadyApplied = false,
                currentlyEnabled = false,
            ),
        )
        assertFalse(
            MonjaroClusterMapSettings.shouldEnableClusterMapOnce(
                monjaro = true,
                canDrawOverlays = true,
                alreadyApplied = true,
                currentlyEnabled = false,
            ),
        )
        assertFalse(
            MonjaroClusterMapSettings.shouldEnableClusterMapOnce(
                monjaro = true,
                canDrawOverlays = true,
                alreadyApplied = false,
                currentlyEnabled = true,
            ),
        )
    }

    @Test
    fun shouldSetupOnDisplayAddedChecksEveryPrecondition() {
        assertTrue(
            MonjaroClusterMap.shouldSetupOnDisplayAdded(
                displayId = 2,
                attached = true,
                sessionConnected = true,
                mapEnabled = true,
                active = true,
                hasWindow = false,
            ),
        )
        assertFalse(
            MonjaroClusterMap.shouldSetupOnDisplayAdded(
                displayId = 1,
                attached = true,
                sessionConnected = true,
                mapEnabled = true,
                active = true,
                hasWindow = false,
            ),
        )
        assertFalse(
            MonjaroClusterMap.shouldSetupOnDisplayAdded(
                displayId = 2,
                attached = false,
                sessionConnected = true,
                mapEnabled = true,
                active = true,
                hasWindow = false,
            ),
        )
        assertFalse(
            MonjaroClusterMap.shouldSetupOnDisplayAdded(
                displayId = 2,
                attached = true,
                sessionConnected = false,
                mapEnabled = true,
                active = true,
                hasWindow = false,
            ),
        )
        assertFalse(
            MonjaroClusterMap.shouldSetupOnDisplayAdded(
                displayId = 2,
                attached = true,
                sessionConnected = true,
                mapEnabled = false,
                active = true,
                hasWindow = false,
            ),
        )
        assertFalse(
            MonjaroClusterMap.shouldSetupOnDisplayAdded(
                displayId = 2,
                attached = true,
                sessionConnected = true,
                mapEnabled = true,
                active = false,
                hasWindow = false,
            ),
        )
        assertFalse(
            MonjaroClusterMap.shouldSetupOnDisplayAdded(
                displayId = 2,
                attached = true,
                sessionConnected = true,
                mapEnabled = true,
                active = true,
                hasWindow = true,
            ),
        )
    }

    @Test
    fun shouldCloseWindowOnDisplayRemovedRequiresDisplay2AndAnOpenWindow() {
        assertTrue(MonjaroClusterMap.shouldCloseWindowOnDisplayRemoved(displayId = 2, hasWindow = true))
        assertFalse(MonjaroClusterMap.shouldCloseWindowOnDisplayRemoved(displayId = 2, hasWindow = false))
        assertFalse(MonjaroClusterMap.shouldCloseWindowOnDisplayRemoved(displayId = 1, hasWindow = true))
    }

    @Test
    fun displayListenerSetsUpLateDisplay2ClosesOnRemoveRecreatesOnReturnAndUnregistersOnRelease() {
        ShadowBuild.setProduct("kx11_high")
        ShadowSettings.setCanDrawOverlays(true) // the map counts as enabled only with it
        AirPlayPersistence.saveClusterMapEnabled(app, true)
        // Display 1 exists at boot, display 2 does not exist yet.
        assertEquals(1, addDisplay("Secondary"))

        MonjaroClusterMap.attach(app)
        CarPlayGlance.setConnected(true)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(MonjaroClusterMap.hasWindowForTest())
        assertEquals(0, receiversFor("hud.AAMAP_SHOW").size)
        assertEquals(1, receiversFor("cp.siri").size)

        // Display 2 appears while the session is already connected.
        assertEquals(2, addDisplay("HDMI"))
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(MonjaroClusterMap.hasWindowForTest())
        assertEquals(1, receiversFor("hud.AAMAP_SHOW").size)
        assertEquals(1, receiversFor("hud.AAMAP_HIDE").size)
        assertEquals(1, receiversFor("cp.siri").size)

        // Duplicate onDisplayAdded(2) is idempotent and does not double-register receivers.
        val listener = ReflectionHelpers.getField<DisplayManager.DisplayListener>(MonjaroClusterMap, "displayListener")
        listener.onDisplayAdded(2)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(MonjaroClusterMap.hasWindowForTest())
        assertEquals(1, receiversFor("hud.AAMAP_SHOW").size)
        assertEquals(1, receiversFor("cp.siri").size)

        // Display 2 removed and returning closes the window and lets it recreate without duplicating receivers.
        listener.onDisplayRemoved(2)
        assertFalse(MonjaroClusterMap.hasWindowForTest())
        listener.onDisplayAdded(2)
        assertTrue(MonjaroClusterMap.hasWindowForTest())
        assertEquals(1, receiversFor("hud.AAMAP_SHOW").size)
        assertEquals(1, receiversFor("cp.siri").size)

        // Lay the recreated window out first: Robolectric can't run a pending frame on a removed display.
        shadowOf(Looper.getMainLooper()).idle()

        // Real DisplayManager removal dispatches onDisplayRemoved(2) and closes the window.
        ShadowDisplayManager.removeDisplay(2)
        addedDisplays.remove(2)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(MonjaroClusterMap.hasWindowForTest())

        // Release unregisters display listener and broadcast receivers.
        MonjaroClusterMap.release()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, receiversFor("hud.AAMAP_SHOW").size)
        assertEquals(0, receiversFor("hud.AAMAP_HIDE").size)
        assertEquals(0, receiversFor("cp.siri").size)
        assertEquals(null, ReflectionHelpers.getField<DisplayManager?>(MonjaroClusterMap, "displayListenerManager"))
    }

    @Test
    fun mConfigBroadcastsAndReceiversMatchLiteralContractAndLifecycle() {
        ShadowBuild.setProduct("kx11_high")
        ShadowSettings.setCanDrawOverlays(true) // the map counts as enabled only with it
        AirPlayPersistence.saveClusterMapEnabled(app, true)
        MonjaroClusterMapSettings.saveMapTarget(app, MonjaroClusterMapSettings.TARGET_DRIVER)
        assertEquals(1, addDisplay("Secondary"))
        assertEquals(2, addDisplay("HDMI"))

        val controller = mock(CarPlayController::class.java)
        `when`(controller.nowPlayingSnapshot()).thenReturn(CarPlayNowPlaying())
        CarPlayMediaKeys.attach(app, controller)
        try {
            MonjaroClusterMap.attach(app)
            CarPlayGlance.setConnected(true)
            shadowOf(Looper.getMainLooper()).idle()

            // Incoming actions listened for (literal strings, not constants).
            assertEquals(1, receiversFor("hud.AAMAP_SHOW").size)
            assertEquals(1, receiversFor("hud.AAMAP_HIDE").size)
            assertEquals(1, receiversFor("cp.siri").size)

            // Driver-screen show/hide emits hud.AAMAP_SHOWN and hud.AAMAP_END.
            shadowOf(app).clearBroadcastIntents()
            app.sendBroadcast(Intent("hud.AAMAP_SHOW"))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(shadowOf(app).broadcastIntents.any { it.action == "hud.AAMAP_SHOWN" })

            shadowOf(app).clearBroadcastIntents()
            app.sendBroadcast(Intent("hud.AAMAP_HIDE"))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(shadowOf(app).broadcastIntents.any { it.action == "hud.AAMAP_END" })

            // External Siri command triggers CarPlayMediaKeys.onExternalSiriKey().
            app.sendBroadcast(Intent("cp.siri"))
            shadowOf(Looper.getMainLooper()).idle()
            verify(controller, times(1)).requestSiri()

            // HUD target emits hud.AAMAP_HUD_SHOWN and hud.AAMAP_HUD_END.
            CarPlayGlance.setConnected(false)
            shadowOf(Looper.getMainLooper()).idle()
            MonjaroClusterMapSettings.saveMapTarget(app, MonjaroClusterMapSettings.TARGET_HUD)
            CarPlayGlance.setConnected(true)
            shadowOf(Looper.getMainLooper()).idle()

            shadowOf(app).clearBroadcastIntents()
            app.sendBroadcast(Intent("hud.AAMAP_SHOW"))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(shadowOf(app).broadcastIntents.any { it.action == "hud.AAMAP_HUD_SHOWN" })

            shadowOf(app).clearBroadcastIntents()
            app.sendBroadcast(Intent("hud.AAMAP_HIDE"))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(shadowOf(app).broadcastIntents.any { it.action == "hud.AAMAP_HUD_END" })

            // Releasing while shown sends the end broadcast, unregisters all receivers, and ignores later broadcasts.
            app.sendBroadcast(Intent("hud.AAMAP_SHOW"))
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(app).clearBroadcastIntents()

            MonjaroClusterMap.release()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(shadowOf(app).broadcastIntents.any { it.action == "hud.AAMAP_HUD_END" })
            assertEquals(0, receiversFor("hud.AAMAP_SHOW").size)
            assertEquals(0, receiversFor("hud.AAMAP_HIDE").size)
            assertEquals(0, receiversFor("cp.siri").size)

            shadowOf(app).clearBroadcastIntents()
            app.sendBroadcast(Intent("hud.AAMAP_SHOW"))
            app.sendBroadcast(Intent("hud.AAMAP_HIDE"))
            app.sendBroadcast(Intent("cp.siri"))
            shadowOf(Looper.getMainLooper()).idle()
            val emittedAfterRelease = shadowOf(app).broadcastIntents.mapNotNull { it.action }
            assertFalse(emittedAfterRelease.contains("hud.AAMAP_SHOWN"))
            assertFalse(emittedAfterRelease.contains("hud.AAMAP_END"))
            assertFalse(emittedAfterRelease.contains("hud.AAMAP_HUD_SHOWN"))
            assertFalse(emittedAfterRelease.contains("hud.AAMAP_HUD_END"))
            verify(controller, times(1)).requestSiri()
        } finally {
            CarPlayMediaKeys.detach(controller)
        }
    }

    @Test
    fun releaseBeforeExitWaitsForTheMainThreadToSendTheMapEndAndGivesUpInTime() {
        ShadowBuild.setProduct("kx11_high")
        ShadowSettings.setCanDrawOverlays(true)
        AirPlayPersistence.saveClusterMapEnabled(app, true)
        assertEquals(1, addDisplay("Secondary"))
        assertEquals(2, addDisplay("HDMI"))
        fun showMap() {
            MonjaroClusterMap.attach(app)
            CarPlayGlance.setConnected(true)
            shadowOf(Looper.getMainLooper()).idle()
            app.sendBroadcast(Intent("hud.AAMAP_SHOW"))
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(app).clearBroadcastIntents()
        }
        fun ended() = shadowOf(app).broadcastIntents.any { it.action == "hud.AAMAP_END" }

        // The teardown thread that then kills the process.
        showMap()
        val endedAtReturn = java.util.concurrent.atomic.AtomicBoolean(false)
        val exit = Thread {
            MonjaroClusterMap.releaseBeforeExit(10_000)
            endedAtReturn.set(ended())
        }.apply { start() }
        val deadline = System.nanoTime() + 10_000_000_000L
        while (exit.isAlive && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertFalse(exit.isAlive)
        assertTrue(endedAtReturn.get())

        // A main thread that never gets to it does not keep the process alive.
        CarPlayGlance.setConnected(false)
        showMap()
        val stuck = Thread { MonjaroClusterMap.releaseBeforeExit(50) }.apply { start() }
        stuck.join(10_000)
        assertFalse(stuck.isAlive)
        assertFalse(ended())
        shadowOf(Looper.getMainLooper()).idle()

        // On the main thread itself (a recents swipe) it must not wait for itself.
        CarPlayGlance.setConnected(false)
        showMap()
        MonjaroClusterMap.releaseBeforeExit(10_000)
        assertTrue(ended())
    }

    private fun connectWithClusterDisplay() {
        ShadowBuild.setProduct("kx11_high")
        ShadowSettings.setCanDrawOverlays(true)
        AirPlayPersistence.saveClusterMapEnabled(app, true)
        assertEquals(1, addDisplay("Secondary"))
        assertEquals(2, addDisplay("HDMI"))
        MonjaroClusterMap.attach(app)
        setConnected(true)
    }

    private fun setConnected(on: Boolean) {
        CarPlayGlance.setConnected(on)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun send(action: String) {
        app.sendBroadcast(Intent(action))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun sent(action: String) = shadowOf(app).broadcastIntents.count { it.action == action }

    @Test
    fun theDriverScreenShowsTheMapOnEveryConnectionWithoutAGesture() {
        connectWithClusterDisplay()
        assertEquals(1, sent("hud.AAMAP_SHOWN"))
        assertTrue(MonjaroClusterMap.hasWindowForTest())

        setConnected(false)
        assertEquals(1, sent("hud.AAMAP_END"))
        setConnected(true)
        assertEquals(2, sent("hud.AAMAP_SHOWN"))
    }

    @Test
    fun aMapTheDriverHidStaysHiddenUntilTheNextConnection() {
        connectWithClusterDisplay()
        send("hud.AAMAP_HIDE")
        assertEquals(1, sent("hud.AAMAP_END"))
        // The host reports the same connection again.
        ReflectionHelpers.callInstanceMethod<Unit>(MonjaroClusterMap, "onConnected",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, sent("hud.AAMAP_SHOWN"))

        setConnected(false)
        assertEquals(1, sent("hud.AAMAP_END"))
        setConnected(true)
        assertEquals(2, sent("hud.AAMAP_SHOWN"))
    }

    @Test
    fun theHudMapStillWaitsForTheDriver() {
        MonjaroClusterMapSettings.saveMapTarget(app, MonjaroClusterMapSettings.TARGET_HUD)
        connectWithClusterDisplay()
        assertEquals(0, sent("hud.AAMAP_HUD_SHOWN"))
        send("hud.AAMAP_SHOW")
        assertEquals(1, sent("hud.AAMAP_HUD_SHOWN"))
    }

    @Test
    fun onlyAStreamOfThePanelsShapeCountsAsThePanelStream() {
        for (percent in listOf(50, 75, 100, 125, 150)) {
            assertTrue(MonjaroClusterMap.isPanelStream(1920 * percent / 100 / 2 * 2, 720 * percent / 100 / 2 * 2))
        }
        assertFalse(MonjaroClusterMap.isPanelStream(1280, 720))
        assertFalse(MonjaroClusterMap.isPanelStream(0, 0))
    }
}
