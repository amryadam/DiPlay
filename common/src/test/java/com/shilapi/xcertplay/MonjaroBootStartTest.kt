package com.shilapi.xcertplay

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MonjaroBootStartTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val userManager get() = app.getSystemService(UserManager::class.java)

    @Before
    fun setUp() {
        shadowOf(userManager).setUserUnlocked(true)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        app.getSharedPreferences("diplay_startup_diagnostics", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("diplay", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("diplay_car_music_link", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("diplay_car_call_link", Context.MODE_PRIVATE).edit().clear().commit()
        MonjaroBootStart.resetForTest(app)
    }

    @After
    fun tearDown() {
        app.getSharedPreferences("diplay_car_music_link", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("diplay_car_call_link", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(userManager).setUserUnlocked(true)
        MonjaroBootStart.resetForTest(app)
    }

    /** Public stand-in for hidden BluetoothA2dpSink so reflection reaches every member. */
    class BootMusicSink : BluetoothProfile {
        val up = mutableListOf<BluetoothDevice>()
        val priorities = mutableMapOf<String, Int>()
        val calls = mutableListOf<String>()

        override fun getConnectedDevices(): List<BluetoothDevice> = up.toList()
        override fun getDevicesMatchingConnectionStates(states: IntArray?): List<BluetoothDevice> = connectedDevices
        override fun getConnectionState(device: BluetoothDevice?): Int =
            if (device in up) BluetoothProfile.STATE_CONNECTED else BluetoothProfile.STATE_DISCONNECTED

        fun getPriority(device: BluetoothDevice): Int = priorities[device.address] ?: -1
        fun setPriority(device: BluetoothDevice, priority: Int): Boolean {
            calls += "setPriority $priority"
            priorities[device.address] = priority
            return true
        }
        fun connect(device: BluetoothDevice): Boolean {
            calls += "connect"
            return priorities[device.address] != 0 && up.add(device)
        }
        fun disconnect(device: BluetoothDevice): Boolean {
            calls += "disconnect"
            return up.remove(device)
        }
    }

    private fun trackingContext(onStart: (Intent) -> Unit): ContextWrapper = object : ContextWrapper(app) {
        override fun startActivity(intent: Intent) = onStart(intent)
        override fun getApplicationContext(): Context = this
    }

    @Test
    fun pureAccessibilityWindowAndBootCountRules() {
        assertTrue(MonjaroBootStart.shouldTriggerFromAccessibility(monjaro = true, elapsedRealtimeMs = 0L))
        assertTrue(
            MonjaroBootStart.shouldTriggerFromAccessibility(
                monjaro = true,
                elapsedRealtimeMs = MonjaroBootStart.ACCESSIBILITY_BOOT_MILLIS - 1L,
            ),
        )
        assertFalse(
            MonjaroBootStart.shouldTriggerFromAccessibility(
                monjaro = true,
                elapsedRealtimeMs = MonjaroBootStart.ACCESSIBILITY_BOOT_MILLIS,
            ),
        )
        assertFalse(MonjaroBootStart.shouldTriggerFromAccessibility(monjaro = false, elapsedRealtimeMs = 1_000L))

        assertTrue(MonjaroBootStart.alreadyLaunchedThisBoot(7, 7, "p2", "p1"))
        assertFalse(MonjaroBootStart.alreadyLaunchedThisBoot(8, 7, "p1", "p1"))
        assertTrue(MonjaroBootStart.alreadyLaunchedThisBoot(-1, -1, "p1", "p1"))
        assertFalse(MonjaroBootStart.alreadyLaunchedThisBoot(-1, -1, "p2", "p1"))
    }

    @Test
    fun startWithCarStaysOffByDefaultAndDisabledSettingNeverLaunches() {
        assertFalse(AirPlayPersistence.loadAutoStartOnBoot(app))
        var launches = 0
        val context = trackingContext { launches++ }

        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        MonjaroBootStart.onLockedBootCompleted(BootReceiver(), context, monjaro = true)
        MonjaroBootStart.onWheelKeyServiceConnected(context, monjaro = true, elapsedRealtimeMs = 10_000L)

        assertEquals(0, launches)
    }

    @Test
    fun nonMonjaroIgnoresLockedBootAndAccessibilityPaths() {
        AirPlayPersistence.saveAutoStartOnBoot(app, true)
        var launches = 0
        val context = trackingContext { launches++ }

        // Direct BootReceiver call (MonjaroHeadUnit.detected is false in unit tests).
        BootReceiver().onReceive(context, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        MonjaroBootStart.onLockedBootCompleted(BootReceiver(), context, monjaro = false)
        MonjaroBootStart.onWheelKeyServiceConnected(context, monjaro = false, elapsedRealtimeMs = 10_000L)

        assertEquals(0, launches)

        // Plain BOOT_COMPLETED still works on every car.
        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(1, launches)
    }

    @Test
    fun lockedBootWaitsForUnlockAndDoesNotTouchCredentialProtectedStorageBeforeUnlock() {
        AirPlayPersistence.saveAutoStartOnBoot(app, true)
        shadowOf(userManager).setUserUnlocked(false)
        var launches = 0
        var prefsReadWhileLocked = false
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) { launches++ }
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                if (!userManager.isUserUnlocked) {
                    prefsReadWhileLocked = true
                    throw IllegalStateException("Credential-protected storage read before user unlock")
                }
                return super.getSharedPreferences(name, mode)
            }
        }

        // Accessibility path before unlock must also avoid CE storage.
        MonjaroBootStart.onWheelKeyServiceConnected(context, monjaro = true, elapsedRealtimeMs = 10_000L)
        MonjaroBootStart.onLockedBootCompleted(BootReceiver(), context, monjaro = true)

        assertFalse(prefsReadWhileLocked)
        assertEquals(0, launches)

        // Once the user unlocks, the registered unlock receiver opens DiPlay once.
        shadowOf(userManager).setUserUnlocked(true)
        app.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, launches)

        // Subsequent paths in the same boot do not open DiPlay a second time.
        MonjaroBootStart.launchAfterBoot(context, monjaro = true) // BOOT_COMPLETED on a KX11
        MonjaroBootStart.onWheelKeyServiceConnected(context, monjaro = true, elapsedRealtimeMs = 20_000L)
        assertEquals(1, launches)
    }

    @Test
    fun wheelKeyServiceStartsWithinThreeMinutesOnceOnlyPerBoot() {
        AirPlayPersistence.saveAutoStartOnBoot(app, true)
        var launches = 0
        val context = trackingContext { launches++ }

        // Outside the 3-minute boot window: ignored.
        MonjaroBootStart.onWheelKeyServiceConnected(
            context,
            monjaro = true,
            elapsedRealtimeMs = MonjaroBootStart.ACCESSIBILITY_BOOT_MILLIS,
        )
        assertEquals(0, launches)

        // Inside the window: launches once, and later BOOT_COMPLETED / LOCKED_BOOT_COMPLETED stay silent.
        MonjaroBootStart.onWheelKeyServiceConnected(context, monjaro = true, elapsedRealtimeMs = 60_000L)
        assertEquals(1, launches)
        MonjaroBootStart.onWheelKeyServiceConnected(context, monjaro = true, elapsedRealtimeMs = 65_000L)
        MonjaroBootStart.onLockedBootCompleted(BootReceiver(), context, monjaro = true)
        MonjaroBootStart.launchAfterBoot(context, monjaro = true) // BOOT_COMPLETED on a KX11
        assertEquals(1, launches)

        // Even after a process restart during the same boot, BOOT_COUNT keeps it to once per boot.
        MonjaroBootStart.processToken = "restarted-process"
        MonjaroBootStart.onWheelKeyServiceConnected(context, monjaro = true, elapsedRealtimeMs = 70_000L)
        assertEquals(1, launches)

        // Next boot: BOOT_COUNT advances, so startup runs again.
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 8)
        MonjaroBootStart.onWheelKeyServiceConnected(context, monjaro = true, elapsedRealtimeMs = 15_000L)
        assertEquals(2, launches)
    }

    @Test
    fun bluetoothWakeDefaultsOnOnlyOnMonjaroAfterPhoneChosenAndExplicitChoiceWins() {
        // Pure policy checks.
        assertFalse(DiPlayPreferences.connectOnPhoneBluetoothDefault(false, false, hasPhone = false, monjaro = false))
        assertFalse(DiPlayPreferences.connectOnPhoneBluetoothDefault(false, false, hasPhone = true, monjaro = false))
        assertFalse(DiPlayPreferences.connectOnPhoneBluetoothDefault(false, false, hasPhone = false, monjaro = true))
        assertTrue(DiPlayPreferences.connectOnPhoneBluetoothDefault(false, false, hasPhone = true, monjaro = true))
        assertFalse(DiPlayPreferences.connectOnPhoneBluetoothDefault(true, false, hasPhone = true, monjaro = true))
        assertTrue(DiPlayPreferences.connectOnPhoneBluetoothDefault(true, true, hasPhone = false, monjaro = false))

        // SharedPreferences integration.
        assertFalse(DiPlayPreferences.connectOnPhoneBluetooth(app, monjaro = true))
        assertFalse(DiPlayPreferences.connectOnPhoneBluetooth(app, monjaro = false))

        DiPlayPreferences.savePhone(app, "12:34:56:78:9A:BC", "iPhone")
        assertTrue(DiPlayPreferences.connectOnPhoneBluetooth(app, monjaro = true))
        assertFalse(DiPlayPreferences.connectOnPhoneBluetooth(app, monjaro = false))

        DiPlayPreferences.saveConnectOnPhoneBluetooth(app, false)
        assertFalse(DiPlayPreferences.connectOnPhoneBluetooth(app, monjaro = true))

        DiPlayPreferences.saveConnectOnPhoneBluetooth(app, true)
        assertTrue(DiPlayPreferences.connectOnPhoneBluetooth(app, monjaro = false))
    }

    @Test
    fun pendingMusicLinkRestoreNoteIsHandledAtBootOnMonjaroWithStartWithCarOffAndNotOnOtherCars() {
        assertFalse(AirPlayPersistence.loadAutoStartOnBoot(app))
        val phoneAddress = "44:A7:F4:3D:E9:17"
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val phoneDevice = adapter.getRemoteDevice(phoneAddress)
        val sink = BootMusicSink().apply { priorities[phoneAddress] = 0 }
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(setOf(phoneDevice))
        shadowOf(adapter).setProfileProxy(11, sink) // BluetoothProfile.A2DP_SINK

        val musicPrefs = app.getSharedPreferences("diplay_car_music_link", Context.MODE_PRIVATE)
        musicPrefs.edit()
            .putString("held_address", phoneAddress)
            .putInt("held_priority", 100)
            .putString("dropped_address", phoneAddress)
            .commit()

        var launches = 0
        val context = trackingContext { launches++ }

        // Other head units leave the pending music-link restore note alone at boot.
        MonjaroBootStart.launchAfterBoot(context, monjaro = false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(25))
        assertEquals(0, launches)
        assertTrue(sink.calls.isEmpty())
        assertEquals(0, sink.priorities[phoneAddress])
        assertEquals(phoneAddress, musicPrefs.getString("held_address", null))
        assertEquals(phoneAddress, musicPrefs.getString("dropped_address", null))

        // On the KX11, boot restores the car's music link even with "Start with the car" off.
        MonjaroBootStart.launchAfterBoot(context, monjaro = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertEquals(0, launches)
        assertEquals(listOf("setPriority 100", "connect"), sink.calls)
        assertEquals(100, sink.priorities[phoneAddress])
        assertEquals(listOf(phoneDevice), sink.up)
        assertNull(musicPrefs.getString("held_address", null))
        assertNull(musicPrefs.getString("dropped_address", null))
    }

    @Test
    fun theBootBroadcastIsFinishedInTimeWhileTheUnlockIsStillAwaited() {
        AirPlayPersistence.saveAutoStartOnBoot(app, true)
        shadowOf(userManager).setUserUnlocked(false)
        var launches = 0
        val context = trackingContext { launches++ }
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(received: Context, intent: Intent) =
                MonjaroBootStart.onLockedBootCompleted(this, context, monjaro = true)
        }
        app.registerReceiver(receiver, android.content.IntentFilter("test.LOCKED_BOOT"))
        try {
            app.sendBroadcast(Intent("test.LOCKED_BOOT"))
            shadowOf(Looper.getMainLooper()).idle()
            val broadcast = shadowOf(shadowOf(receiver).originalPendingResult).future
            assertTrue(shadowOf(receiver).wentAsync())
            assertFalse(broadcast.isDone)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MonjaroBootStart.BROADCAST_HOLD_MILLIS))
            assertTrue(broadcast.isDone)
            assertEquals(0, launches)

            // The driver unlocks later: DiPlay still opens, and the broadcast is not finished twice.
            shadowOf(userManager).setUserUnlocked(true)
            app.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, launches)
        } finally {
            app.unregisterReceiver(receiver)
        }
    }
}
