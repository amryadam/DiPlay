package com.shilapi.xcertplay.network

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class MonjaroHeadUnitTest {
    @Before
    @After
    fun resetBuild() {
        ShadowBuild.setProduct("robolectric")
        ShadowBuild.setDevice("robolectric")
        ShadowBuild.setModel("robolectric")
    }

    @Test
    fun matchesStandaloneKx11TokenCaseInsensitively() {
        assertTrue(MonjaroHeadUnit.matches("kx11", "other", "other"))
        assertTrue(MonjaroHeadUnit.matches("KX11", null, null))
        assertTrue(MonjaroHeadUnit.matches("kx11_high", "other", "other"))
        assertTrue(MonjaroHeadUnit.matches("other", "geely_kx11", "other"))
        assertTrue(MonjaroHeadUnit.matches("other", "other", "ECARX KX11"))
        assertTrue(MonjaroHeadUnit.matches("other", "ecarx-Kx11-ru", "other"))
        assertTrue(MonjaroHeadUnit.matches("other", "other", "kx11/a2"))
    }

    @Test
    fun rejectsFx11AndSubstringsMerelyContainingTheLetters() {
        assertFalse(MonjaroHeadUnit.matches("fx11", "fx11", "fx11"))
        assertFalse(MonjaroHeadUnit.matches("geely_fx11", "msmnile_gvmq", "CS11_A4"))
        assertFalse(MonjaroHeadUnit.matches("akx11", "other", "other"))
        assertFalse(MonjaroHeadUnit.matches("kx112", "other", "other"))
        assertFalse(MonjaroHeadUnit.matches("kx11a", "other", "other"))
        assertFalse(MonjaroHeadUnit.matches("1kx11", "other", "other"))
        assertFalse(MonjaroHeadUnit.matches("fooKX11bar", "other", "other"))
        assertFalse(MonjaroHeadUnit.matches("robolectric", "robolectric", "robolectric"))
        assertFalse(MonjaroHeadUnit.matches("", "   ", null))
        assertFalse(MonjaroHeadUnit.matches(null, null, null))
    }

    @Test
    fun detectedFollowsBuildFieldsAndStaysFalseInUnitTests() {
        assertFalse(MonjaroHeadUnit.detected)
        ShadowBuild.setProduct("kx11_high")
        assertTrue(MonjaroHeadUnit.detected)
        ShadowBuild.setProduct("geely_fx11")
        assertFalse(MonjaroHeadUnit.detected)
        ShadowBuild.setModel("KX11")
        assertTrue(MonjaroHeadUnit.detected)
    }
}
