package com.shilapi.xcertplay

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.SystemClock
import com.shilapi.xcertplay.hud.PhoneWakeHold
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PhoneBluetoothReceiverTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val selected = "12:34:56:78:9A:BC"

    @Before fun reset() {
        DiPlayPreferences.saveConnectOnPhoneBluetooth(app, false)
        app.getSharedPreferences("diplay_phone_wake", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("diplay_phone_wake_diagnostics", Context.MODE_PRIVATE).edit().clear().commit()
        CarPlayBackgroundSession.clear()
        PhoneWakeHold.sessionStarted(app)
        // Saved in lowercase on purpose: the receiver must match the (always uppercase) device
        // address case-insensitively; Robolectric refuses to build a lowercase remote device.
        DiPlayPreferences.savePhone(app, selected.lowercase(), "iPhone")
    }

    @After fun tearDown() {
        PhoneWakeHold.sessionStarted(app)
    }

    private fun event(address: String, action: String = BluetoothDevice.ACTION_ACL_CONNECTED): Intent {
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
        return Intent(action)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
    }

    @Test fun onlySelectedPhoneWithOptInLaunchesOnce() {
        val launches = mutableListOf<Intent>()
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) { launches += intent }
        }
        val receiver = PhoneBluetoothReceiver()
        receiver.onReceive(context, event(selected))
        assertTrue(launches.isEmpty())
        DiPlayPreferences.saveConnectOnPhoneBluetooth(app, true)
        receiver.onReceive(context, event("AA:BB:CC:DD:EE:FF"))
        assertTrue(launches.isEmpty())
        receiver.onReceive(context, event(selected))
        receiver.onReceive(context, event(selected))
        assertEquals(1, launches.size)
        assertEquals(DiPlayActivity::class.java.name, launches.single().component?.className)
        assertEquals(PhoneBluetoothReceiver.launchToken, launches.single().getStringExtra(PhoneBluetoothReceiver.EXTRA_AUTO_CONNECT))
        assertTrue(PhoneWakeDiagnostics.report(app).contains("result=startActivity-returned"))
    }

    @Test fun savedElapsedTimeFromAnotherBootDoesNotSuppressTheFirstConnection() {
        DiPlayPreferences.saveConnectOnPhoneBluetooth(app, true)
        // This is indistinguishable from a recent launch if the receiver only compares clocks.
        app.getSharedPreferences("diplay_phone_wake", Context.MODE_PRIVATE).edit()
            .putLong("last_launch_elapsed", SystemClock.elapsedRealtime())
            .putString("launch_process", "previous-process")
            .commit()
        val launches = mutableListOf<Intent>()
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) { launches += intent }
        }
        PhoneBluetoothReceiver().onReceive(context, event(selected))
        PhoneBluetoothReceiver().onReceive(context, event(selected))
        assertEquals(1, launches.size)
    }

    @Test fun failedLaunchAllowsTheNextMatchingEventToRetryImmediately() {
        DiPlayPreferences.saveConnectOnPhoneBluetooth(app, true)
        var attempts = 0
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                if (++attempts == 1) throw SecurityException("Background launch rejected")
            }
        }
        PhoneBluetoothReceiver().onReceive(context, event(selected))
        assertTrue(PhoneWakeDiagnostics.report(app).contains("result=failed"))
        PhoneBluetoothReceiver().onReceive(context, event(selected))
        assertEquals(2, attempts)
        assertTrue(PhoneWakeDiagnostics.report(app).contains("result=startActivity-returned"))
    }

    @Test fun monjaroWakeHoldSuppressesLaunchWithoutWritingDedupeThenOpensAfterHold() {
        DiPlayPreferences.saveConnectOnPhoneBluetooth(app, true)
        val launches = mutableListOf<Intent>()
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) { launches += intent }
        }
        val receiver = PhoneBluetoothReceiver(monjaro = true)
        val wakePrefs = app.getSharedPreferences("diplay_phone_wake", Context.MODE_PRIVATE)

        PhoneWakeHold.driverEnded(app)
        assertTrue(PhoneWakeHold.holdsWake(app))

        // Arrive 5 s before the 2-minute hold ends — inside the 15 s dedupe window of the post-hold event.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(115))
        receiver.onReceive(context, event(selected))

        assertTrue(launches.isEmpty())
        assertFalse(wakePrefs.contains("last_launch_elapsed"))
        assertFalse(wakePrefs.contains("launch_process"))
        assertTrue(PhoneWakeDiagnostics.report(app).contains("result=held"))

        // Right after the hold expires (5 s later), a real connection is not deduped and opens DiPlay.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        assertFalse(PhoneWakeHold.holdsWake(app))
        receiver.onReceive(context, event(selected))

        assertEquals(1, launches.size)
        assertEquals(DiPlayActivity::class.java.name, launches.single().component?.className)
        assertTrue(PhoneWakeDiagnostics.report(app).contains("result=startActivity-returned"))
    }

    @Test fun aPhoneThatLeftAndCameBackOpensDiPlayDuringTheHoldButTheGiveBackDoesNot() {
        DiPlayPreferences.saveConnectOnPhoneBluetooth(app, true)
        val launches = mutableListOf<Intent>()
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) { launches += intent }
        }
        val receiver = PhoneBluetoothReceiver(monjaro = true)
        fun disconnect(address: String) = receiver.onReceive(context, event(address, BluetoothDevice.ACTION_ACL_DISCONNECTED))
        fun pass(seconds: Long) = ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))

        // Disconnect pressed; the driver stays. The give-back raises a connection.
        PhoneWakeHold.driverEnded(app)
        pass(20)
        PhoneWakeHold.linkGiveBack(app)
        pass(2)
        receiver.onReceive(context, event(selected))
        assertTrue(launches.isEmpty())

        // Another phone coming and going says nothing about the selected one.
        pass(15)
        disconnect("AA:BB:CC:DD:EE:FF")
        pass(12)
        receiver.onReceive(context, event(selected))
        assertTrue(launches.isEmpty())

        // The driver leaves with the phone and comes back, still within the hold.
        disconnect(selected)
        pass(20)
        assertTrue(PhoneWakeHold.holdsWake(app))
        assertTrue(launches.isEmpty())
        receiver.onReceive(context, event(selected))
        assertEquals(1, launches.size)
    }

    @Test fun theMobileAppReceivesBothLinkEventsAndOtherCarsIgnoreTheDisconnect() {
        PhoneWakeHold.driverEnded(app)
        val before = app.getSharedPreferences("diplay_phone_wake_hold", Context.MODE_PRIVATE).all.toMap()
        DiPlayPreferences.saveConnectOnPhoneBluetooth(app, true)
        PhoneBluetoothReceiver(monjaro = false)
            .onReceive(app, event(selected, BluetoothDevice.ACTION_ACL_DISCONNECTED))
        assertEquals(before, app.getSharedPreferences("diplay_phone_wake_hold", Context.MODE_PRIVATE).all.toMap())

        val manifest = java.io.File("../mobile/src/main/AndroidManifest.xml").readText()
        val receiver = manifest.substringAfter("xcertplay.PhoneBluetoothReceiver").substringBefore("</receiver>")
        assertTrue(receiver.contains("android.bluetooth.device.action.ACL_CONNECTED"))
        assertTrue(receiver.contains("android.bluetooth.device.action.ACL_DISCONNECTED"))
    }

    @Test fun otherCarsIgnoreWakeHold() {
        DiPlayPreferences.saveConnectOnPhoneBluetooth(app, true)
        val launches = mutableListOf<Intent>()
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) { launches += intent }
        }
        PhoneWakeHold.driverEnded(app)
        assertTrue(PhoneWakeHold.holdsWake(app))

        PhoneBluetoothReceiver(monjaro = false).onReceive(context, event(selected))

        assertEquals(1, launches.size)
        assertEquals(DiPlayActivity::class.java.name, launches.single().component?.className)
    }
}
