package com.shilapi.xcertplay.orchestration

import android.content.Context
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.network.HotspotAddressPolicy
import com.shilapi.xcertplay.network.HotspotAddressRecovery
import com.shilapi.xcertplay.network.WifiScanPause
import com.shilapi.xcertplay.network.WirelessHotspotBackend
import com.shilapi.xcertplay.network.WirelessHotspotInfo
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.net.Inet6Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class MonjaroWirelessIpv4OnlyTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("diplay_wireless", Context.MODE_PRIVATE)
    private val ipv4 = InetAddress.getByName("192.168.43.1")
    private val ipv6: InetAddress = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::1234").address, 7)

    @Before
    fun clearPrefs() {
        prefs.edit().clear().commit()
    }

    @Test
    fun runtimeConfigDefaultsWirelessIpv4OnlyToFalse() {
        val config = runtimeConfig()
        assertFalse(config.wirelessIpv4Only)
    }

    @Test
    fun preferredWirelessAddressFamilyForcesIpv4WhenEnabled() {
        assertEquals(
            HotspotAddressPolicy.FAMILY_IPV4,
            CarPlayController.preferredWirelessAddressFamily(wirelessIpv4Only = true, storedFamily = null),
        )
        assertEquals(
            HotspotAddressPolicy.FAMILY_IPV4,
            CarPlayController.preferredWirelessAddressFamily(
                wirelessIpv4Only = true,
                storedFamily = HotspotAddressPolicy.FAMILY_IPV6,
            ),
        )
        assertNull(CarPlayController.preferredWirelessAddressFamily(wirelessIpv4Only = false, storedFamily = null))
        assertEquals(
            HotspotAddressPolicy.FAMILY_IPV6,
            CarPlayController.preferredWirelessAddressFamily(
                wirelessIpv4Only = false,
                storedFamily = HotspotAddressPolicy.FAMILY_IPV6,
            ),
        )
    }

    @Test
    fun wirelessIpv4OnlySkipsFamilyFlipAfterFailures() {
        val controller = newWirelessController(wirelessIpv4Only = true)
        try {
            invokeChooseFamily(controller, connectedOver = null)
            invokeChooseFamily(controller, connectedOver = HotspotAddressPolicy.FAMILY_IPV4)
            assertFalse(prefs.contains("hotspot_address_family"))
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(5_000))
        }
    }

    @Test
    fun defaultConfigStillFlipsAddressFamilyAfterFailure() {
        val controller = newWirelessController(wirelessIpv4Only = false)
        try {
            invokeChooseFamily(controller, connectedOver = null)
            assertEquals(HotspotAddressPolicy.FAMILY_IPV6, prefs.getString("hotspot_address_family", null))
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(5_000))
        }
    }

    @Test
    fun carMusicLinkDropDefaultsTrueOnMonjaroAndRespectsSavedChoice() {
        val airPlayPrefs = app.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)
        airPlayPrefs.edit().clear().commit()
        assertFalse(CarPlayController.carMusicLinkDropEnabled(airPlayPrefs, monjaro = false))
        assertTrue(CarPlayController.carMusicLinkDropEnabled(airPlayPrefs, monjaro = true))
        airPlayPrefs.edit().putBoolean("car_music_link_drop", false).commit()
        assertFalse(CarPlayController.carMusicLinkDropEnabled(airPlayPrefs, monjaro = true))
        airPlayPrefs.edit().putBoolean("car_music_link_drop", true).commit()
        assertTrue(CarPlayController.carMusicLinkDropEnabled(airPlayPrefs, monjaro = false))
    }

    @Test
    fun carCallLinkDropIsMonjaroOnlyDefaultsOnThereAndRespectsSavedChoice() {
        val airPlayPrefs = app.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)
        airPlayPrefs.edit().clear().commit()
        assertFalse(CarPlayController.carCallLinkDropEnabled(airPlayPrefs, monjaro = false))
        assertTrue(CarPlayController.carCallLinkDropEnabled(airPlayPrefs, monjaro = true))
        airPlayPrefs.edit().putBoolean("car_call_link_drop", false).commit()
        assertFalse(CarPlayController.carCallLinkDropEnabled(airPlayPrefs, monjaro = true))
        airPlayPrefs.edit().putBoolean("car_call_link_drop", true).commit()
        assertTrue(CarPlayController.carCallLinkDropEnabled(airPlayPrefs, monjaro = true))
        // A backup restored on another car must not drop that car's phone link: it has no switch for it.
        assertFalse(CarPlayController.carCallLinkDropEnabled(airPlayPrefs, monjaro = false))
    }

    @Test
    fun theCarsPhoneStaysConnectedBetweenCallsUnlessTheDriverChoseOtherwise() {
        val airPlayPrefs = app.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)
        airPlayPrefs.edit().clear().commit()
        assertTrue(CarPlayController.carCallLinkCallsOnly(airPlayPrefs))
        airPlayPrefs.edit().putBoolean("car_call_link_calls_only", false).commit()
        assertFalse(CarPlayController.carCallLinkCallsOnly(airPlayPrefs))
    }

    @Test
    fun theControllerPausesTheCarsWifiSearchBesideTheMonjaroHotspotOnlyWhenTheDriverChoseIt() {
        val airPlayPrefs = app.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)
        airPlayPrefs.edit().clear().commit()
        ShadowBuild.setProduct("kx11_high")
        val controller = newWirelessController(wirelessIpv4Only = false)
        fun pauses(backend: WirelessHotspotBackend): Boolean {
            setField(controller, "wifiScanPause", null)
            CarPlayController::class.java.getDeclaredMethod("pauseWifiScans", WirelessHotspotBackend::class.java, Pair::class.java)
                .apply { isAccessible = true }
                .invoke(controller, backend, true to android.net.wifi.SupplicantState.SCANNING)
            val field = CarPlayController::class.java.getDeclaredField("wifiScanPause").apply { isAccessible = true }
            val pause = field.get(controller) as WifiScanPause?
            pause?.close()
            return pause != null
        }
        try {
            assertFalse(pauses(WirelessHotspotBackend.MANUAL_HOTSPOT))
            assertTrue(pauses(WirelessHotspotBackend.WIFI_P2P))
            airPlayPrefs.edit().putBoolean("wifi_direct_scan_pause", true).commit()
            assertTrue(pauses(WirelessHotspotBackend.MANUAL_HOTSPOT))
        } finally {
            ShadowBuild.setProduct("robolectric")
            airPlayPrefs.edit().clear().commit()
            controller.close()
            assertTrue(controller.awaitClosed(5_000))
        }
    }

    private fun runtimeConfig(wirelessIpv4Only: Boolean = false) = CarPlayRuntimeConfig(
        mfiTarget = MfiTarget.LOCAL,
        transport = CarPlayTransport.WIRELESS,
        identification = Iap2IdentificationConfig(
            name = "test",
            modelIdentifier = "test",
            manufacturer = "test",
            serialNumber = "test",
            firmwareVersion = "1",
            hardwareVersion = "1",
            carPlayUsbInterfaceNumber = 3,
        ),
        wirelessIpv4Only = wirelessIpv4Only,
    )

    private fun newWirelessController(wirelessIpv4Only: Boolean): CarPlayController {
        val controller = CarPlayController(
            app,
            runtimeConfig(wirelessIpv4Only),
            AirPlayConfig("test", "02:00:00:00:00:02", "02:00:00:00:00:01", "1.0", AirPlayDisplayConfig(800, 480), port = 0),
            AirPlayIdentity.generate(),
            PairingStore(),
            object : AirPlaySessionListener {
                override val wantsTrace = false
            },
            object : AirPlayMediaHandler {},
            {},
        )
        val phase = CarPlayController::class.java.getDeclaredField("phase").apply { isAccessible = true }
        phase.set(controller, phase.type.enumConstants!!.single { (it as Enum<*>).name == "WIRELESS" })
        setField(controller, "wirelessPublishedAddress", ipv4)
        setField(controller, "wirelessAddressRecovery", HotspotAddressRecovery({ listOf(ipv4, ipv6) }, { false }, {}))
        setField(
            controller,
            "wirelessHotspotInfo",
            WirelessHotspotInfo(
                "Car", "12345678", Iap2WirelessSecurity.WPA_WPA2, 0, null, null,
                "wlan0", ipv4, "Auto", WirelessHotspotBackend.MANUAL_HOTSPOT, listOf(ipv4, ipv6),
            ),
        )
        return controller
    }

    private fun invokeChooseFamily(controller: CarPlayController, connectedOver: String?) {
        CarPlayController::class.java.getDeclaredMethod(
            "chooseWirelessAddressFamily",
            Int::class.javaPrimitiveType,
            String::class.java,
        ).apply { isAccessible = true }.invoke(controller, 0, connectedOver)
    }

    private fun setField(controller: CarPlayController, name: String, value: Any?) {
        CarPlayController::class.java.getDeclaredField(name).apply { isAccessible = true }.set(controller, value)
    }
}
