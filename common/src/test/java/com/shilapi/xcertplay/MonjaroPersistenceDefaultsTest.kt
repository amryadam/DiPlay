package com.shilapi.xcertplay

import android.content.Context
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class MonjaroPersistenceDefaultsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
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
    fun carMusicLinkDropDefaultsFalseOffMonjaroAndTrueOnMonjaro() {
        assertFalse(AirPlayPersistence.loadCarMusicLinkDrop(context))

        ShadowBuild.setProduct("kx11_high")
        assertTrue(AirPlayPersistence.loadCarMusicLinkDrop(context))

        AirPlayPersistence.saveCarMusicLinkDrop(context, false)
        assertFalse(AirPlayPersistence.loadCarMusicLinkDrop(context))

        AirPlayPersistence.saveCarMusicLinkDrop(context, true)
        assertTrue(AirPlayPersistence.loadCarMusicLinkDrop(context))
    }

    @Test
    fun oemLabelDefaultsToGeelyOnMonjaroAndBydElsewhereWhileKeepingSavedLabel() {
        assertEquals(AirPlayPersistence.DEFAULT_OEM_LABEL, AirPlayPersistence.defaultOemLabel(monjaro = false))
        assertEquals("GEELY", AirPlayPersistence.defaultOemLabel(monjaro = true))

        // Fresh install and blank fallback off Monjaro.
        assertEquals("BYD", AirPlayPersistence.loadOemLabel(context))
        AirPlayPersistence.saveOemLabel(context, "   ")
        assertEquals("BYD", AirPlayPersistence.loadOemLabel(context))

        // Fresh install and blank fallback on Monjaro KX11.
        context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
        ShadowBuild.setProduct("kx11_high")
        assertEquals("GEELY", AirPlayPersistence.loadOemLabel(context))
        AirPlayPersistence.saveOemLabel(context, "   ")
        assertEquals("GEELY", AirPlayPersistence.loadOemLabel(context))

        // A label the driver saved stays on both cars.
        AirPlayPersistence.saveOemLabel(context, "Monjaro")
        assertEquals("Monjaro", AirPlayPersistence.loadOemLabel(context))
        resetBuild()
        assertEquals("Monjaro", AirPlayPersistence.loadOemLabel(context))

        // An explicitly saved "BYD" stays even on KX11.
        AirPlayPersistence.saveOemLabel(context, "BYD")
        ShadowBuild.setProduct("kx11_high")
        assertEquals("BYD", AirPlayPersistence.loadOemLabel(context))
    }

    @Test
    fun hostActivityOemLabelFieldStartsWithHeadUnitDefault() {
        fun initialOemLabel(): String {
            val host = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
            return try {
                ReflectionHelpers.getField(host, "oemLabel")
            } finally {
                for (name in listOf("teardownExecutor", "airPlayCommandExecutor", "iconExecutor")) {
                    ReflectionHelpers.getField<ExecutorService>(host, name).shutdownNow()
                }
            }
        }

        assertEquals("BYD", initialOemLabel())

        ShadowBuild.setProduct("kx11_high")
        assertEquals("GEELY", initialOemLabel())
    }

    @Test
    fun aBydLabelAnEarlierBuildStoredIsDroppedOnceOnMonjaroAndALaterChoiceStays() {
        val prefs = context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)
        prefs.edit().putString("oem_label", "BYD").commit()
        assertEquals("BYD", AirPlayPersistence.loadOemLabel(context)) // another car keeps it

        ShadowBuild.setProduct("kx11_high")
        assertEquals("GEELY", AirPlayPersistence.loadOemLabel(context))
        assertFalse(prefs.contains("oem_label"))
        AirPlayPersistence.saveOemLabel(context, "BYD")
        assertEquals("BYD", AirPlayPersistence.loadOemLabel(context))

        // Chosen before anything read the label.
        prefs.edit().clear().putString("oem_label", "BYD").commit()
        AirPlayPersistence.saveOemLabel(context, "BYD")
        assertEquals("BYD", AirPlayPersistence.loadOemLabel(context))

        // Any other stored name was typed by the driver.
        prefs.edit().clear().putString("oem_label", "Monjaro").commit()
        assertEquals("Monjaro", AirPlayPersistence.loadOemLabel(context))
    }

    @Test
    fun carCallLinkDropIsOffOnOtherCarsWhateverIsStored() {
        AirPlayPersistence.saveCarCallLinkDrop(context, true)
        assertFalse(AirPlayPersistence.loadCarCallLinkDrop(context))
        ShadowBuild.setProduct("kx11_high")
        assertTrue(AirPlayPersistence.loadCarCallLinkDrop(context))
        AirPlayPersistence.saveCarCallLinkDrop(context, false)
        assertFalse(AirPlayPersistence.loadCarCallLinkDrop(context))
    }
}
