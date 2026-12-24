package com.shilapi.xcertplay

import android.content.Context
import com.shilapi.xcertplay.network.CarHotspotConfigRead
import com.shilapi.xcertplay.network.CarHotspotSavedCredentials
import com.shilapi.xcertplay.network.CarHotspotSettings
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarHotspotSyncTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("diplay_car_hotspot", Context.MODE_PRIVATE).edit().clear().commit()
        resetBuild()
    }

    @After
    fun tearDown() {
        resetBuild()
    }

    private fun resetBuild() {
        ShadowBuild.setProduct("robolectric")
        ShadowBuild.setDevice("robolectric")
        ShadowBuild.setModel("robolectric")
    }

    @Test
    fun differsRejectsInvalidCredentialsAndAcceptsValidChanges() {
        assertFalse(CarHotspotSync.differs(null, "", "", ManualHotspotSecurity.OPEN))
        assertFalse(CarHotspotSync.differs(
            CarHotspotSavedCredentials("", "12345678", ManualHotspotSecurity.WPA2),
            "Old", "87654321", ManualHotspotSecurity.WPA2,
        ))
        assertFalse(CarHotspotSync.differs(
            CarHotspotSavedCredentials("Car", "short", ManualHotspotSecurity.WPA2),
            "Old", "87654321", ManualHotspotSecurity.WPA2,
        ))
        assertFalse(CarHotspotSync.differs(
            CarHotspotSavedCredentials("Car", "", ManualHotspotSecurity.WPA2),
            "Old", "87654321", ManualHotspotSecurity.WPA2,
        ))
        assertFalse(CarHotspotSync.differs(
            CarHotspotSavedCredentials("Car", "12345678", ManualHotspotSecurity.OPEN),
            "Old", "87654321", ManualHotspotSecurity.WPA2,
        ))

        val validWpa2 = CarHotspotSavedCredentials("Monjaro", "12345678", ManualHotspotSecurity.WPA2)
        assertTrue(CarHotspotSync.differs(validWpa2, "", "", ManualHotspotSecurity.OPEN))
        assertFalse(CarHotspotSync.differs(validWpa2, "Monjaro", "12345678", ManualHotspotSecurity.WPA2))
        assertTrue(CarHotspotSync.differs(validWpa2, "Monjaro", "87654321", ManualHotspotSecurity.WPA2))
        assertTrue(CarHotspotSync.differs(validWpa2, "Other", "12345678", ManualHotspotSecurity.WPA2))
        assertTrue(CarHotspotSync.differs(validWpa2, "Monjaro", "12345678", ManualHotspotSecurity.WPA3))

        val validOpen = CarHotspotSavedCredentials("MonjaroOpen", "", ManualHotspotSecurity.OPEN)
        assertTrue(CarHotspotSync.differs(validOpen, "", "", ManualHotspotSecurity.OPEN))
        assertFalse(CarHotspotSync.differs(validOpen, "MonjaroOpen", "", ManualHotspotSecurity.OPEN))
    }

    @Test
    fun eligibleRequiresMonjaroNoSessionWirelessManualAndReadSupport() {
        assertTrue(CarHotspotSync.eligible(
            monjaro = true, hasSession = false, readSupported = true,
            wirelessEnabled = true, hotspotMode = WirelessHotspotMode.MANUAL, configWrite = false,
        ))
        assertFalse(CarHotspotSync.eligible(
            monjaro = false, hasSession = false, readSupported = true,
            wirelessEnabled = true, hotspotMode = WirelessHotspotMode.MANUAL, configWrite = false,
        ))
        assertFalse(CarHotspotSync.eligible(
            monjaro = true, hasSession = true, readSupported = true,
            wirelessEnabled = true, hotspotMode = WirelessHotspotMode.MANUAL, configWrite = false,
        ))
        assertFalse(CarHotspotSync.eligible(
            monjaro = true, hasSession = false, readSupported = false,
            wirelessEnabled = true, hotspotMode = WirelessHotspotMode.MANUAL, configWrite = false,
        ))
        assertFalse(CarHotspotSync.eligible(
            monjaro = true, hasSession = false, readSupported = true,
            wirelessEnabled = false, hotspotMode = WirelessHotspotMode.MANUAL, configWrite = false,
        ))
        assertFalse(CarHotspotSync.eligible(
            monjaro = true, hasSession = false, readSupported = true,
            wirelessEnabled = true, hotspotMode = WirelessHotspotMode.WIFI_P2P, configWrite = false,
        ))
        assertFalse(CarHotspotSync.eligible(
            monjaro = true, hasSession = false, readSupported = true,
            wirelessEnabled = true, hotspotMode = WirelessHotspotMode.MANUAL, configWrite = true,
        ))

        assertFalse(CarHotspotSync.eligible(context, hasSession = false))
        ShadowBuild.setProduct("kx11_high")
        assertTrue(CarHotspotSync.eligible(context, hasSession = false))
        assertFalse(CarHotspotSync.eligible(context, hasSession = true))
        CarHotspotSettings.setConfigWrite(context, true)
        assertFalse(CarHotspotSync.eligible(context, hasSession = false))
    }

    @Test
    fun firstRunWithNothingSavedFillsInDetails() {
        val updated = CarHotspotSync.syncWith(context) {
            CarHotspotConfigRead.Outcome(
                CarHotspotSavedCredentials("Geely-KX11", "12345678", ManualHotspotSecurity.WPA2),
            )
        }
        assertTrue(updated)
        assertEquals("Geely-KX11", AirPlayPersistence.loadManualHotspotSsid(context))
        assertEquals("12345678", AirPlayPersistence.loadManualHotspotPassphrase(context))
        assertEquals(ManualHotspotSecurity.WPA2, AirPlayPersistence.loadManualHotspotSecurity(context))
    }

    @Test
    fun syncUpdatesWhenCarDetailsChangeAndKeepsValidDetailsOnFailureOrInvalidRead() {
        AirPlayPersistence.saveManualHotspotSsid(context, "OldCar")
        AirPlayPersistence.saveManualHotspotPassphrase(context, "11111111")
        AirPlayPersistence.saveManualHotspotSecurity(context, ManualHotspotSecurity.WPA2)

        assertFalse(CarHotspotSync.syncWith(context) {
            CarHotspotConfigRead.Outcome(
                CarHotspotSavedCredentials("OldCar", "11111111", ManualHotspotSecurity.WPA2),
            )
        })

        assertFalse(CarHotspotSync.syncWith(context) {
            CarHotspotConfigRead.Outcome(reason = CarHotspotConfigRead.Reason.UNAVAILABLE)
        })
        assertEquals("OldCar", AirPlayPersistence.loadManualHotspotSsid(context))
        assertEquals("11111111", AirPlayPersistence.loadManualHotspotPassphrase(context))

        assertFalse(CarHotspotSync.syncWith(context) {
            CarHotspotConfigRead.Outcome(
                CarHotspotSavedCredentials("Broken", "short", ManualHotspotSecurity.WPA2),
            )
        })
        assertEquals("OldCar", AirPlayPersistence.loadManualHotspotSsid(context))
        assertEquals("11111111", AirPlayPersistence.loadManualHotspotPassphrase(context))

        assertTrue(CarHotspotSync.syncWith(context) {
            CarHotspotConfigRead.Outcome(
                CarHotspotSavedCredentials("NewCar", "22222222", ManualHotspotSecurity.WPA2),
            )
        })
        assertEquals("NewCar", AirPlayPersistence.loadManualHotspotSsid(context))
        assertEquals("22222222", AirPlayPersistence.loadManualHotspotPassphrase(context))
        assertEquals(ManualHotspotSecurity.WPA2, AirPlayPersistence.loadManualHotspotSecurity(context))
    }
}
