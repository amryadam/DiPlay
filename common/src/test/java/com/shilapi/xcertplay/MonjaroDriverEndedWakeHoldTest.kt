package com.shilapi.xcertplay

import android.app.AlertDialog
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import com.shilapi.xcertplay.hud.PhoneWakeHold
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowProcess
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class MonjaroDriverEndedWakeHoldTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var homeController: ActivityController<DiPlayActivity>? = null
    private val hosts = mutableListOf<CarPlayHostActivity>()

    @Before
    fun setUp() {
        PhoneWakeHold.sessionStarted(app)
        CarPlayBackgroundSession.clear()
        ShadowProcess.clearKilledProcesses()
    }

    @After
    fun tearDown() {
        homeController?.pause()?.stop()?.destroy()
        homeController = null
        for (host in hosts) {
            (ReflectionHelpers.getField<AtomicBoolean>(host, "shuttingDown")).set(true)
            ReflectionHelpers.getField<Handler>(host, "mainHandler").removeCallbacksAndMessages(null)
            for (name in listOf("teardownExecutor", "airPlayCommandExecutor", "iconExecutor")) {
                ReflectionHelpers.getField<ExecutorService>(host, name).shutdownNow()
            }
        }
        hosts.clear()
        CarPlayBackgroundSession.clear()
        PhoneWakeHold.sessionStarted(app)
        ShadowProcess.clearKilledProcesses()
    }

    @Test
    fun homeDisconnectButtonRecordsDriverEndedBeforeStoppingSession() {
        var stopCalled = false
        var heldBeforeStop = false
        val stop: ((() -> Unit) -> Unit) = { completion ->
            stopCalled = true
            heldBeforeStop = PhoneWakeHold.holdsWake(app)
            CarPlayBackgroundSession.clear()
            completion()
        }
        ReflectionHelpers.setField(CarPlayBackgroundSession, "stopAction", stop)

        homeController = Robolectric.buildActivity(
            DiPlayActivity::class.java,
            Intent(app, DiPlayActivity::class.java).putExtra("page", "home"),
        ).setup()
        val activity = requireNotNull(homeController).get()
        shadowOf(Looper.getMainLooper()).idle()

        val disconnect = ReflectionHelpers.getField<Button?>(activity, "disconnectButton")
        assertNotNull(disconnect)
        assertTrue(disconnect!!.visibility == View.VISIBLE)
        assertFalse(PhoneWakeHold.holdsWake(app))

        disconnect.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Disconnect button must invoke CarPlayBackgroundSession.stop", stopCalled)
        assertTrue("PhoneWakeHold.driverEnded must run before CarPlayBackgroundSession.stop", heldBeforeStop)
        assertTrue(PhoneWakeHold.holdsWake(app))
    }

    @Test
    fun hostExitApplicationRecordsDriverEndedAfterShuttingDownCheckAndBeforeShutdown() {
        val host = newHost()
        assertFalse(PhoneWakeHold.holdsWake(app))

        // Already shutting down: must return early without touching PhoneWakeHold.
        ReflectionHelpers.getField<AtomicBoolean>(host, "shuttingDown").set(true)
        invoke(host, "exitApplication")
        assertFalse(PhoneWakeHold.holdsWake(app))

        // Real exit: driverEnded must be recorded immediately, before teardown executes.
        ReflectionHelpers.getField<AtomicBoolean>(host, "shuttingDown").set(false)
        invoke(host, "exitApplication")

        assertTrue(PhoneWakeHold.holdsWake(app))
        assertTrue(ReflectionHelpers.getField<AtomicBoolean>(host, "shuttingDown").get())
    }

    @Test
    fun exitGestureConfirmationRoutesThroughExitApplicationAndHoldsWake() {
        val host = newHost()
        host.setTheme(android.R.style.Theme_Material_NoActionBar)
        assertFalse(PhoneWakeHold.holdsWake(app))

        CarPlayHostActivity::class.java
            .getDeclaredMethod("runMonjaroGestureAction", GestureAction::class.java)
            .apply { isAccessible = true }
            .invoke(host, GestureAction.EXIT)
        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(PhoneWakeHold.holdsWake(app))
        assertTrue(ReflectionHelpers.getField<AtomicBoolean>(host, "shuttingDown").get())
    }

    @Test
    fun reconnectDoesNotMarkDriverEndedWakeHold() {
        val host = newHost()
        ReflectionHelpers.setField(CarPlayBackgroundSession, "owner", host)
        assertFalse(PhoneWakeHold.holdsWake(app))

        CarPlayHostActivity::class.java
            .getDeclaredMethod("restartCarPlay", String::class.java)
            .apply { isAccessible = true }
            .invoke(host, "Test reconnect")

        assertFalse(PhoneWakeHold.holdsWake(app))
    }

    private fun newHost(): CarPlayHostActivity =
        Robolectric.buildActivity(CarPlayHostActivity::class.java).get().also { host ->
            hosts += host
            ReflectionHelpers.getField<ExecutorService>(host, "teardownExecutor").shutdownNow()
            ReflectionHelpers.setField(host, "teardownExecutor", PausedExecutorService())
        }

    private fun invoke(host: CarPlayHostActivity, method: String) {
        CarPlayHostActivity::class.java.getDeclaredMethod(method).apply { isAccessible = true }.invoke(host)
    }
}
