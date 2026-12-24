package com.shilapi.xcertplay.network

import android.content.Context
import org.junit.After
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
class MonjaroCarHotspotSettingsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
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
    fun defaultsOffOnOtherCarsAndOnForMonjaro() {
        assertFalse(CarHotspotSettings.enabled(context))
        ShadowBuild.setProduct("kx11_high")
        assertTrue(CarHotspotSettings.enabled(context))
    }

    @Test
    fun explicitChoiceAlwaysWinsOverDefault() {
        ShadowBuild.setProduct("kx11_high")
        assertTrue(CarHotspotSettings.enabled(context))
        CarHotspotSettings.setEnabled(context, false)
        assertFalse(CarHotspotSettings.enabled(context))
        CarHotspotSettings.setEnabled(context, true)
        assertTrue(CarHotspotSettings.enabled(context))

        resetBuild()
        assertTrue(CarHotspotSettings.enabled(context))
        CarHotspotSettings.setEnabled(context, false)
        assertFalse(CarHotspotSettings.enabled(context))
    }
}
