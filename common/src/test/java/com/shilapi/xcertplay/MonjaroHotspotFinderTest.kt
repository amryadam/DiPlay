package com.shilapi.xcertplay

import android.os.Looper
import com.shilapi.xcertplay.glance.CarPlayGlance
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBuild
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class MonjaroHotspotFinderTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val realJoined = MonjaroHotspotFinder.joined
    private val realSearch = MonjaroHotspotFinder.search
    private var joined = false
    private var searches = 0

    @Before fun setUp() {
        ShadowBuild.setProduct("kx11_high")
        CarPlayGlance.setConnected(false)
        MonjaroHotspotFinder.joined = { joined }
        MonjaroHotspotFinder.search = { searches += 1; true }
    }

    @After fun tearDown() {
        MonjaroHotspotFinder.release()
        CarPlayGlance.setConnected(false)
        MonjaroHotspotFinder.joined = realJoined
        MonjaroHotspotFinder.search = realSearch
        ShadowBuild.setProduct("robolectric")
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun connect(on: Boolean) {
        CarPlayGlance.setConnected(on)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun pass(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))

    @Test fun searchesAgainUntilTheCarJoins() {
        MonjaroHotspotFinder.attach(app)
        pass(60_000)
        assertEquals(0, searches)
        connect(true)
        pass(MonjaroHotspotFinder.FIRST_MS)
        assertEquals(1, searches)
        pass(MonjaroHotspotFinder.INTERVAL_MS * 3)
        assertEquals(4, searches)
        joined = true
        pass(MonjaroHotspotFinder.INTERVAL_MS * 5)
        assertEquals(4, searches)
    }

    @Test fun givesUpAfterTheLastSearchAndStartsAgainOnTheNextConnection() {
        MonjaroHotspotFinder.attach(app)
        connect(true)
        pass(MonjaroHotspotFinder.INTERVAL_MS * (MonjaroHotspotFinder.SEARCHES + 10))
        assertEquals(MonjaroHotspotFinder.SEARCHES, searches)
        connect(false)
        connect(true)
        pass(MonjaroHotspotFinder.FIRST_MS)
        assertEquals(MonjaroHotspotFinder.SEARCHES + 1, searches)
    }

    @Test fun stopsWhenCarPlayEndsAndStaysOffWhileSearchingIsPaused() {
        MonjaroHotspotFinder.attach(app)
        connect(true)
        pass(MonjaroHotspotFinder.FIRST_MS)
        connect(false)
        pass(MonjaroHotspotFinder.INTERVAL_MS * 3)
        assertEquals(1, searches)

        AirPlayPersistence.saveWifiDirectScanPause(app, true)
        connect(true)
        pass(MonjaroHotspotFinder.INTERVAL_MS * 3)
        assertEquals(1, searches)
    }
}
