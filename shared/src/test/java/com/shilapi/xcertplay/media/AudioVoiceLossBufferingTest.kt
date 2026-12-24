package com.shilapi.xcertplay.media

import android.media.AudioAttributes
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCrypto
import android.media.MediaFormat
import android.view.Surface
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import java.nio.ByteBuffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaCodec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, shadows = [AudioVoiceLossBufferingTest.TestTrack::class])
class AudioVoiceLossBufferingTest {

    private object PassThroughCodec : ShadowMediaCodec.CodecConfig.Codec {
        override fun process(input: ByteBuffer, output: ByteBuffer) = Unit
        override fun onConfigured(format: MediaFormat?, surface: Surface?, crypto: MediaCrypto?, flags: Int) = Unit
    }

    @Before
    fun setUp() {
        ShadowMediaCodec.addDecoder(
            MediaFormat.MIMETYPE_AUDIO_OPUS,
            ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024, PassThroughCodec),
        )
        TestTrack.headPosition = 0
        TestTrack.underruns = 0
        TestTrack.playing = true
    }

    @After
    fun tearDown() {
        ShadowMediaCodec.clearCodecs()
    }

    @Test
    fun voiceLossBufferedStaysTrueAndStillRebuffersAfterConcealmentFallsBack() {
        val reports = mutableListOf<String>()
        val sink = AndroidMediaSink(
            callBufferMillis = MediaAudioBuffer.WIRELESS_CALL_MILLIS,
            onAudioDiagnostic = reports::add,
            voiceLossRecovery = true,
        )
        val format = AudioFormat(AudioCodecKind.OPUS, 48_000, 1, 100, "speechrecognition")
        val renderer = createRenderer(sink, AudioStreamId(100, "speechrecognition"), format)
        val type = Class.forName("com.shilapi.xcertplay.media.AudioRenderer")

        fun set(name: String, value: Any?) =
            type.getDeclaredField(name).apply { isAccessible = true }.set(renderer, value)
        fun get(name: String): Any? =
            type.getDeclaredField(name).apply { isAccessible = true }.get(renderer)

        val plan = MediaAudioBuffer.plan(
            isMedia = false,
            sampleRate = 48_000,
            channels = 1,
            minBufferBytes = 3_840,
            mediaMillis = MediaAudioBuffer.DEFAULT_MILLIS,
            callMillis = MediaAudioBuffer.VOICE_LOSS_RESERVE_MILLIS,
        )
        val threshold = MediaAudioBuffer.startBytesFor(plan.startBytes, plan.trackBufferBytes, 2_048)
        val track = buildMonoTrack(plan.trackBufferBytes)

        try {
            assertTrue(get("voiceLossConcealment") as Boolean)
            assertTrue(get("voiceLossBuffered") as Boolean)

            val startedConcealer = type.getDeclaredMethod("startVoiceConcealer")
                .apply { isAccessible = true }
                .invoke(renderer) as Boolean
            assertTrue(startedConcealer)
            assertNotNull(get("concealer"))

            // Feed five invalid Opus packets (12-byte RTP header + malformed code-3 TOC) to force MediaCodec fallback.
            val packetClass = Class.forName("com.shilapi.xcertplay.media.AudioRenderer\$AudioPacket")
            val packetCtor = packetClass.declaredConstructors.single().apply { isAccessible = true }
            val handleMethod = type.getDeclaredMethod("handle", packetClass).apply { isAccessible = true }
            val malformedRtp = ByteArray(12) + byteArrayOf(0xff.toByte(), 0x00, 0x00)
            repeat(VoiceLossConcealer.MAX_FAILURES) { index ->
                val packet = packetCtor.newInstance(malformedRtp, index * 960, System.nanoTime())
                handleMethod.invoke(renderer, packet)
            }

            // Concealment is switched off and MediaCodec takes over, but voiceLossBuffered stays true.
            assertNull(get("concealer"))
            assertFalse(get("voiceLossConcealment") as Boolean)
            assertNotNull(get("codec"))
            assertTrue(get("voiceLossBuffered") as Boolean)
            assertTrue(
                reports.any {
                    it.contains("Audio: voice concealment disabled after ${VoiceLossConcealer.MAX_FAILURES} decoder failures")
                },
            )

            // Starve the voice track after fallback and verify maintainPlaybackBuffer still pauses to rebuffer.
            set("track", track)
            set("mappedChannel", AudioChannel.ASSISTANT)
            set("playbackStarted", true)
            set("underrunsAtPlaybackStart", 0)
            set("startThresholdBytes", threshold)
            set("bytesPerSecond", 48_000 * 2)
            set("lastPcmWriteNs", System.nanoTime())
            (get("bufferProgress") as AudioBufferProgress).written(threshold)

            TestTrack.headPosition = threshold / 2 // mono 16-bit (2 bytes/frame): all written bytes drained
            TestTrack.underruns = 1
            TestTrack.playing = true

            type.getDeclaredMethod("maintainPlaybackBuffer").apply { isAccessible = true }.invoke(renderer)

            assertFalse(TestTrack.playing)
            assertEquals(1, get("rebufferCount") as Int)
            assertTrue(reports.any { it.contains("Audio: rebuffer paused audioType=speechrecognition rebufferCount=1") })
        } finally {
            sink.close()
            (get("codec") as? MediaCodec)?.release()
            track.release()
        }
    }

    @Test
    fun voiceStreamWithoutRecoveryDoesNotSetVoiceLossBufferedOrRebuffer() {
        val reports = mutableListOf<String>()
        val sink = AndroidMediaSink(
            callBufferMillis = MediaAudioBuffer.WIRELESS_CALL_MILLIS,
            onAudioDiagnostic = reports::add,
            voiceLossRecovery = false,
        )
        val format = AudioFormat(AudioCodecKind.OPUS, 48_000, 1, 100, "speechrecognition")
        val renderer = createRenderer(sink, AudioStreamId(100, "speechrecognition"), format)
        val type = Class.forName("com.shilapi.xcertplay.media.AudioRenderer")

        fun set(name: String, value: Any?) =
            type.getDeclaredField(name).apply { isAccessible = true }.set(renderer, value)
        fun get(name: String): Any? =
            type.getDeclaredField(name).apply { isAccessible = true }.get(renderer)

        val threshold = 4 * 1024
        val track = buildMonoTrack(16 * 1024)

        try {
            assertFalse(get("voiceLossConcealment") as Boolean)
            assertFalse(get("voiceLossBuffered") as Boolean)

            set("track", track)
            set("mappedChannel", AudioChannel.ASSISTANT)
            set("playbackStarted", true)
            set("underrunsAtPlaybackStart", 0)
            set("startThresholdBytes", threshold)
            set("bytesPerSecond", 48_000 * 2)
            set("lastPcmWriteNs", System.nanoTime())
            (get("bufferProgress") as AudioBufferProgress).written(threshold)

            TestTrack.headPosition = threshold / 2
            TestTrack.underruns = 1
            TestTrack.playing = true

            type.getDeclaredMethod("maintainPlaybackBuffer").apply { isAccessible = true }.invoke(renderer)

            assertTrue(TestTrack.playing)
            assertEquals(0, get("rebufferCount") as Int)
            assertTrue(reports.none { it.contains("Audio: rebuffer paused") })
        } finally {
            sink.close()
            track.release()
        }
    }

    private fun createRenderer(sink: AndroidMediaSink, id: AudioStreamId, format: AudioFormat): Any =
        AndroidMediaSink::class.java
            .getDeclaredMethod("audioRenderer", AudioStreamId::class.java, AudioFormat::class.java)
            .apply { isAccessible = true }
            .invoke(sink, id, format)!!

    private fun buildMonoTrack(bufferSizeBytes: Int): AudioTrack =
        AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().build())
            .setAudioFormat(
                android.media.AudioFormat.Builder()
                    .setSampleRate(48_000)
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(bufferSizeBytes)
            .build()

    @Implements(AudioTrack::class)
    class TestTrack {
        @Implementation fun getPlaybackHeadPosition() = headPosition
        @Implementation fun getUnderrunCount() = underruns
        @Implementation fun pause() { playing = false }
        @Implementation fun play() { playing = true }
        @Implementation fun write(bytes: ByteArray, offset: Int, size: Int, mode: Int): Int = size

        companion object {
            var headPosition = 0
            var underruns = 0
            var playing = true
        }
    }
}
