package com.shilapi.xcertplay.media

import android.Manifest
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/** Tests experimental Monjaro KX11 call mode: off, on, refused/fallback, focus cleanup, and uplink filter. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class MonjaroCallModeTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(AudioManager::class.java)
    private val telephony = AudioStreamId(100, "telephony")

    @Before
    fun setUp() {
        EcarxCarPlayCall.resetForTest()
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.MODIFY_AUDIO_SETTINGS)
    }

    @After
    fun tearDown() {
        EcarxCarPlayCall.resetForTest()
        ShadowAudioRecord.clearSource()
    }

    @Test
    fun factoryPresetsAndPlaybackUsagesFollowCallRate() {
        assertEquals(13, EcarxCallMicrophone.factoryCallPreset(8_000))
        assertEquals(15, EcarxCallMicrophone.factoryCallPreset(16_000))
        assertEquals(25, EcarxCallMicrophone.factoryCallPreset(24_000))
        assertEquals(17, EcarxCallMicrophone.factoryCallPreset(32_000))
        assertEquals(19, EcarxCallMicrophone.factoryCallPreset(48_000))
        assertNull(EcarxCallMicrophone.factoryCallPreset(44_100))
        assertEquals(1, EcarxCallMicrophone.FACTORY_DEVICE_ID)

        assertEquals(45 to 30, EcarxCarPlayCall.factoryPlayback(8_000))
        assertEquals(47 to 32, EcarxCarPlayCall.factoryPlayback(16_000))
        assertEquals(49 to 34, EcarxCarPlayCall.factoryPlayback(32_000))
        assertEquals(51 to 36, EcarxCarPlayCall.factoryPlayback(48_000))
    }

    @Test
    fun callModeOffDoesNotEnableOrRunEcarxCallPath() {
        EcarxCarPlayCall.monjaroDetected = { true }
        assertFalse(EcarxCarPlayCall.isEnabled { false })
        assertEquals(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            telephonyMicrophoneSource(
                speakerphoneCall = false,
                carPhoneState = false,
                geelyHeadUnit = false,
                monjaroCallMode = false,
                sampleRate = 48_000,
            ),
        )

        // With setting off, starting a call never acquires ECARX phone focus.
        val sink = AndroidMediaSink(context = context, monjaroCallMode = { false })
        try {
            sink.onAudioStarted(telephony, AudioFormat(AudioCodecKind.LPCM, 16_000, 1, 100, "telephony"), 0)
            assertFalse(EcarxCarPlayCall.isFocusHeld())
            assertNull(shadowOf(manager).lastAudioFocusRequest)
        } finally {
            sink.close()
        }
    }

    @Test
    fun callModeNeverEnablesOffMonjaroEvenWhenSettingIsOn() {
        EcarxCarPlayCall.monjaroDetected = { false }
        assertFalse(EcarxCarPlayCall.isEnabled { true })
    }

    @Test
    fun callModeOnAcquiresFocusAndAlwaysReleasesOnStopAndSessionClose() {
        EcarxCarPlayCall.monjaroDetected = { true }
        EcarxCarPlayCall.attributesOverride = { _, _ ->
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        }
        shadowOf(manager).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)

        assertTrue(EcarxCarPlayCall.isEnabled { true })
        assertEquals(
            19,
            telephonyMicrophoneSource(
                speakerphoneCall = false,
                carPhoneState = false,
                geelyHeadUnit = false,
                monjaroCallMode = true,
                sampleRate = 48_000,
            ),
        )
        assertEquals(
            15,
            telephonyMicrophoneSource(
                speakerphoneCall = false,
                carPhoneState = false,
                geelyHeadUnit = false,
                monjaroCallMode = true,
                sampleRate = 16_000,
            ),
        )

        // Focus acquired before playback and released when audio stops without a microphone.
        val sink = AndroidMediaSink(context = context, monjaroCallMode = { true })
        try {
            sink.onAudioStarted(telephony, AudioFormat(AudioCodecKind.LPCM, 16_000, 1, 100, "telephony"), 0)
            assertTrue(EcarxCarPlayCall.isFocusHeld())
            assertNotNull(shadowOf(manager).lastAudioFocusRequest)
            sink.onAudioStopped(telephony)
            assertFalse(EcarxCarPlayCall.isFocusHeld())

            // Re-acquire and verify sink.close() releases focus even if the call never stopped cleanly.
            sink.onAudioStarted(telephony, AudioFormat(AudioCodecKind.LPCM, 16_000, 1, 100, "telephony"), 0)
            assertTrue(EcarxCarPlayCall.isFocusHeld())
        } finally {
            sink.close()
        }
        assertFalse(EcarxCarPlayCall.isFocusHeld())
    }

    @Test
    fun refusedFocusOrMissingHiddenApiFallsBackCleanlyWithinTheSameCall() {
        EcarxCarPlayCall.monjaroDetected = { true }
        // Hidden API unavailable -> begin() returns false without holding focus.
        EcarxCarPlayCall.attributesOverride = { _, _ -> null }
        assertFalse(EcarxCarPlayCall.begin(manager))
        assertFalse(EcarxCarPlayCall.isFocusHeld())

        // Focus refused by AudioManager -> begin() returns false and sink falls back to standard mic path.
        EcarxCarPlayCall.attributesOverride = { _, _ ->
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        }
        shadowOf(manager).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val diagnostics = CopyOnWriteArrayList<String>()
        val captured = AtomicReference<AudioRecord?>()
        val started = CountDownLatch(1)
        ShadowAudioRecord.setSourceProvider { record ->
            captured.set(record)
            started.countDown()
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(buffer: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                    Thread.sleep(5)
                    return 0
                }
            }
        }
        val sink = AndroidMediaSink(context = context, onAudioDiagnostic = diagnostics::add, monjaroCallMode = { true })
        try {
            sink.startMicrophoneAndWait(telephony, micConfig(16_000))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertFalse(EcarxCarPlayCall.isFocusHeld())
            assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, captured.get()!!.audioSource)
            assertTrue(diagnostics.any { it.contains("KX11 call mode unavailable; falling back") })
        } finally {
            sink.close()
        }
        assertFalse(EcarxCarPlayCall.isFocusHeld())
    }

    @Test
    fun refusedEcarxMicrophoneFallsBackToStandardCallSourceWithinSameCall() {
        val attempts = CopyOnWriteArrayList<Pair<Int, Int>>()
        val readCount = AtomicInteger()
        val fallbackStarted = CountDownLatch(1)
        val factory = MicrophoneRecorderFactory { source, sampleRate, _, _ ->
            attempts += source to sampleRate
            if (EcarxCallMicrophone.isEcarxPreset(source)) {
                throw UnsupportedOperationException("AAudio preset $source refused")
            }
            object : MicrophoneRecorder {
                @Volatile private var recording = false
                override val state = AudioRecord.STATE_INITIALIZED
                override val recordingState get() = if (recording) AudioRecord.RECORDSTATE_RECORDING else AudioRecord.RECORDSTATE_STOPPED
                override val audioSessionId = 42
                override fun routedDeviceType(): Int? = null
                override fun startRecording() {
                    recording = true
                    fallbackStarted.countDown()
                }
                override fun stop() { recording = false }
                override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
                    readCount.incrementAndGet()
                    Thread.sleep(5)
                    return 0
                }
                override fun timestamp(into: AudioTimestamp) = false
                override fun release() { recording = false }
            }
        }
        val uplink = MicrophoneUplink(
            config = micConfig(48_000, codec = AudioCodecKind.OPUS, opusClockRate = 16_000),
            recorderFactory = factory,
            monjaroCallMode = true,
        )
        try {
            assertTrue(uplink.start())
            assertTrue(fallbackStarted.await(5, TimeUnit.SECONDS))
            assertEquals(
                listOf(15 to 16_000, MediaRecorder.AudioSource.VOICE_COMMUNICATION to 48_000),
                attempts,
            )
        } finally {
            uplink.close()
        }
    }

    @Test
    fun callUplinkFilterCutsLowRumblePassesSpeechAndLimitsPeaks() {
        val rate = 48_000
        fun tone(hz: Double, amplitude: Double): ByteArray {
            val n = rate / 2
            val out = ByteArray(n * 2)
            for (i in 0 until n) {
                val v = (sin(2 * PI * hz * i / rate) * amplitude * 32767).toInt()
                out[2 * i] = v.toByte()
                out[2 * i + 1] = (v shr 8).toByte()
            }
            return out
        }
        fun rms(pcm: ByteArray): Double {
            var sum = 0.0
            var count = 0
            var i = (rate / 10) * 2
            while (i + 1 < pcm.size) {
                val v = ((pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)).toShort().toDouble()
                sum += v * v
                count++
                i += 2
            }
            return sqrt(sum / count)
        }

        val rumble = tone(60.0, 0.3)
        val rumbleBefore = rms(rumble)
        CallUplinkFilter(rate, 1).process(rumble)
        assertTrue(rms(rumble) < rumbleBefore / 4)

        val speech = tone(1000.0, 0.3)
        val speechBefore = rms(speech)
        CallUplinkFilter(rate, 1).process(speech)
        assertTrue(rms(speech) > speechBefore * 0.89)

        assertEquals(0.5, CallUplinkFilter.limit(0.5), 1e-9)
        assertTrue(CallUplinkFilter.limit(0.99) in 0.7..0.99)
        assertTrue(CallUplinkFilter.limit(-2.0) > -1.0)
    }

    private fun micConfig(
        sampleRate: Int,
        codec: AudioCodecKind = AudioCodecKind.LPCM,
        opusClockRate: Int = sampleRate,
    ) = MicrophoneConfig(
        audioType = "telephony",
        sampleRate = sampleRate,
        channels = 1,
        payloadType = 100,
        frameMillis = 20,
        host = InetAddress.getLoopbackAddress(),
        port = 9,
        key = ByteArray(32),
        codec = codec,
        opusClockRate = opusClockRate,
    )
}
