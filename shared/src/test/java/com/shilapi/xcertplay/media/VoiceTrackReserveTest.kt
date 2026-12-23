package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.media.MediaTrackRebuildTest.CarTrack
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The start level of the track the renderer really builds, not only of the plan it could have used. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, shadows = [CarTrack::class])
class VoiceTrackReserveTest {
    private val type = Class.forName("com.shilapi.xcertplay.media.AudioRenderer")

    @Before fun setUp() = CarTrack.reset()
    @After fun tearDown() = CarTrack.reset()

    @Test fun siriAndCallsStartTheirTrackAtTheirOwnReserve() {
        assertEquals(MediaAudioBuffer.VOICE_LOSS_RESERVE_MILLIS, startLevelMillis("speechrecognition", recovery = true))
        assertEquals(MediaAudioBuffer.WIRELESS_CALL_MILLIS, startLevelMillis("telephony", recovery = true))
        // Without recovery Siri keeps the low-latency start: 4096 bytes of 48 kHz mono.
        assertEquals(42, startLevelMillis("speechrecognition", recovery = false))
    }

    private fun startLevelMillis(audioType: String, recovery: Boolean): Int {
        val sink = AndroidMediaSink(callBufferMillis = MediaAudioBuffer.WIRELESS_CALL_MILLIS, voiceLossRecovery = recovery)
        val renderer = AndroidMediaSink::class.java
            .getDeclaredMethod("audioRenderer", AudioStreamId::class.java, AudioFormat::class.java)
            .apply { isAccessible = true }
            .invoke(sink, AudioStreamId(100, audioType), AudioFormat(AudioCodecKind.OPUS, 48_000, 1, 100, audioType))!!
        try {
            call(renderer, "createTrack")
            return type.getDeclaredField("startThresholdBytes").apply { isAccessible = true }.getInt(renderer) * 1_000 / (48_000 * 2)
        } finally {
            call(renderer, "release")
            sink.close()
        }
    }

    private fun call(renderer: Any, name: String) {
        type.getDeclaredMethod(name).apply { isAccessible = true }.invoke(renderer)
    }
}
