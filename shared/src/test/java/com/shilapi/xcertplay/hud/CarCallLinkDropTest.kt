package com.shilapi.xcertplay.hud

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import android.provider.Settings
import com.shilapi.xcertplay.iap2.message.Iap2Messages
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

/** Unit tests for [CarCallLinkGuard] and [CarCallLinkDrop]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CarCallLinkDropTest {
    private val phone = "44:A7:F4:3D:E9:17"
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val adapter get() = BluetoothAdapter.getDefaultAdapter()
    private val phoneDevice get() = adapter.getRemoteDevice(phone)
    private val client = FakeHeadsetClient()
    private val controller = Any()
    private val lines = mutableListOf<String>()

    /** Public stand-in for hidden BluetoothHeadsetClient so reflection reaches every member. */
    class FakeHeadsetClient : BluetoothProfile {
        val up = mutableListOf<BluetoothDevice>()
        val priorities = mutableMapOf<String, Int>()
        val calls = mutableListOf<String>()
        var currentCalls: MutableList<Any> = mutableListOf()
        var audioState: Int = 0
        var listed = true
        var bluetoothOn = true

        override fun getConnectedDevices(): List<BluetoothDevice> = if (listed) up.toList() else emptyList()
        override fun getDevicesMatchingConnectionStates(states: IntArray?): List<BluetoothDevice> = connectedDevices
        override fun getConnectionState(device: BluetoothDevice?): Int =
            if (device in up) BluetoothProfile.STATE_CONNECTED else BluetoothProfile.STATE_DISCONNECTED

        fun getPriority(device: BluetoothDevice): Int = if (bluetoothOn) priorities[device.address] ?: -1 else 0
        fun setPriority(device: BluetoothDevice, priority: Int): Boolean {
            calls += "setPriority $priority"
            if (!bluetoothOn || (priority != 0 && priority != 100)) return false
            priorities[device.address] = priority
            return true
        }
        fun connect(device: BluetoothDevice): Boolean {
            calls += "connect"
            return bluetoothOn && priorities[device.address] != 0 && up.add(device)
        }
        fun disconnect(device: BluetoothDevice): Boolean {
            calls += "disconnect"
            return bluetoothOn && up.remove(device)
        }
        fun getCurrentCalls(device: BluetoothDevice): List<Any> = currentCalls.toList()
        fun getAudioState(device: BluetoothDevice): Int = audioState
    }

    private class FakeJournal(
        var address: String? = null,
        var writable: Boolean = true,
        var held: HeldPriority? = null,
    ) : CarCallLinkJournal {
        override fun dropped(): String? = address
        override fun write(address: String?): Boolean {
            if (!writable) return false
            this.address = address
            return true
        }
        override fun held(): HeldPriority? = held
        override fun writeHeld(held: HeldPriority?): Boolean {
            if (!writable) return false
            this.held = held
            return true
        }
    }

    private class FakeLink(
        var up: List<String>? = emptyList(),
        var disconnectResult: Boolean? = true,
        var connectResult: Boolean? = true,
        var paired: Boolean? = true,
        var priorities: MutableMap<String, Int>? = mutableMapOf(),
        var setPriorityResult: Boolean? = true,
        var activeCall: Boolean = false,
        val calls: MutableList<String> = mutableListOf(),
    ) : CarCallLink {
        override fun priority(address: String): Int? = priorities?.let { it[address.uppercase()] ?: 100 }
        override fun setPriority(address: String, priority: Int): Boolean? {
            calls += "setPriority $address $priority"
            if (setPriorityResult == true &&
                priority != CarCallLinkGuard.PRIORITY_OFF && priority != CarCallLinkGuard.PRIORITY_ON) return false
            if (setPriorityResult == true) priorities?.set(address.uppercase(), priority)
            return setPriorityResult
        }
        override fun connected(): List<String>? = up
        override fun disconnect(address: String): Boolean? {
            calls += "disconnect $address"
            return disconnectResult
        }
        override fun connect(address: String): Boolean? {
            calls += "connect $address"
            return connectResult
        }
        override fun bonded(address: String): Boolean? = paired
        override fun callActive(address: String): Boolean = activeCall
    }

    @Before
    fun setUp() {
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(setOf(phoneDevice))
        offerProfile()
        client.priorities[phone] = 100
        app.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_NORMAL
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        app.getSharedPreferences("diplay_car_call_link", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(PhoneWakeHold.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        PhoneWakeHold.resetProvidersForTest()
        resetDropState()
    }

    @After
    fun tearDown() {
        resetDropState()
        PhoneWakeHold.resetProvidersForTest()
        app.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_NORMAL
        app.getSharedPreferences("diplay_car_call_link", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(PhoneWakeHold.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun resetDropState() {
        CarCallLinkDrop.resetForTest()
        BydCarPlayCall.end()
    }

    private fun offerProfile() = shadowOf(adapter).setProfileProxy(HEADSET_CLIENT, client)
    private fun idle(millis: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))

    private fun start(owner: Any = controller, enabled: Boolean = true, callsOnly: Boolean = false) {
        CarCallLinkDrop.start(app, owner, enabled, carBluetoothAudio = false, address = phone,
            stillActive = { true }, callsOnly = callsOnly) { lines += it }
        idle()
    }

    /** A call as the car's Bluetooth reports it. */
    private fun carCall(state: Int, id: Int = 1, outgoing: Boolean = false): Any =
        Class.forName("android.bluetooth.BluetoothHeadsetClientCall").getConstructor(
            BluetoothDevice::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
        ).newInstance(phoneDevice, id, state, "1", false, outgoing, false)

    /** The car's Bluetooth now has exactly [calls] and announces the last one, without naming the device. */
    private fun report(vararg calls: Any) {
        client.currentCalls = calls.toMutableList()
        app.sendBroadcast(Intent("android.bluetooth.headsetclient.profile.action.AG_CALL_CHANGED")
            .putExtra("android.bluetooth.headsetclient.extra.CALL", calls.lastOrNull() as? android.os.Parcelable))
        idle()
    }

    /** What the iPhone reports over CarPlay: 1 dialling, 2 ringing, 4 active, 0 ended. */
    private fun carPlayCall(status: Int) = BydCarPlayCall.onFrame(
        Iap2Messages.buildRaw(CarPlayCallState.CALL_STATE_UPDATE) { u8(2, status); string(4, "call") })

    private fun link(state: Int) {
        app.sendBroadcast(Intent("android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED")
            .putExtra(BluetoothDevice.EXTRA_DEVICE, phoneDevice).putExtra(BluetoothProfile.EXTRA_STATE, state))
        idle()
    }

    private val taken = listOf("setPriority 0", "disconnect")
    private val givenBack = listOf("setPriority 100", "connect")

    @Test
    fun callsOnlyKeepsTheCarsPhoneConnectedWhileNobodyCalls() {
        client.up += phoneDevice
        start(callsOnly = true)
        link(BluetoothProfile.STATE_CONNECTED)
        idle(60_000)
        assertTrue(client.calls.isEmpty())
        assertEquals(listOf(phoneDevice), client.up)
    }

    @Test
    fun callsOnlyTakesAnIncomingCallAtItsFirstRingAndGivesThePhoneBackAfterIt() {
        client.up += phoneDevice
        start(callsOnly = true)
        // The car's phone app has set its ringtone mode by the time DiPlay hears of the call.
        app.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_RINGTONE
        report(carCall(INCOMING))
        assertEquals(taken, client.calls)
        client.currentCalls.clear()
        app.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_NORMAL

        carPlayCall(2)
        idle(4_000)
        carPlayCall(4)
        idle(600_000)
        assertEquals(taken, client.calls)

        carPlayCall(0)
        idle(2_100)
        assertEquals(taken + givenBack, client.calls)
        assertEquals(listOf(phoneDevice), client.up)

        // The next call is taken again.
        report(carCall(INCOMING))
        assertEquals(taken + givenBack + taken, client.calls)
    }

    @Test
    fun callsOnlyWaitsLongEnoughWhenCarPlayDoesNotReportTheCall() {
        client.up += phoneDevice
        start(callsOnly = true)
        report(carCall(INCOMING))
        client.currentCalls.clear()
        idle(40_000)
        assertEquals(taken, client.calls)
        idle(10_000)
        assertEquals(taken + givenBack, client.calls)
    }

    @Test
    fun callsOnlyLeavesOutgoingCallsAlone() {
        client.up += phoneDevice
        start(callsOnly = true)
        for (state in listOf(DIALING, ALERTING, ACTIVE, TERMINATED)) report(carCall(state, outgoing = true))
        report()
        idle(60_000)
        assertTrue(client.calls.isEmpty())
    }

    @Test
    fun callsOnlyNeverMovesARunningCall() {
        client.up += phoneDevice
        start(callsOnly = true)
        report(carCall(ACTIVE))
        report(carCall(ACTIVE), carCall(WAITING, id = 2))
        report(Any())
        idle(60_000)
        assertTrue(client.calls.isEmpty())
    }

    @Test
    fun callsOnlyDropsALinkThatReturnsDuringTheCall() {
        client.up += phoneDevice
        start(callsOnly = true)
        report(carCall(INCOMING))
        client.currentCalls.clear()
        carPlayCall(4)
        idle(2_000)
        client.calls.clear()

        client.up += phoneDevice
        client.currentCalls += carCall(ACTIVE)
        link(BluetoothProfile.STATE_CONNECTED)
        assertTrue(client.calls.contains("disconnect"))
        assertTrue(client.up.isEmpty())
        client.currentCalls.clear()
        carPlayCall(0)
        idle(2_100)
        assertEquals(listOf(phoneDevice), client.up)
        assertEquals(100, client.priorities[phone])
    }

    /** Takes one call and ends it; the car accepts the reconnect, but the iPhone does not answer. */
    private fun callWhoseLinkStaysAway() {
        client.up += phoneDevice
        start(callsOnly = true)
        report(carCall(INCOMING))
        client.currentCalls.clear()
        carPlayCall(2)
        idle(2_000)
        carPlayCall(0)
        idle(2_100)
        assertEquals(taken + givenBack, client.calls)
        client.up.clear()
    }

    @Test
    fun callsOnlyConnectsAgainWhenTheLinkDoesNotComeBack() {
        callWhoseLinkStaysAway()
        idle(60_000)
        assertEquals(taken + givenBack + "connect", client.calls)
        assertEquals(listOf(phoneDevice), client.up)
    }

    @Test
    fun callsOnlyStillConnectsAfterTheSessionWhenTheLinkDidNotComeBackBefore() {
        callWhoseLinkStaysAway()
        stop()
        idle(20_100)
        assertEquals(taken + givenBack + "connect", client.calls)
    }

    @Test
    fun callsOnlyDoesNotReconnectInTheMiddleOfTheNextCall() {
        callWhoseLinkStaysAway()
        carPlayCall(4)
        idle(300_000)
        assertEquals(taken + givenBack, client.calls)
        carPlayCall(0)
        idle(8_100)
        assertEquals(taken + givenBack + "connect", client.calls)
    }

    @Test
    fun callsOnlyDoesNotReconnectDuringACallWhenOnlyTheDropWasNoted() {
        // The car refuses a hold on this setting, so only the drop is noted.
        client.priorities[phone] = 1000
        client.up += phoneDevice
        start(callsOnly = true)
        report(carCall(INCOMING))
        client.currentCalls.clear()
        assertEquals(listOf("disconnect"), client.calls)
        stop()
        BydCarPlayCall.end()
        start(owner = Any(), callsOnly = true)
        idle(10_000)
        carPlayCall(4)
        idle(120_000)
        assertEquals(listOf("disconnect"), client.calls)
        carPlayCall(0)
        idle(8_100)
        assertEquals(listOf("disconnect", "connect"), client.calls)
    }

    @Test
    fun callsOnlyRespectsADriverWhoDisconnectsThePhoneAfterItCameBack() {
        callWhoseLinkStaysAway()
        client.up += phoneDevice
        link(BluetoothProfile.STATE_CONNECTED)
        client.up.clear()
        link(BluetoothProfile.STATE_DISCONNECTED)
        idle(120_000)
        stop()
        idle(20_100)
        assertEquals(taken + givenBack, client.calls)
    }

    @Test
    fun callsOnlyKeepsALinkThatCameBackBeforeTheNextSession() {
        callWhoseLinkStaysAway()
        // The process ends before DiPlay saw the link again; the car connects it by itself.
        resetDropState()
        offerProfile()
        client.calls.clear()
        start(callsOnly = true)
        if (client.up.isEmpty()) client.up += phoneDevice
        link(BluetoothProfile.STATE_CONNECTED)
        idle(120_000)
        assertFalse(client.calls.contains("disconnect"))
        assertEquals(listOf(phoneDevice), client.up)
        assertEquals(100, client.priorities[phone])
    }

    @Test
    fun callsOnlyGivesBackWhatAnEarlierSessionLeftOff() {
        client.up += phoneDevice
        start()
        assertEquals(taken, client.calls)
        start(callsOnly = true)
        idle(50_000)
        assertEquals(taken + givenBack, client.calls)
    }

    @Test
    fun callsOnlyKeepsHoldingWhenCarPlayRestartsDuringTheCall() {
        client.up += phoneDevice
        start(callsOnly = true)
        report(carCall(INCOMING))
        client.currentCalls.clear()
        carPlayCall(4)
        // The session's end forgets the call, and the iPhone reports it again some time after the restart.
        stop()
        BydCarPlayCall.end()
        start(owner = Any(), callsOnly = true)
        idle(10_000)
        carPlayCall(4)
        idle(120_000)
        assertEquals(taken, client.calls)
        carPlayCall(0)
        idle(2_100)
        assertEquals(taken + givenBack, client.calls)
    }

    @Test
    fun callsOnlyGivesThePhoneBackWhenCarPlayEndsDuringTheCall() {
        client.up += phoneDevice
        start(callsOnly = true)
        report(carCall(INCOMING))
        client.currentCalls.clear()
        stop()
        idle(20_100)
        assertEquals(taken + givenBack, client.calls)
    }

    private fun stop(owner: Any = controller) {
        CarCallLinkDrop.stop(app, owner) { lines += it }
        idle()
    }

    private fun exit() {
        val teardown = Thread { CarCallLinkDrop.restoreBeforeExit(app, 60_000) }
        teardown.start()
        val deadline = System.nanoTime() + 10_000_000_000L
        while (teardown.isAlive && System.nanoTime() < deadline) {
            idle()
            teardown.join(5)
        }
        assertFalse("exit must not hang waiting for give-back", teardown.isAlive)
    }

    @Test
    fun guardNeverHoldsOrDropsDuringARunningCall() {
        val journal = FakeJournal()
        val link = FakeLink(up = listOf(phone), activeCall = true)
        val guard = CarCallLinkGuard(journal)

        val holdLine = guard.hold(link, phone)
        val dropLine = guard.drop(link, phone)

        assertTrue(guard.deferredByCall)
        assertFalse(guard.dropped)
        assertTrue(holdLine!!.contains("a call is active"))
        assertTrue(dropLine.contains("a call is active"))
        assertTrue(link.calls.isEmpty())
        assertNull(journal.held)
        assertNull(journal.address)
    }

    @Test
    fun guardHoldsDropsAndGivesBackInOrder() {
        val journal = FakeJournal()
        val link = FakeLink(up = listOf(phone), priorities = mutableMapOf(phone to 100))
        val guard = CarCallLinkGuard(journal)

        guard.hold(link, phone)
        guard.drop(link, phone)
        assertEquals(HeldPriority(phone, 100), journal.held)
        assertEquals(phone, journal.address)
        assertEquals(0, link.priorities!![phone])
        assertTrue(guard.pending())

        link.up = emptyList()
        val restored = guard.restore(link)
        assertEquals(listOf("setPriority $phone 0", "disconnect $phone", "setPriority $phone 100", "connect $phone"), link.calls)
        assertEquals(100, link.priorities!![phone])
        assertNull(journal.held)
        assertNull(journal.address)
        assertEquals("car Bluetooth calls setting given back (100); car Bluetooth calls reconnect requested", restored)
    }

    @Test
    fun guardOnlyHoldsPlainOnPriority() {
        for (carValue in listOf(-1, 1000)) {
            val journal = FakeJournal()
            val link = FakeLink(priorities = mutableMapOf(phone to carValue))
            val line = CarCallLinkGuard(journal).hold(link, phone)
            assertTrue(link.calls.isEmpty())
            assertNull(journal.held)
            assertTrue(line!!.contains("($carValue) is one an app can't give back"))
        }
    }

    @Test
    fun sessionHoldsDropsAndRestoresCallLinkAfterSessionEnds() {
        client.up += phoneDevice
        start()
        assertEquals(listOf("setPriority 0", "disconnect"), client.calls)
        stop()
        idle(19_900)
        assertEquals(0, client.priorities[phone])
        idle(200)
        assertEquals(listOf("setPriority 0", "disconnect", "setPriority 100", "connect"), client.calls)
        assertEquals(listOf(phoneDevice), client.up)
    }

    @Test
    fun runningCallDefersDropUntilCallEnds() {
        client.up += phoneDevice
        client.currentCalls += Any()
        start()
        assertTrue(client.calls.isEmpty())
        assertEquals(100, client.priorities[phone])
        assertEquals(listOf(phoneDevice), client.up)

        // Call ends: AG_CALL_CHANGED triggers the deferred hold & drop.
        client.currentCalls.clear()
        app.sendBroadcast(
            Intent("android.bluetooth.headsetclient.profile.action.AG_CALL_CHANGED")
                .putExtra(BluetoothDevice.EXTRA_DEVICE, phoneDevice),
        )
        idle(600)
        assertEquals(listOf("setPriority 0", "disconnect"), client.calls)
        assertTrue(client.up.isEmpty())
    }

    @Test
    fun activeAudioModeOrScoAudioAlsoPreventsDrop() {
        client.up += phoneDevice
        client.audioState = 2 // STATE_AUDIO_CONNECTED
        start()
        assertTrue(client.calls.isEmpty())
        client.audioState = 0

        app.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_CALL
        app.sendBroadcast(
            Intent("android.bluetooth.headsetclient.profile.action.AUDIO_STATE_CHANGED")
                .putExtra(BluetoothDevice.EXTRA_DEVICE, phoneDevice),
        )
        idle(600)
        assertTrue(client.calls.isEmpty())
    }

    @Test
    fun aLinkThatIsUpAgainClearsOnlyItsOwnNote() {
        val journal = FakeJournal()
        journal.address = "02:00:00:00:00:01"
        CarCallLinkGuard(journal).seenUp(phone)
        assertEquals("02:00:00:00:00:01", journal.address)
        journal.address = phone.lowercase()
        CarCallLinkGuard(journal).seenUp(phone)
        assertNull(journal.address)
    }

    @Test
    fun deadProcessRecoveryGivesBackHeldPriorityAndDroppedLinkOnNextOpen() {
        client.up += phoneDevice
        start()
        assertEquals(0, client.priorities[phone])
        assertTrue(client.up.isEmpty())

        // Simulate abrupt process death: in-memory state disappears, SharedPreferences journal remains.
        resetDropState()
        offerProfile()
        client.calls.clear()

        CarCallLinkDrop.restoreIfNeeded(app)
        idle(20_100)

        assertEquals(listOf("setPriority 100", "connect"), client.calls)
        assertEquals(100, client.priorities[phone])
        assertEquals(listOf(phoneDevice), client.up)
    }

    @Test
    fun exitingAndSwipingDiPlayAwayGiveEverythingBackImmediately() {
        client.up += phoneDevice
        start()
        exit()
        assertEquals(100, client.priorities[phone])
        assertEquals(listOf(phoneDevice), client.up)

        client.calls.clear()
        start()
        CarCallLinkDrop.restoreNow(app)
        assertEquals(100, client.priorities[phone])
        assertEquals(listOf(phoneDevice), client.up)
    }

    @Test
    fun exemptionsCoverAllHeadsetClientHiddenMembers() {
        val members = CarCallLinkDrop.HIDDEN_API_EXEMPTIONS.toList()
        assertTrue(members.all { it.startsWith("Landroid/bluetooth/BluetoothHeadsetClient") && it.contains(";->") && it.contains("(") })
        assertTrue(members.any { "BluetoothHeadsetClientCall;->getState(" in it })
        assertTrue(members.any { "->connect(" in it })
        assertTrue(members.any { "->disconnect(" in it })
        assertTrue(members.any { "->getPriority(" in it })
        assertTrue(members.any { "->setPriority(" in it })
        assertTrue(members.any { "->getCurrentCalls(" in it })
        assertTrue(members.any { "->getAudioState(" in it })
    }

    @Test
    fun nonNormalAudioModePostponesDropLogsOnceAndRetriesUntilNormalWithoutBluetoothEvents() {
        client.up += phoneDevice
        val audioManager = app.getSystemService(AudioManager::class.java)
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

        start()
        assertTrue(client.calls.isEmpty())
        assertEquals(100, client.priorities[phone])
        assertEquals(listOf(phoneDevice), client.up)
        assertEquals(1, lines.size)
        assertTrue(lines.single().contains("a call is active"))

        // While the mode stays non-normal, polling retries every 2 s without repeating the postponement log.
        idle(6_000)
        assertTrue(client.calls.isEmpty())
        assertEquals(listOf(phoneDevice), client.up)
        assertEquals(3, CarCallLinkDrop.callPollRuns)
        assertEquals(1, lines.size)

        // Mode returns to normal with no Bluetooth broadcast at all: the next poll holds and drops the link.
        audioManager.mode = AudioManager.MODE_NORMAL
        idle(2_000)
        assertEquals(4, CarCallLinkDrop.callPollRuns)
        assertEquals(listOf("setPriority 0", "disconnect"), client.calls)
        assertEquals(0, client.priorities[phone])
        assertTrue(client.up.isEmpty())

        // Polling stops once the drop succeeds.
        idle(10_000)
        assertEquals(4, CarCallLinkDrop.callPollRuns)
    }

    @Test
    fun stopCancelsDeferredCallPolling() {
        client.up += phoneDevice
        val audioManager = app.getSystemService(AudioManager::class.java)
        audioManager.mode = AudioManager.MODE_IN_CALL

        start()
        idle(2_000)
        assertEquals(1, CarCallLinkDrop.callPollRuns)

        stop()
        audioManager.mode = AudioManager.MODE_NORMAL
        idle(10_000)
        assertEquals(1, CarCallLinkDrop.callPollRuns)
        assertTrue(client.calls.isEmpty())
    }

    @Test
    fun callingStartTwiceRunsOnlyOneCallPollLoopAndLogsPostponementOnce() {
        client.up += phoneDevice
        app.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_CALL

        start()
        start()
        idle(500)
        assertEquals(0, CarCallLinkDrop.callPollRuns)
        assertEquals(1, lines.size)

        // One poll loop runs once every 2 s (3 runs in 6 s), never two overlapping loops.
        idle(6_000)
        assertEquals(3, CarCallLinkDrop.callPollRuns)
        assertEquals(1, lines.size)

        // A replacement owner also replaces the loop rather than adding a second one.
        start(owner = Any())
        idle(6_000)
        assertEquals(6, CarCallLinkDrop.callPollRuns)
    }

    @Test
    fun disabledStartClearsDriverWakeHold() {
        PhoneWakeHold.driverEnded(app)
        assertTrue(PhoneWakeHold.holdsWake(app))

        start(enabled = false)

        assertFalse(PhoneWakeHold.holdsWake(app))
    }

    @Test
    fun stopThenDelayedGiveBackMarksWakeHold() {
        client.up += phoneDevice
        start()
        assertFalse(PhoneWakeHold.holdsWake(app))

        stop()
        idle(19_900)
        assertFalse(PhoneWakeHold.holdsWake(app))

        idle(200)
        assertEquals(listOf("setPriority 0", "disconnect", "setPriority 100", "connect"), client.calls)
        assertTrue(PhoneWakeHold.holdsWake(app))

        idle(59_800)
        assertTrue(PhoneWakeHold.holdsWake(app))
        idle(200)
        assertFalse(PhoneWakeHold.holdsWake(app))
    }

    private companion object {
        const val HEADSET_CLIENT = 16
        const val ACTIVE = 0
        const val DIALING = 2
        const val ALERTING = 3
        const val INCOMING = 4
        const val WAITING = 5
        const val TERMINATED = 7
    }
}
