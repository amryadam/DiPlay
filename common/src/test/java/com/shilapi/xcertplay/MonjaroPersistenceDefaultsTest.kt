package com.shilapi.xcertplay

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
}
