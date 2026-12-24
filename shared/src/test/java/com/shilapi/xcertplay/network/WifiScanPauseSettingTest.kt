package com.shilapi.xcertplay.network

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class WifiScanPauseSettingTest {
    private val prefs get() = RuntimeEnvironment.getApplication().getSharedPreferences("scan-pause", Context.MODE_PRIVATE)

    @Before fun clear() { prefs.edit().clear().commit() }

    @Test fun onlyTheMonjaroHotspotLeavesTheCarSearchingByDefault() {
        assertFalse(WifiScanPauseSetting.enabled(prefs, carHotspot = true, monjaro = true))
        assertTrue(WifiScanPauseSetting.enabled(prefs, carHotspot = false, monjaro = true))
        assertTrue(WifiScanPauseSetting.enabled(prefs, carHotspot = true, monjaro = false))
        assertTrue(WifiScanPauseSetting.enabled(prefs, carHotspot = false, monjaro = false))
    }

    @Test fun aStoredChoiceWinsEverywhere() {
        for (choice in listOf(true, false)) {
            prefs.edit().putBoolean(WifiScanPauseSetting.KEY, choice).commit()
            for (monjaro in listOf(true, false)) for (carHotspot in listOf(true, false)) {
                assertTrue(WifiScanPauseSetting.enabled(prefs, carHotspot, monjaro) == choice)
            }
        }
    }
}
