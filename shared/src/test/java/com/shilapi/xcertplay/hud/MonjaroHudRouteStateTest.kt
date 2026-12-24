package com.shilapi.xcertplay.hud

import com.shilapi.xcertplay.airplay.AirPlayInfoPlist
import com.shilapi.xcertplay.airplay.CarPlayClusterDisplay
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonjaroHudRouteStateTest {

    @Test
    fun parsesDisplayStringsSecondManeuverAndDescriptionFallback() {
        var now = 0L
        val state = BydHudRouteState(
            nanoTime = { now },
            staleRouteNs = 30_000_000_000L,
            emptyListHideNs = 5_000_000_000L,
            descriptionAsRoad = true,
            endDelayNs = 3_000_000_000L,
            fallbackToLowestManeuver = true,
        )
        state.accept(
            BydHudRouteState.ROUTE_GUIDANCE_MANEUVER_UPDATE,
            tlvs(tlv(0x01, 0, 5), tlv(0x02, *utf8z("Maneuver Desc")), tlv(0x03, 2), tlv(0x08, 0)),
        )
        state.accept(
            BydHudRouteState.ROUTE_GUIDANCE_MANEUVER_UPDATE,
            tlvs(tlv(0x01, 0, 6), tlv(0x03, 1), tlv(0x08, 1)),
        )
        val change = state.accept(
            BydHudRouteState.ROUTE_GUIDANCE_UPDATE,
            tlvs(
                tlv(0x01, 1),
                tlv(0x08, *utf8z("4.2")),
                tlv(0x09, 0),
                tlv(0x0a, 0, 0, 0, 200),
                tlv(0x0b, *utf8z("200")),
                tlv(0x0c, 2),
                tlv(0x0d, 0, 5, 0, 6),
            ),
        )

        assertEquals(BydHudRouteChange.GUIDANCE, change)
        val snap = state.currentHudSnapshot()
        assertNotNull(snap)
        assertEquals("Maneuver Desc", snap!!.road)
        assertEquals(1, snap.nextType)
        assertEquals(1, snap.nextDrivingSide)
        assertEquals("200", snap.stepDisplay)
        assertEquals(2, snap.stepUnit)
        assertEquals("4.2", snap.destDisplay)
        assertEquals(0, snap.destUnit)
        assertTrue(snap.hasStepDistance)
    }

    @Test
    fun debouncedEndExpiresViaExpireIfDueAndPreservesCacheUntilDue() {
        var now = 1_000_000_000L
        val state = BydHudRouteState(
            nanoTime = { now },
            staleRouteNs = 30_000_000_000L,
            emptyListHideNs = 5_000_000_000L,
            descriptionAsRoad = true,
            endDelayNs = 3_000_000_000L,
            fallbackToLowestManeuver = true,
        )
        state.accept(BydHudRouteState.ROUTE_GUIDANCE_MANEUVER_UPDATE, tlvs(tlv(0x01, 0, 1), tlv(0x03, 2)))
        state.accept(BydHudRouteState.ROUTE_GUIDANCE_UPDATE, tlvs(tlv(0x01, 1), tlv(0x0d, 0, 1)))
        assertNotNull(state.currentHudSnapshot())

        now = 2_000_000_000L
        assertEquals(BydHudRouteChange.NONE, state.accept(BydHudRouteState.ROUTE_GUIDANCE_UPDATE, tlvs(tlv(0x01, 0))))
        now = 4_999_000_000L
        assertFalse(state.expireIfDue())
        assertNotNull(state.currentHudSnapshot())

        now = 5_000_000_000L
        assertTrue(state.expireIfDue())
        assertNull(state.currentHudSnapshot())
    }

    @Test
    fun clusterMapAppearanceModeIsOneOnlyOnMonjaro() {
        assertEquals(0, AirPlayInfoPlist.clusterMapAppearanceMode(monjaro = false))
        assertEquals(1, AirPlayInfoPlist.clusterMapAppearanceMode(monjaro = true))
    }

    @Test
    fun pointSafeAreaShrinksSafeAreaToTwoPercentBoxAroundMarker() {
        val config = CarPlayClusterDisplay.config(
            widthPixels = 1920,
            heightPixels = 720,
            scalePercent = 100,
            markerXPercent = 50,
            markerYPercent = 50,
            baseSafeArea = CarPlayClusterDisplay.VIRTUAL_SAFE_AREA_PERCENT,
            pointSafeArea = true,
        )
        val safe = config.safeArea!!
        // 50% +- 1% -> 49%..51% of 1920x720
        assertEquals((1920 * 49) / 100, safe.left)
        assertEquals((1920 * 49) / 100, safe.right)
        assertEquals((720 * 49) / 100, safe.top)
        assertEquals((720 * 49) / 100, safe.bottom)
    }

    private fun utf8z(value: String): IntArray =
        (value.toByteArray(Charsets.UTF_8).map { it.toInt() and 0xff } + 0).toIntArray()

    private fun tlv(type: Int, vararg value: Int): ByteArray = ByteArrayOutputStream().apply {
        val length = value.size + 4
        write(length ushr 8)
        write(length)
        write(type ushr 8)
        write(type)
        value.forEach(::write)
    }.toByteArray()

    private fun tlvs(vararg values: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        values.forEach(::write)
    }.toByteArray()
}
