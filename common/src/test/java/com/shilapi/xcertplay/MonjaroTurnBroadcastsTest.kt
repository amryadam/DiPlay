package com.shilapi.xcertplay

import android.graphics.Bitmap
import androidx.core.content.IntentCompat
import com.shilapi.xcertplay.MonjaroTurnBroadcasts.AaManeuver
import com.shilapi.xcertplay.MonjaroTurnBroadcasts.Action
import com.shilapi.xcertplay.MonjaroTurnBroadcasts.ArrowSpec
import com.shilapi.xcertplay.glance.CarPlayGlance
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.hud.BydHudRouteState
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MonjaroTurnBroadcastsTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        MonjaroTurnBroadcasts.release()
        MonjaroTurnBroadcasts.awaitIdleForTest()
        CarPlayGlance.setConnected(false)
        ShadowBuild.setProduct("robolectric")
        ShadowBuild.setDevice("robolectric")
        ShadowBuild.setModel("robolectric")
        shadowOf(app).clearBroadcastIntents()
    }

    @Test
    fun maneuverToArrowMappingCoversTurnsRampsRoundaboutsAndDrivingSide() {
        // Basic left / right turns
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_left), MonjaroTurnBroadcasts.maneuverArrow(1, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_left), MonjaroTurnBroadcasts.maneuverArrow(20, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_right), MonjaroTurnBroadcasts.maneuverArrow(2, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_right), MonjaroTurnBroadcasts.maneuverArrow(21, false))

        // Sharp & slight turns
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_sharp_left), MonjaroTurnBroadcasts.maneuverArrow(47, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_sharp_right), MonjaroTurnBroadcasts.maneuverArrow(48, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_slight_left), MonjaroTurnBroadcasts.maneuverArrow(13, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_slight_left), MonjaroTurnBroadcasts.maneuverArrow(49, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_slight_right), MonjaroTurnBroadcasts.maneuverArrow(14, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_slight_right), MonjaroTurnBroadcasts.maneuverArrow(50, false))

        // U-turns flip by driving side
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_u_turn_left), MonjaroTurnBroadcasts.maneuverArrow(4, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_u_turn_right), MonjaroTurnBroadcasts.maneuverArrow(4, true))

        // Ramps (8 = off-ramp, 9 = on-ramp) flip by driving side
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_slight_right), MonjaroTurnBroadcasts.maneuverArrow(8, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_slight_left), MonjaroTurnBroadcasts.maneuverArrow(8, true))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_slight_right), MonjaroTurnBroadcasts.maneuverArrow(9, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_slight_left), MonjaroTurnBroadcasts.maneuverArrow(9, true))

        // Roundabouts: enter/exit (no exit number) and numbered exits 1..19
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_roundabout, 0), MonjaroTurnBroadcasts.maneuverArrow(6, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_roundabout, 0), MonjaroTurnBroadcasts.maneuverArrow(7, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_roundabout, 1), MonjaroTurnBroadcasts.maneuverArrow(28, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_roundabout, 3), MonjaroTurnBroadcasts.maneuverArrow(30, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_roundabout, 19), MonjaroTurnBroadcasts.maneuverArrow(46, true))
        assertEquals(AaManeuver(34, 3), MonjaroTurnBroadcasts.toAaManeuver(30, false))
        assertEquals(AaManeuver(32, 3), MonjaroTurnBroadcasts.toAaManeuver(30, true))

        // Destination, straight, and unknown
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_destination), MonjaroTurnBroadcasts.maneuverArrow(10, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_destination), MonjaroTurnBroadcasts.maneuverArrow(24, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_destination), MonjaroTurnBroadcasts.maneuverArrow(25, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_straight), MonjaroTurnBroadcasts.maneuverArrow(3, false))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_straight), MonjaroTurnBroadcasts.maneuverArrow(11, false))
        assertNull(MonjaroTurnBroadcasts.maneuverArrow(-1, false))
        assertNull(MonjaroTurnBroadcasts.maneuverArrow(99, false))
    }

    @Test
    fun formattingMatchesG32RulesInEnglishRussianAndArabic() {
        assertEquals("250 m", MonjaroTurnBroadcasts.formatDistance(240, Locale.ENGLISH))
        assertEquals("80 м", MonjaroTurnBroadcasts.formatDistance(84, Locale("ru")))
        assertEquals("1.5 km", MonjaroTurnBroadcasts.formatDistance(1_500, Locale.ENGLISH))
        assertEquals("12 كم", MonjaroTurnBroadcasts.formatDistance(12_400, Locale("ar")))
        assertEquals("2.4 km", MonjaroTurnBroadcasts.formatDisplayDistance(2_400, "2.4", 0, Locale.ENGLISH))
        assertEquals("500 ft", MonjaroTurnBroadcasts.formatDisplayDistance(152, "500", 4, Locale.ENGLISH))

        assertEquals("1 min", MonjaroTurnBroadcasts.formatDuration(10, Locale.ENGLISH))
        assertEquals("14 мин", MonjaroTurnBroadcasts.formatDuration(14 * 60 + 10, Locale("ru")))
        assertEquals("2 h", MonjaroTurnBroadcasts.formatDuration(2 * 3600, Locale.ENGLISH))
        assertEquals("2 س 5 د", MonjaroTurnBroadcasts.formatDuration(2 * 3600 + 5 * 60, Locale("ar")))

        assertEquals("09:05", MonjaroTurnBroadcasts.formatClock(9 * 3600 + 5 * 60, TimeZone.getTimeZone("UTC")))

        assertEquals(
            "Lenina St · then Turn left",
            MonjaroTurnBroadcasts.formatNextStreet("Lenina St", AaManeuver(8), nextType = 1, nextLeftHand = false, locale = Locale.ENGLISH),
        )
        assertEquals(
            "Направо · затем По кольцу, 2-й съезд",
            MonjaroTurnBroadcasts.formatNextStreet("", AaManeuver(8), nextType = 29, nextLeftHand = false, locale = Locale("ru")),
        )
    }

    /** G3.2 rule: the text counts only within max(60 m, a quarter of the metres) of the metres. */
    @Test
    fun aDisplayDistanceThatDisagreesWithTheMetresIsReplacedByThem() {
        fun shown(meters: Long, text: String, unit: Int) =
            MonjaroTurnBroadcasts.formatDisplayDistance(meters, text, unit, Locale.ENGLISH)
        // Quarter of the metres: 1000 m +/- 250 m.
        assertEquals("1.25 km", shown(1_000, "1.25", 0))
        assertEquals("1 km", shown(1_000, "1", 0))
        assertEquals("1.0 km", shown(1_000, "1.26", 0))
        assertEquals("1.0 km", shown(1_000, "0.74", 0))
        // Never less than 60 m.
        assertEquals("160 m", shown(100, "160", 2))
        assertEquals("100 m", shown(100, "161", 2))
        // Every unit is converted: 1 mi, 300 yd and 500 ft are 1609, 274 and 152 m.
        assertEquals("1 mi", shown(1_609, "1", 1))
        assertEquals("1.0 km", shown(1_000, "1", 1))
        assertEquals("300 yd", shown(274, "300", 3))
        assertEquals("1.0 km", shown(1_000, "300", 3))
        assertEquals("1.0 km", shown(1_000, "500", 4))
        // A comma is a decimal point; without metres there is nothing to compare; no number falls back.
        assertEquals("2,4 km", shown(2_400, "2,4", 0))
        assertEquals("7 km", shown(-1, "7", 0))
        assertEquals("1.0 km", shown(1_000, "NaN", 0))
        assertEquals("1.0 km", shown(1_000, "soon", 0))
    }

    private fun startGuidance() {
        ShadowBuild.setProduct("kx11_high")
        MonjaroTurnBroadcasts.attach(app)
        CarPlayGlance.setConnected(true)
        CarPlayGlance.onFrame(Iap2Frame(0x5202, maneuver(index = 1, type = 1, road = "Oak St")))
        assertTrue(MonjaroTurnBroadcasts.awaitIdleForTest())
        shadowOf(app).clearBroadcastIntents()
    }

    private fun naviEnds() = shadowOf(app).broadcastIntents.count { it.action == "hud.NAVI_END" }

    @Test
    fun releaseBeforeExitHasSentTheEndWhenItReturns() {
        repeat(20) {
            startGuidance()
            MonjaroTurnBroadcasts.releaseBeforeExit(5_000)
            // No waiting here: the process would be gone.
            assertEquals(1, naviEnds())
            CarPlayGlance.setConnected(false)
        }
    }

    @Test
    fun releaseBeforeExitStillWaitsWhenTheSessionsEndReleasedFirst() {
        startGuidance()
        val hold = java.util.concurrent.CountDownLatch(1)
        val worker = MonjaroTurnBroadcasts::class.java.getDeclaredField("worker")
            .apply { isAccessible = true }.get(MonjaroTurnBroadcasts) as android.os.Handler
        worker.post { hold.await() }
        MonjaroTurnBroadcasts.release()

        // A stuck worker cannot hold the exit back for longer than the limit.
        MonjaroTurnBroadcasts.releaseBeforeExit(50)
        assertEquals(0, naviEnds())

        hold.countDown()
        MonjaroTurnBroadcasts.releaseBeforeExit(5_000)
        assertEquals(1, naviEnds())
    }

    @Test
    fun aRecentsSwipeHasSentTheEndBeforeTheCarKillsDiPlay() {
        startGuidance()
        val service = org.robolectric.Robolectric.buildService(DiPlaySessionService::class.java).create()
        try {
            service.get().onTaskRemoved(android.content.Intent())
            assertEquals(1, naviEnds())
        } finally {
            service.destroy()
            com.shilapi.xcertplay.hud.PhoneWakeHold.sessionStarted(app)
        }
    }

    @Test
    fun resendFiresEveryThreeSecondsWhileActive() {
        var now = 1_000L
        val engine = MonjaroTurnBroadcasts.Engine { now }

        assertTrue(engine.onFrame(0x5202, maneuver(0, 2, "Main St")) is Action.Send)
        assertTrue(engine.active)

        // Not due yet at 2999 ms elapsed
        now = 3_999L
        assertEquals(Action.None, engine.tick())

        // Due at 3000 ms elapsed
        now = 4_000L
        assertTrue(engine.tick() is Action.Send)

        // Next resend 3000 ms later
        now = 6_999L
        assertEquals(Action.None, engine.tick())
        now = 7_000L
        assertTrue(engine.tick() is Action.Send)
    }

    @Test
    fun endDebounceWaitsThreeSecondsAndCancelsOnFreshGuidance() {
        var now = 1_000L
        val engine = MonjaroTurnBroadcasts.Engine { now }
        assertTrue(engine.onFrame(0x5202, maneuver(1, 2, "Oak Rd")) is Action.Send)
        assertTrue(engine.onFrame(0x5201, routeUpdate(state = 1, stepM = 300, currentIdx = 1)) is Action.Send)

        // NoRouteSet starts 3 s debounce without ending immediately
        now = 2_000L
        assertEquals(Action.None, engine.onFrame(0x5201, routeUpdate(state = 0)))
        now = 4_999L
        assertTrue(engine.active)
        assertFalse(engine.tick() is Action.End)

        // At 3000 ms after NoRouteSet, tick emits End
        now = 5_000L
        assertEquals(Action.End, engine.tick())
        assertFalse(engine.active)

        // Fresh guidance before 3 s cancels the debounce
        now = 10_000L
        assertTrue(engine.onFrame(0x5202, maneuver(2, 1, "Pine Rd")) is Action.Send)
        assertTrue(engine.onFrame(0x5201, routeUpdate(state = 1, stepM = 200, currentIdx = 2)) is Action.Send)
        now = 11_000L
        assertEquals(Action.None, engine.onFrame(0x5201, routeUpdate(state = 2))) // Arrived
        now = 12_500L
        assertTrue(engine.onFrame(0x5201, routeUpdate(state = 1, stepM = 150, currentIdx = 2)) is Action.Send)
        now = 15_000L
        assertTrue(engine.active)
        assertFalse(engine.tick() is Action.End)
    }

    @Test
    fun emptyManeuverListEndsAfterFiveSecondsUnlessRecovered() {
        var now = 1_000L
        val engine = MonjaroTurnBroadcasts.Engine { now }
        assertTrue(engine.onFrame(0x5202, maneuver(1, 2, "Ring Rd")) is Action.Send)
        assertTrue(engine.onFrame(0x5201, routeUpdate(state = 1, stepM = 400, currentIdx = 1)) is Action.Send)

        // Empty maneuver list at t=2000 -> alive through t=6999, ends at t=7000
        now = 2_000L
        assertEquals(Action.None, engine.onFrame(0x5201, tlvs(tlv(0x01, 5), tlv(0x0d))))
        now = 6_999L
        assertFalse(engine.tick() is Action.End)
        now = 7_000L
        assertEquals(Action.End, engine.tick())
        assertFalse(engine.active)

        // Recovery before 5 s clears the empty-list timer
        now = 20_000L
        assertTrue(engine.onFrame(0x5202, maneuver(1, 2, "Ring Rd")) is Action.Send)
        assertTrue(engine.onFrame(0x5201, routeUpdate(state = 1, stepM = 400, currentIdx = 1)) is Action.Send)
        now = 21_000L
        assertEquals(Action.None, engine.onFrame(0x5201, tlvs(tlv(0x01, 5), tlv(0x0d))))
        now = 24_000L
        assertTrue(engine.onFrame(0x5201, routeUpdate(state = 1, stepM = 350, currentIdx = 1)) is Action.Send)
        now = 27_000L
        assertTrue(engine.active)
        assertFalse(engine.tick() is Action.End)
    }

    @Test
    fun silenceEndsNavigationAfterThirtySeconds() {
        var now = 1_000L
        val engine = MonjaroTurnBroadcasts.Engine { now }
        assertTrue(engine.onFrame(0x5202, maneuver(1, 1, "Broadway")) is Action.Send)
        assertTrue(engine.onFrame(0x5201, routeUpdate(state = 1, stepM = 500, currentIdx = 1)) is Action.Send)

        // Resends keep firing during silence, until 30 s has elapsed since the last message
        now = 30_999L
        assertTrue(engine.tick() is Action.Send)
        assertTrue(engine.active)

        now = 31_000L
        assertEquals(Action.End, engine.tick())
        assertFalse(engine.active)
    }

    @Test
    fun disconnectEmitsEndOnlyWhenActive() {
        val engine = MonjaroTurnBroadcasts.Engine { 1_000L }
        assertEquals(Action.None, engine.onDisconnect())

        assertTrue(engine.onFrame(0x5202, maneuver(0, 1, "Elm St")) is Action.Send)
        assertEquals(Action.End, engine.onDisconnect())
        assertFalse(engine.active)
        assertEquals(Action.None, engine.onDisconnect())
    }

    @Test
    fun payloadUsesDescriptionFallbackAndNextManeuverHint() {
        val engine = MonjaroTurnBroadcasts.Engine { 1_000L }
        engine.onFrame(0x5202, maneuver(1, 2, road = "", desc = "2GIS Street"))
        engine.onFrame(0x5202, maneuver(2, 1, road = "Second Ave"))
        val action = engine.onFrame(
            BydHudRouteState.ROUTE_GUIDANCE_UPDATE,
            tlvs(
                tlv(0x01, 1),
                tlv(0x0a, 0, 0, 1, 0x2c), // 300 m
                tlv(0x0d, 0, 1, 0, 2),
            ),
        ) as Action.Send
        val payload = MonjaroTurnBroadcasts.buildPayload(action.maneuver, Locale.ENGLISH, TimeZone.getTimeZone("UTC"))
        assertEquals(ArrowSpec(R.drawable.ic_maneuver_right), payload.arrow)
        assertEquals("300 m", payload.nextText)
        assertEquals("2GIS Street · then Turn left", payload.nextStreet)
    }

    @Test
    fun broadcastsLiteralMConfigActionsAndExtrasAndUnregistersOnRelease() {
        val previousLocale = Locale.getDefault()
        val previousTimeZone = TimeZone.getDefault()
        Locale.setDefault(Locale.ENGLISH)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        ShadowBuild.setProduct("kx11_high")
        shadowOf(app).clearBroadcastIntents()
        try {
            MonjaroTurnBroadcasts.attach(app)
            assertNotNull(CarPlayGlance.routeFrameListener)

            CarPlayGlance.setConnected(true)
            val arrivalSeconds = 14L * 3600L + 25L * 60L // 14:25 UTC
            val remainingSeconds = 15L * 60L // 15 min
            CarPlayGlance.onFrame(Iap2Frame(0x5202, maneuver(index = 1, type = 2, road = "Main St")))
            CarPlayGlance.onFrame(
                Iap2Frame(
                    0x5201,
                    tlvs(
                        tlv(0x01, 1),
                        tlv(0x05, *u64Bytes(arrivalSeconds)),
                        tlv(0x06, *u64Bytes(remainingSeconds)),
                        tlv(0x07, *u32Bytes(3_500)),
                        tlv(0x0a, *u32Bytes(250)),
                        tlv(0x0d, 0, 1),
                    ),
                ),
            )
            assertTrue(MonjaroTurnBroadcasts.awaitIdleForTest())

            // Assert literal action names and extra keys (not taken from constants).
            val intents = shadowOf(app).broadcastIntents
            val maneuverIntent = intents.lastOrNull { it.action == "com.yandex.MANEUVER" }
            assertNotNull("Missing com.yandex.MANEUVER broadcast", maneuverIntent)
            val bitmap = IntentCompat.getParcelableExtra(maneuverIntent!!, "maneuver_bitmap", Bitmap::class.java)
            assertNotNull("maneuver_bitmap extra must be a Bitmap", bitmap)
            assertTrue(bitmap!!.width > 0 && bitmap.height > 0)

            val nextIntent = intents.lastOrNull { it.action == "com.yandex.NIXT" }
            assertNotNull("Missing com.yandex.NIXT broadcast", nextIntent)
            assertEquals("250 m", nextIntent!!.getStringExtra("next_text"))

            val streetIntent = intents.lastOrNull { it.action == "com.yandex.NEXTSTREET" }
            assertNotNull("Missing com.yandex.NEXTSTREET broadcast", streetIntent)
            assertEquals("Main St", streetIntent!!.getStringExtra("next_street"))

            val arrivalIntent = intents.lastOrNull { it.action == "com.yandex.ARRIVAL" }
            assertNotNull("Missing com.yandex.ARRIVAL broadcast", arrivalIntent)
            assertEquals("14:25", arrivalIntent!!.getStringExtra("Arrival_text"))

            val distanceIntent = intents.lastOrNull { it.action == "com.yandex.DISTANCE" }
            assertNotNull("Missing com.yandex.DISTANCE broadcast", distanceIntent)
            assertEquals("3.5 km", distanceIntent!!.getStringExtra("Distance_text"))

            val timeIntent = intents.lastOrNull { it.action == "com.yandex.TIME" }
            assertNotNull("Missing com.yandex.TIME broadcast", timeIntent)
            assertEquals("15 min", timeIntent!!.getStringExtra("Time_text"))

            assertTrue(intents.any { it.action == "hud.NAVI_ALIVE" })

            // Ending an active route on disconnect broadcasts hud.NAVI_END.
            shadowOf(app).clearBroadcastIntents()
            CarPlayGlance.setConnected(false)
            assertTrue(MonjaroTurnBroadcasts.awaitIdleForTest())
            assertTrue(shadowOf(app).broadcastIntents.any { it.action == "hud.NAVI_END" })

            // Releasing while a route is active broadcasts hud.NAVI_END and unregisters listeners.
            CarPlayGlance.setConnected(true)
            CarPlayGlance.onFrame(Iap2Frame(0x5202, maneuver(index = 1, type = 1, road = "Oak St")))
            assertTrue(MonjaroTurnBroadcasts.awaitIdleForTest())
            shadowOf(app).clearBroadcastIntents()

            MonjaroTurnBroadcasts.release()
            assertTrue(MonjaroTurnBroadcasts.awaitIdleForTest())
            assertTrue(shadowOf(app).broadcastIntents.any { it.action == "hud.NAVI_END" })
            assertNull(CarPlayGlance.routeFrameListener)

            // Nothing is sent after release, even if CarPlay reconnects and emits frames.
            shadowOf(app).clearBroadcastIntents()
            CarPlayGlance.setConnected(false)
            CarPlayGlance.setConnected(true)
            CarPlayGlance.onFrame(Iap2Frame(0x5202, maneuver(index = 1, type = 2, road = "After Release")))
            CarPlayGlance.onFrame(Iap2Frame(0x5201, routeUpdate(state = 1, stepM = 100, currentIdx = 1)))
            assertTrue(MonjaroTurnBroadcasts.awaitIdleForTest())
            assertTrue(shadowOf(app).broadcastIntents.isEmpty())
        } finally {
            Locale.setDefault(previousLocale)
            TimeZone.setDefault(previousTimeZone)
        }
    }

    private fun u32Bytes(value: Int): IntArray = intArrayOf(
        (value ushr 24) and 0xff,
        (value ushr 16) and 0xff,
        (value ushr 8) and 0xff,
        value and 0xff,
    )

    private fun u64Bytes(value: Long): IntArray = intArrayOf(
        ((value ushr 56) and 0xff).toInt(),
        ((value ushr 48) and 0xff).toInt(),
        ((value ushr 40) and 0xff).toInt(),
        ((value ushr 32) and 0xff).toInt(),
        ((value ushr 24) and 0xff).toInt(),
        ((value ushr 16) and 0xff).toInt(),
        ((value ushr 8) and 0xff).toInt(),
        (value and 0xff).toInt(),
    )

    private fun maneuver(index: Int, type: Int, road: String = "", desc: String = "", side: Int = 0): ByteArray {
        val parts = mutableListOf(
            tlv(0x01, (index ushr 8) and 0xff, index and 0xff),
            tlv(0x03, type and 0xff),
            tlv(0x08, side and 0xff),
        )
        if (desc.isNotEmpty()) parts += tlv(0x02, *utf8z(desc))
        if (road.isNotEmpty()) parts += tlv(0x04, *utf8z(road))
        return tlvs(*parts.toTypedArray())
    }

    private fun routeUpdate(state: Int, stepM: Int? = null, currentIdx: Int? = null): ByteArray {
        val parts = mutableListOf(tlv(0x01, state and 0xff))
        if (stepM != null) {
            parts += tlv(0x0a, (stepM ushr 24) and 0xff, (stepM ushr 16) and 0xff, (stepM ushr 8) and 0xff, stepM and 0xff)
        }
        if (currentIdx != null) {
            parts += tlv(0x0d, (currentIdx ushr 8) and 0xff, currentIdx and 0xff)
        }
        return tlvs(*parts.toTypedArray())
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
