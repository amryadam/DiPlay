package com.shilapi.xcertplay

import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class CarPlayHostClusterStartupTest {
    private lateinit var activity: CarPlayHostActivity
    private lateinit var controller: CarPlayController
    private lateinit var sink: AndroidMediaSink
    private lateinit var session: AirPlaySession
    private val displays = mutableListOf<Int>()
    // Sessions whose main frame has rendered. onSessionActive sends the dark-mode command to the
    // session from airPlayCommandExecutor, a real thread. Mockito attaches `when(mock.x).thenReturn(...)`
    // to the mock's latest call from any thread, so a stub written after that point could land on
    // setNightMode instead of hasRenderedMainFrame. Each session is therefore stubbed once, before
    // production code sees it, and a test marks a frame by adding the session here.
    private val renderedMainFrames: MutableSet<AirPlaySession> = ConcurrentHashMap.newKeySet()

    @Before fun setUp() {
        activity = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        installBydCarSettings(activity)
        AirPlayPersistence.saveClusterMapEnabled(activity, true)
        controller = mock(CarPlayController::class.java)
        sink = mock(AndroidMediaSink::class.java)
        session = airPlaySession()
        `when`(controller.activeAirPlaySession()).thenReturn(session)
        `when`(controller.nowPlayingSnapshot()).thenReturn(CarPlayNowPlaying())
        set("controller", controller)
        set("sink", sink)
        set("activeAirPlaySession", session)
        CarPlayBackgroundSession.store(controller, sink, 800, 480, activity,
            CarPlaySessionDisplay(800, 480, Surface.ROTATION_0, false, false, 800, 480)) { it() }
    }

    @After fun tearDown() {
        (get("mainHandler") as Handler).removeCallbacksAndMessages(null)
        ClusterActivityOutput.stop(activity)
        CarPlayBackgroundSession.clear()
        MonjaroClusterMap.release()
        displays.forEach(ShadowDisplayManager::removeDisplay)
        ShadowSettings.setCanDrawOverlays(false)
        ShadowBuild.setProduct("robolectric")
        ShadowBuild.setDevice("robolectric")
        ShadowBuild.setModel("robolectric")
        for (name in listOf("teardownExecutor", "airPlayCommandExecutor")) {
            (get(name) as ExecutorService).shutdownNow()
        }
        MapMirrors.streamAspect = MapMirrors.PHYSICAL_STREAM_ASPECT
    }

    @Test fun anAvailableDisplayWaitsForTheMainFrameInsteadOfSessionActive() {
        display()
        mockConstruction(ClusterMapPresentation::class.java).use { windows ->
            invoke("ensureClusterPresentation")
            listener().onSessionActive(session)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(windows.constructed().isEmpty())

            firstFrame()
            assertEquals(1, windows.constructed().size)
            verify(windows.constructed().single()).show()
            firstFrame()
            assertEquals(1, windows.constructed().size)
        }
    }

    // #301: "name=" made the report drop the line that says which layer got the window, except on the builds with
    // their own cluster profile, which log "retained layer". The "token" in BadTokenException made it drop the
    // refused-window line on every path.
    @Test fun theSavedLogNamesTheLayerThatGotTheWindow() {
        val id = display()
        val saved = savedLog {
            mockConstruction(ClusterMapPresentation::class.java).use { firstFrame() }
        }
        assertTrue(saved, saved.contains("  Cluster map: presentation shown display=$id layer=fission_magicsentry\n"))
    }

    @Test fun theSavedLogKeepsARefusedWindowOnBothClusterPaths() {
        display()
        val refusal = "Unable to add window android.view.ViewRootImpl\$W@9bfc106 -- permission denied for window type 2037"
        fun saved() = savedLog {
            mockConstruction(ClusterMapPresentation::class.java) { window, _ ->
                doThrow(WindowManager.BadTokenException(refusal)).`when`(window).show()
            }.use { firstFrame() }
        }
        val generic = saved()
        assertTrue(generic, generic.contains("  Cluster map: presentation failed BadTokenException: $refusal\n"))

        ShadowBuild.setFingerprint(DiLink51ClusterLayout.DENZA_N9_2609152_FINGERPRINT)
        display(DiLink51ClusterLayout.SIDE, "w2560dp-h720dp-mdpi")
        val n9 = saved()
        assertTrue(n9, n9.contains("  Cluster map: presentation failed BadTokenException: $refusal\n"))
    }

    // The monitor reports every 500 ms, changed or not. A head unit that keeps refusing the window must not get a new
    // window and a new report line for each of them.
    @Test fun theClusterMonitorBacksOffWhileTheWindowIsRefusedAndRecoversByItself() {
        display()
        repeatedReportsAfterARefusal(ClusterActivityState.Snapshot(null, false))

        ShadowBuild.setFingerprint(DiLink51ClusterLayout.DENZA_N9_2609152_FINGERPRINT)
        DiLink51ClusterLayout.saveAutomatic(activity, true)
        display(DiLink51ClusterLayout.SIDE, "w2560dp-h720dp-mdpi")
        repeatedReportsAfterARefusal(ClusterActivityState.Snapshot(DiLink51ClusterLayout.Theme.SCENARIO, true))
    }

    private fun repeatedReportsAfterARefusal(state: ClusterActivityState.Snapshot) {
        var refuse = true
        set("detectedCluster", state)
        set("clusterWindowRefusals", 0)
        val saved = savedLog {
            mockConstruction(ClusterMapPresentation::class.java) { window, _ ->
                doAnswer { if (refuse) throw WindowManager.BadTokenException("refused") else null }.`when`(window).show()
            }.use { windows ->
                fun tries(block: () -> Unit) = windows.constructed().size.let { before ->
                    block()
                    windows.constructed().size - before
                }
                fun report(times: Int) = repeat(times) {
                    ShadowSystemClock.advanceBy(Duration.ofMillis(500))
                    monitorReports(state)
                }
                assertEquals(1, tries { firstFrame() })
                // 1, 3, 7, 15, 31, 63, 127, 255 and 511 s after the first try, then every 256 s.
                assertEquals(1, tries { report(2) })
                assertEquals(0, tries { report(3) })
                assertEquals(8, tries { report(1_195) })
                assertEquals(1, tries { report(512) })
                // Something that did change is worth a try at once.
                assertEquals(1, tries { monitorReports(state.copy(smallWindow = true)) })
                assertEquals(1, tries { monitorReports(state) })
                assertEquals(1, tries { firstFrame() })

                refuse = false
                assertEquals(1, tries { report(512) })
                assertEquals(0, tries { report(512) })
                assertNotNull(get("clusterPresentation"))
                assertEquals(0, get("clusterWindowRefusals"))
            }
            set("clusterPresentation", null)
        }
        assertEquals(saved, 14, saved.lines().count { it.endsWith("presentation failed BadTokenException: refused") })
    }

    @Test fun aLateMagicSentryDisplayReconnectsToReplaceTheVirtualStream() {
        val config = invoke("clusterDisplayConfig") as AirPlayDisplayConfig
        assertEquals(1280, config.widthPixels)
        assertEquals(720, config.heightPixels)
        firstFrame()
        mockConstruction(ClusterMapPresentation::class.java).use { windows ->
            displayAdded(display())
            assertEquals(1, windows.constructed().size)
            assertTrue(get("reconnectScheduled") as Boolean)
            assertEquals(0, get("restartGeneration"))
            assertSame(controller, get("controller"))
            assertEquals(16.0 / 9, MapMirrors.streamAspect, 0.0001)
            val native = invoke("clusterDisplayConfig") as AirPlayDisplayConfig
            assertEquals(1920, native.widthPixels)
            assertEquals(720, native.heightPixels)
        }
    }

    @Test fun aLateDiLink3DisplayReconnectsForItsDifferentNativeSize() {
        val virtual = invoke("clusterDisplayConfig") as AirPlayDisplayConfig
        assertEquals(1280, virtual.widthPixels)
        assertEquals(720, virtual.heightPixels)
        firstFrame()
        mockConstruction(ClusterMapPresentation::class.java).use {
            displayAdded(display(DiLink4ClusterDisplay.NAME, "w1280dp-h480dp-mdpi"))
            assertTrue(get("reconnectScheduled") as Boolean)
            val native = invoke("clusterDisplayConfig") as AirPlayDisplayConfig
            assertNotEquals(virtual.widthPixels to virtual.heightPixels,
                native.widthPixels to native.heightPixels)
        }
    }

    @Test fun anAlreadyNegotiatedNativeDisplayCanReappearWithoutReconnecting() {
        val original = display()
        val native = invoke("clusterDisplayConfig") as AirPlayDisplayConfig
        assertEquals(1920, native.widthPixels)
        assertEquals(720, native.heightPixels)
        ShadowDisplayManager.removeDisplay(original)
        displays.remove(original)
        firstFrame()
        mockConstruction(ClusterMapPresentation::class.java).use { windows ->
            displayAdded(display())
            assertEquals(1, windows.constructed().size)
            assertFalse(get("reconnectScheduled") as Boolean)
            assertSame(controller, get("controller"))
        }
    }

    @Test fun aDisplayAddedDuringTheHandshakeRequestsNativeRecoveryButStillWaitsForTheMainFrame() {
        invoke("clusterDisplayConfig")
        mockConstruction(ClusterMapPresentation::class.java).use { windows ->
            displayAdded(display())
            assertTrue(windows.constructed().isEmpty())
            assertTrue(get("reconnectScheduled") as Boolean)
            firstFrame()
            assertEquals(1, windows.constructed().size)
        }
    }

    @Test fun retainedClusterSurfaceIsNotAttachedBeforeTheNewMainFrame() {
        val cluster = mock(Surface::class.java)
        val main = mock(Surface::class.java)
        invokeSurface("onClusterSurface", cluster)
        invokeSurface("attachSurface", main)
        verify(sink).setSurface(110, main)
        verify(sink, never()).setSurface(111, cluster)
        firstFrame()
        verify(sink).setSurface(111, cluster)
        assertFalse(get("reconnectScheduled") as Boolean)
    }

    @Test fun staleSessionsAndControllerGenerationsCannotLaunchTheCluster() {
        display()
        val stale = airPlaySession().also(::rendered)
        mockConstruction(ClusterMapPresentation::class.java).use { windows ->
            listener().onVideoFrameRendered(stale)
            rendered(session)
            listener(-1).onVideoFrameRendered(session)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(windows.constructed().isEmpty())
        }
    }

    @Test fun returningFromPlayerReattachesRetainedTextureSurfaceWithoutResumeOrSurfaceCallback() {
        val surface = mock(Surface::class.java)
        set("clusterSurface", surface)
        `when`(session.hasRenderedMainFrame).thenReturn(true)
        invoke("observeClusterPlayerSettings")
        com.shilapi.xcertplay.airplay.ClusterPlayerSettings.save(activity, true)
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink).clearSurface(111, surface)
        com.shilapi.xcertplay.airplay.ClusterPlayerSettings.save(activity, false)
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink).setSurface(111, surface)
        @Suppress("UNCHECKED_CAST")
        (get("stopPlayerSettings") as (() -> Unit)).invoke()
        set("stopPlayerSettings", null)
    }

    @Test fun aReplacementSessionDetachesTheOldClusterSurfaceUntilItsOwnMainFrame() {
        val surface = mock(Surface::class.java)
        set("clusterSurface", surface)
        firstFrame()
        verify(sink).setSurface(111, surface)
        val replacement = airPlaySession()
        listener().onSessionActive(replacement)
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink).clearSurface(111, surface)
        verify(sink, times(1)).setSurface(111, surface)
        rendered(replacement)
        listener().onVideoFrameRendered(replacement)
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink, times(2)).setSurface(111, surface)
    }

    @Test fun aFrameReportedBeforeSessionActiveIsRememberedWhenTheHostCatchesUp() {
        display()
        set("activeAirPlaySession", null)
        rendered(session)
        mockConstruction(ClusterMapPresentation::class.java).use { windows ->
            listener().onVideoFrameRendered(session)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(windows.constructed().isEmpty())
            listener().onSessionActive(session)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, windows.constructed().size)
        }
    }

    @Test fun lateAdbRouteConfirmationReconnectsWhenTheSessionHasOnlyTheVirtualStream() {
        val virtual = invoke("clusterDisplayConfig") as AirPlayDisplayConfig
        assertEquals(1280, virtual.widthPixels)
        AirPlayPersistence.saveAdbClusterEnabled(activity, true)
        confirmAdbRoute()
        assertFalse(get("adbClusterConfigured") as Boolean)
        rendered(session)
        val surface = mock(Surface::class.java)
        invokeSurface("onClusterSurface", surface)
        verify(sink, never()).setSurface(111, surface)
        assertTrue(get("reconnectScheduled") as Boolean)
        assertSame(controller, get("controller"))
    }

    @Test fun lateAdbRouteConfirmationKeepsAnAlreadyNegotiatedNativeStream() {
        AirPlayPersistence.saveAdbClusterEnabled(activity, true)
        val native = invoke("clusterDisplayConfig") as AirPlayDisplayConfig
        assertEquals(1920, native.widthPixels)
        assertEquals(720, native.heightPixels)
        val window = confirmAdbRoute()
        assertTrue(get("adbClusterConfigured") as Boolean)
        val surface = mock(Surface::class.java)
        ClusterActivityOutput.attach(window, surface)
        invokeSurface("onClusterSurface", surface)
        verify(sink, never()).setSurface(111, surface)
        assertFalse(get("reconnectScheduled") as Boolean)
        firstFrame()
        verify(sink).setSurface(111, surface)
        verify(sink, never()).clearSurface(111, surface)
        assertFalse(get("reconnectScheduled") as Boolean)
        assertSame(controller, get("controller"))
    }

    @Test fun adoptingAnAlreadyRenderedBackgroundSessionDoesNotWaitForAnotherFrame() {
        display()
        rendered(session)
        set("smoothVideo", false)
        set("activeAirPlaySession", null)
        set("controller", null)
        mockConstruction(ClusterMapPresentation::class.java).use { windows ->
            assertEquals(true, invoke("adoptBackgroundSession"))
            assertEquals(1, windows.constructed().size)
            assertSame(session, get("activeAirPlaySession"))
        }
    }

    @Test fun disablingClusterOutputStillPreventsLaunchAfterMainFrame() {
        display()
        AirPlayPersistence.saveClusterMapEnabled(activity, false)
        mockConstruction(ClusterMapPresentation::class.java).use { windows ->
            firstFrame()
            assertTrue(windows.constructed().isEmpty())
        }
    }

    @Test fun adbProfileIsNegotiatedBeforeTheClusterWindowConfirmsItsRoute() {
        AirPlayPersistence.saveAdbClusterEnabled(activity, true)
        assertFalse(ClusterActivityOutput.hasConfirmedRoute())
        val config = invoke("clusterDisplayConfig") as AirPlayDisplayConfig
        assertEquals(1920, config.widthPixels)
        assertEquals(720, config.heightPixels)
        invoke("ensureClusterPresentation")
        assertFalse(ClusterActivityOutput.launchPending)
        assertFalse((get("clusterLaunchGate") as ClusterLaunchGate).awaitingFocus)
    }

    @Test fun dilink51ProfileDoesNotWaitForItsPhysicalDisplay() {
        ShadowBuild.setFingerprint(DiLink51ClusterLayout.FINGERPRINT)
        assertNull(ClusterMapPresentation.findDisplay(activity))
        assertEquals(DiLink51ClusterLayout.streamConfig(), invoke("clusterDisplayConfig"))
    }

    @Test fun losingTheSessionCancelsAPendingAdbLaunch() {
        AirPlayPersistence.saveAdbClusterEnabled(activity, true)
        firstFrame()
        val gate = get("clusterLaunchGate") as ClusterLaunchGate
        assertTrue(gate.awaitingFocus)
        set("activeAirPlaySession", null)
        invoke("onClusterLaunchTick")
        assertFalse(gate.awaitingFocus)
        assertFalse(ClusterActivityOutput.launchPending)
    }

    @Test fun shouldReconnectForMonjaroClusterDisplayChecksEveryPrecondition() {
        assertTrue(
            shouldReconnectForMonjaroClusterDisplay(
                monjaro = true,
                displayId = 2,
                mapEnabled = true,
                hasController = true,
                monjaroStreamConfigured = false,
                monjaroDisplayActive = true,
                reconnectScheduled = false,
            ),
        )
        assertFalse(
            shouldReconnectForMonjaroClusterDisplay(
                monjaro = false,
                displayId = 2,
                mapEnabled = true,
                hasController = true,
                monjaroStreamConfigured = false,
            ),
        )
        assertFalse(
            shouldReconnectForMonjaroClusterDisplay(
                monjaro = true,
                displayId = 1,
                mapEnabled = true,
                hasController = true,
                monjaroStreamConfigured = false,
            ),
        )
        assertFalse(
            shouldReconnectForMonjaroClusterDisplay(
                monjaro = true,
                displayId = 2,
                mapEnabled = false,
                hasController = true,
                monjaroStreamConfigured = false,
            ),
        )
        assertFalse(
            shouldReconnectForMonjaroClusterDisplay(
                monjaro = true,
                displayId = 2,
                mapEnabled = true,
                hasController = false,
                monjaroStreamConfigured = false,
            ),
        )
        assertFalse(
            shouldReconnectForMonjaroClusterDisplay(
                monjaro = true,
                displayId = 2,
                mapEnabled = true,
                hasController = true,
                monjaroStreamConfigured = true,
            ),
        )
        assertFalse(
            shouldReconnectForMonjaroClusterDisplay(
                monjaro = true,
                displayId = 2,
                mapEnabled = true,
                hasController = true,
                monjaroStreamConfigured = false,
                monjaroDisplayActive = false,
            ),
        )
        assertFalse(
            shouldReconnectForMonjaroClusterDisplay(
                monjaro = true,
                displayId = 2,
                mapEnabled = true,
                hasController = true,
                monjaroStreamConfigured = false,
                reconnectScheduled = true,
            ),
        )
    }

    @Test fun lateMonjaroDisplay2ReconnectsOnceWhenRunningWithoutMonjaroStream() {
        ShadowBuild.setProduct("kx11_high")
        ShadowSettings.setCanDrawOverlays(true) // the map counts as enabled only with it
        val dm = activity.getSystemService(DisplayManager::class.java)
        val listener = get("clusterDisplayListener") as DisplayManager.DisplayListener
        val handler = get("mainHandler") as Handler
        dm.registerDisplayListener(listener, handler)
        try {
            // Session configured before display 2 exists gets the 1280x720 virtual fallback.
            val virtual = invoke("clusterDisplayConfig") as AirPlayDisplayConfig
            assertEquals(1280, virtual.widthPixels)
            assertEquals(720, virtual.heightPixels)
            assertFalse(get("monjaroClusterStreamConfigured") as Boolean)

            // Display 1 does not trigger a Monjaro reconnect.
            val firstId = addPlainDisplay("Secondary")
            assertEquals(1, firstId)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(get("reconnectScheduled") as Boolean)

            // Display 2 appearing triggers reconnectAfterLoss once.
            val secondId = addPlainDisplay("HDMI")
            assertEquals(2, secondId)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(get("reconnectScheduled") as Boolean)
            assertEquals(1, get("reconnectAttempts"))

            // A duplicate display 2 event does not schedule another reconnect.
            displayAdded(2)
            assertEquals(1, get("reconnectAttempts"))

            // After display 2 exists, clusterDisplayConfig produces the Monjaro 1920x720 stream and marks it configured.
            val monjaroStream = invoke("clusterDisplayConfig") as AirPlayDisplayConfig
            assertEquals(1920, monjaroStream.widthPixels)
            assertEquals(720, monjaroStream.heightPixels)
            assertTrue(get("monjaroClusterStreamConfigured") as Boolean)
        } finally {
            dm.unregisterDisplayListener(listener)
        }
    }

    @Test fun monjaroDisplay2DoesNotReconnectWhenMonjaroStreamWasAlreadyRequested() {
        ShadowBuild.setProduct("kx11_high")
        ShadowSettings.setCanDrawOverlays(true) // the map counts as enabled only with it
        assertEquals(1, addPlainDisplay("Secondary"))
        assertEquals(2, addPlainDisplay("HDMI"))

        val monjaroStream = invoke("clusterDisplayConfig") as AirPlayDisplayConfig
        assertEquals(1920, monjaroStream.widthPixels)
        assertEquals(720, monjaroStream.heightPixels)
        assertTrue(get("monjaroClusterStreamConfigured") as Boolean)

        displayAdded(2)
        assertFalse(get("reconnectScheduled") as Boolean)
        assertEquals(0, get("reconnectAttempts"))
    }

    /** The display appears while the session is still connecting; it then runs before the reconnect's delay ends. */
    @Test fun aSessionThatStartsRunningDoesNotCancelTheReconnectForTheMonjaroDisplay() {
        monjaroSessionWithoutItsStream()
        displayAdded(2)
        assertTrue(get("reconnectScheduled") as Boolean)
        report(CarPlayStatus.RunningWireless)
        passReconnectDelay()
        assertEquals(1, get("restartGeneration"))
        assertFalse(get("clusterStreamReconnectRequired") as Boolean)
    }

    @Test fun aRetryAlreadyWaitingForALossIsKeptOnceTheMonjaroDisplayAppears() {
        monjaroSessionWithoutItsStream()
        activity.javaClass.declaredMethods.single { it.name == "reconnectAfterLoss" }.apply { isAccessible = true }
            .invoke(activity, "Test loss", null, "Test loss", null)
        displayAdded(2)
        report(CarPlayStatus.RunningWireless)
        passReconnectDelay()
        assertEquals(1, get("restartGeneration"))
    }

    // #873: every other reconnect keeps leaving a recovered attempt alone.
    @Test fun aRecoveredAttemptStillCancelsAnOrdinaryRetryOnTheMonjaro() {
        monjaroSessionWithoutItsStream()
        activity.javaClass.declaredMethods.single { it.name == "reconnectAfterLoss" }.apply { isAccessible = true }
            .invoke(activity, "Test loss", null, "Test loss", null)
        report(CarPlayStatus.RunningWireless)
        passReconnectDelay()
        assertEquals(0, get("restartGeneration"))
    }

    @Test fun aRecreatedScreenKnowsWhetherTheAdoptedSessionHasTheMonjaroStream() {
        monjaroSessionWithoutItsStream()
        set("smoothVideo", false)
        for ((size, right) in listOf((1920 to 720) to true, (1440 to 540) to true, (1280 to 720) to false, null to false)) {
            `when`(controller.configuredClusterSize()).thenReturn(size)
            set("controller", null)
            set("monjaroClusterStreamConfigured", !right)
            assertEquals(true, invoke("adoptBackgroundSession"))
            assertEquals("$size", right, get("monjaroClusterStreamConfigured"))
        }
        // The display's own event on a session that has its stream must not reconnect it.
        `when`(controller.configuredClusterSize()).thenReturn(1920 to 720)
        set("controller", null)
        assertEquals(true, invoke("adoptBackgroundSession"))
        displayAdded(2)
        assertFalse(get("reconnectScheduled") as Boolean)
    }

    private fun monjaroSessionWithoutItsStream() {
        ShadowBuild.setProduct("kx11_high")
        ShadowSettings.setCanDrawOverlays(true)
        assertEquals(1280, (invoke("clusterDisplayConfig") as AirPlayDisplayConfig).widthPixels)
        assertEquals(1, addPlainDisplay("Secondary"))
        assertEquals(2, addPlainDisplay("HDMI"))
        val size = Class.forName("com.shilapi.xcertplay.CarPlayHostActivity\$DisplaySize")
        set("activeDisplaySize", size.getDeclaredConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.newInstance(800, 480))
        // The restart itself is another test's matter: its teardown never runs here.
        (get("teardownExecutor") as ExecutorService).shutdownNow()
        set("teardownExecutor", PausedExecutorService())
    }

    private fun report(status: CarPlayStatus) {
        @Suppress("UNCHECKED_CAST")
        (activity.javaClass.getDeclaredMethod("createStatusReporter", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(activity, 0) as (CarPlayStatus) -> Unit)(status)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun passReconnectDelay() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))

    @Test fun display2OnNonMonjaroCarDoesNotTriggerMonjaroReconnect() {
        val virtual = invoke("clusterDisplayConfig") as AirPlayDisplayConfig
        assertEquals(1280, virtual.widthPixels)
        assertEquals(1, addPlainDisplay("Secondary"))
        assertEquals(2, addPlainDisplay("HDMI"))

        displayAdded(2)
        assertFalse(get("reconnectScheduled") as Boolean)
    }

    private fun addPlainDisplay(name: String): Int =
        ShadowDisplayManager.addDisplay("w1920dp-h720dp-mdpi").also { id ->
            displays += id
            shadowOf(activity.getSystemService(DisplayManager::class.java).getDisplay(id)).setName(name)
        }

    private fun firstFrame() {
        rendered(session)
        listener().onVideoFrameRendered(session)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** What a report would hold of the host's lines written during [block], after redaction. */
    private fun savedLog(block: () -> Unit): String {
        val folder = Files.createTempDirectory("diplay-cluster-lines").toFile()
        try {
            val file = folder.resolve("diplay.log")
            SessionLogFile(file).use { log ->
                log.reset("header")
                set("sessionLog", log)
                block()
                set("sessionLog", null)
                assertTrue(log.awaitIdle(10_000))
            }
            return file.readText()
        } finally { folder.deleteRecursively() }
    }

    private fun airPlaySession(): AirPlaySession = mock(AirPlaySession::class.java).also { s ->
        `when`(s.hasRenderedMainFrame).thenAnswer { s in renderedMainFrames }
    }

    private fun rendered(s: AirPlaySession) {
        renderedMainFrames += s
    }

    private fun confirmAdbRoute(): AdbClusterActivity {
        ClusterActivityOutput.bind(activity, 0) { }
        val token = "01234567-89ab-cdef-0123-456789abcdef"
        ClusterActivityOutput::class.java.getDeclaredField("launchToken")
            .apply { isAccessible = true }.set(ClusterActivityOutput, token)
        ClusterActivityOutput::class.java.getDeclaredField("expectedDisplay")
            .apply { isAccessible = true }.setInt(ClusterActivityOutput, 1)
        val window = Robolectric.buildActivity(AdbClusterActivity::class.java).get()
        assertTrue(ClusterActivityOutput.confirm(window, token, 1))
        return window
    }

    private fun display(name: String = "fission_magicsentry", qualifiers: String = "w1920dp-h720dp-mdpi"): Int =
        ShadowDisplayManager.addDisplay(qualifiers, 5).also { id ->
            displays += id
            shadowOf(activity.getSystemService(DisplayManager::class.java).getDisplay(id)).apply {
                setName(name)
                setFlags(Display.FLAG_PRESENTATION)
            }
        }

    private fun displayAdded(id: Int) = (get("clusterDisplayListener") as DisplayManager.DisplayListener).onDisplayAdded(id)
    private fun listener(generation: Int = 0) = activity.javaClass
        .getDeclaredMethod("createSessionListener", Int::class.javaPrimitiveType)
        .apply { isAccessible = true }.invoke(activity, generation) as AirPlaySessionListener
    private fun invoke(name: String): Any? = activity.javaClass.getDeclaredMethod(name)
        .apply { isAccessible = true }.invoke(activity)
    private fun monitorReports(state: ClusterActivityState.Snapshot) = activity.javaClass
        .getDeclaredMethod("onClusterActivityState", ClusterActivityState.Snapshot::class.java)
        .apply { isAccessible = true }.invoke(activity, state)
    private fun invokeSurface(name: String, surface: Surface) = activity.javaClass.getDeclaredMethod(name, Surface::class.java)
        .apply { isAccessible = true }.invoke(activity, surface)
    private fun get(name: String): Any? = activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(activity)
    private fun set(name: String, value: Any?) = activity.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(activity, value)
}
