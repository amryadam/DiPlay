package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.AudioCodecKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaAudioBufferTest {
    @Test
    fun `music buffers the chosen delay plus headroom`() {
        // 48 kHz stereo 16-bit = 192 000 bytes/s.
        val plan = MediaAudioBuffer.plan(true, 48_000, 2, minBufferBytes = 7_680, mediaMillis = 500)
        assertEquals(96_000, plan.startBytes)
        assertEquals(134_400, plan.trackBufferBytes)
    }

    @Test
    fun `all streams mapped to media receive the music buffer`() {
        val selection = AudioChannelMapper.map(
            "compatibility", 100, AudioChannelMappingMode.AUTOMOTIVE_BUS,
        )
        val plan = MediaAudioBuffer.plan(selection.channel == AudioChannel.MEDIA,
            48_000, 2, minBufferBytes = 7_680, mediaMillis = 500)
        assertEquals(96_000, plan.startBytes)
    }

    @Test
    fun `calls and prompts keep the low-latency buffer`() {
        val plan = MediaAudioBuffer.plan(false, 16_000, 1, minBufferBytes = 1_280, mediaMillis = 1000)
        assertEquals(4 * 1024, plan.startBytes)
        assertEquals(16 * 1024, plan.trackBufferBytes)
        val guidance = AudioChannelMapper.map("default", 100, AudioChannelMappingMode.AUTOMOTIVE_BUS)
        assertEquals(plan, MediaAudioBuffer.plan(guidance.channel == AudioChannel.MEDIA,
            16_000, 1, minBufferBytes = 1_280, mediaMillis = 1000))
    }

    @Test
    fun `wireless calls start with the call delay plus headroom`() {
        // 48 kHz mono call: 96 bytes per ms.
        val plan = MediaAudioBuffer.plan(false, 48_000, 1, minBufferBytes = 3_840, mediaMillis = 1000,
            callMillis = MediaAudioBuffer.callMillis(wireless = true))
        assertEquals(11_520, plan.startBytes)
        assertEquals(30_720, plan.trackBufferBytes)
    }

    @Test
    fun `wired calls keep the low-latency buffer`() {
        assertEquals(0, MediaAudioBuffer.callMillis(wireless = false))
        val lowLatency = MediaAudioBuffer.plan(false, 48_000, 1, minBufferBytes = 3_840, mediaMillis = 1000)
        assertEquals(lowLatency, MediaAudioBuffer.plan(false, 48_000, 1, minBufferBytes = 3_840, mediaMillis = 1000,
            callMillis = MediaAudioBuffer.callMillis(wireless = false)))
    }

    @Test
    fun `stereo calls count both channels`() {
        // 48 kHz stereo: 192 bytes per ms.
        val plan = MediaAudioBuffer.plan(false, 48_000, 2, minBufferBytes = 3_840, mediaMillis = 1000, callMillis = 120)
        assertEquals(23_040, plan.startBytes)
        assertEquals(61_440, plan.trackBufferBytes)
    }

    @Test
    fun `the call delay leaves music alone`() {
        assertEquals(MediaAudioBuffer.plan(true, 48_000, 2, minBufferBytes = 7_680, mediaMillis = 500),
            MediaAudioBuffer.plan(true, 48_000, 2, minBufferBytes = 7_680, mediaMillis = 500, callMillis = 120))
    }

    @Test
    fun `the call delay never undercuts the device minimum`() {
        val plan = MediaAudioBuffer.plan(false, 48_000, 1, minBufferBytes = 20_000, mediaMillis = 300, callMillis = 120)
        assertEquals(20_000, plan.startBytes)
        assertEquals(80_000, plan.trackBufferBytes)
    }

    @Test
    fun `wired presets step by 50 ms up to 200 ms, then by 100 ms up to 1000 ms`() {
        assertEquals(listOf(50, 100, 150, 200, 300, 400, 500, 600, 700, 800, 900, 1000), MediaAudioBuffer.wiredPresets)
        assertEquals(MediaAudioBuffer.DEFAULT_MILLIS, MediaAudioBuffer.wiredPresets[4])
        assertEquals(MediaAudioBuffer.MOST_STABLE_MILLIS, MediaAudioBuffer.wiredPresets.last())
    }

    @Test
    fun `wireless keeps the classic presets`() {
        assertEquals(listOf(300, 500, 1000), MediaAudioBuffer.wirelessPresets)
        assertEquals(MediaAudioBuffer.DEFAULT_MILLIS, MediaAudioBuffer.sanitizeWireless(50))
        assertEquals(MediaAudioBuffer.DEFAULT_MILLIS, MediaAudioBuffer.sanitizeWireless(400))
        assertEquals(50, MediaAudioBuffer.sanitizeWired(50))
    }

    @Test
    fun `delays saved by earlier versions stay selected`() {
        for (millis in listOf(300, 500, 1000)) {
            assertEquals(millis, MediaAudioBuffer.sanitize(millis))
            assertEquals(millis, MediaAudioBuffer.sanitizeWireless(millis))
            assertEquals(millis, MediaAudioBuffer.sanitizeWired(millis))
        }
    }

    @Test
    fun `shortest music buffer still keeps the low-latency floor and headroom`() {
        val plan = MediaAudioBuffer.plan(true, 48_000, 2, minBufferBytes = 7_680, mediaMillis = 50)
        assertEquals(9_600, plan.startBytes)
        assertEquals(48_000, plan.trackBufferBytes)
        // A device minimum above the preset wins over it.
        assertEquals(15_360, MediaAudioBuffer.plan(true, 48_000, 2, minBufferBytes = 15_360, mediaMillis = 50).startBytes)
    }

    @Test
    fun `unknown delay falls back to the default`() {
        assertEquals(MediaAudioBuffer.DEFAULT_MILLIS, MediaAudioBuffer.sanitize(250))
        assertEquals(57_600, MediaAudioBuffer.plan(true, 48_000, 2, 7_680, mediaMillis = 42).startBytes)
    }

    @Test
    fun `start level stays below a smaller granted buffer`() {
        assertEquals(98_000, MediaAudioBuffer.startBytesFor(192_000, 100_000, 2_048 - 48))
        assertEquals(57_600, MediaAudioBuffer.startBytesFor(57_600, 134_400, 2_048))
        assertEquals(57_600, MediaAudioBuffer.startBytesFor(57_600, 0, 2_048))
    }

    @Test
    fun `only OPUS calls and Siri get voice loss buffering when recovery is enabled`() {
        assertTrue(MediaAudioBuffer.voiceLossBuffering(true, "telephony", AudioCodecKind.OPUS))
        assertTrue(MediaAudioBuffer.voiceLossBuffering(true, "speechrecognition", AudioCodecKind.OPUS))

        // Other codecs never use voice-loss buffering even for voice streams.
        for (codec in listOf(AudioCodecKind.LPCM, AudioCodecKind.AAC_LC)) {
            assertFalse(MediaAudioBuffer.voiceLossBuffering(true, "telephony", codec))
            assertFalse(MediaAudioBuffer.voiceLossBuffering(true, "speechrecognition", codec))
        }

        // Non-voice audio types never use voice-loss buffering even when encoded with OPUS.
        for (audioType in listOf("media", "default", "alert", "compatibility")) {
            assertFalse(MediaAudioBuffer.voiceLossBuffering(true, audioType, AudioCodecKind.OPUS))
        }

        // With recovery off (other cars and default setting), nothing gets voice-loss buffering.
        for (codec in listOf(AudioCodecKind.OPUS, AudioCodecKind.LPCM, AudioCodecKind.AAC_LC)) {
            for (audioType in listOf("telephony", "speechrecognition", "media", "default")) {
                assertFalse(MediaAudioBuffer.voiceLossBuffering(false, audioType, codec))
            }
        }
    }

    @Test
    fun `voice reserve keeps 120 ms for wireless calls, gives 100 ms to Siri, and leaves values unchanged when off`() {
        val wirelessCall = MediaAudioBuffer.callMillis(wireless = true)
        assertEquals(120, wirelessCall)
        assertEquals(100, MediaAudioBuffer.VOICE_LOSS_RESERVE_MILLIS)

        // Calls keep upstream's 120 ms wireless reserve (never lowered to 100 ms), and raise smaller reserves to 100 ms.
        assertEquals(120, MediaAudioBuffer.voiceReserveMillis("telephony", wirelessCall, voiceLossBuffered = true))
        assertEquals(100, MediaAudioBuffer.voiceReserveMillis("telephony", 0, voiceLossBuffered = true))
        assertEquals(100, MediaAudioBuffer.voiceReserveMillis("telephony", 60, voiceLossBuffered = true))

        // Siri gets 100 ms with voice loss buffering, independent of the call reserve.
        assertEquals(100, MediaAudioBuffer.voiceReserveMillis("speechrecognition", wirelessCall, voiceLossBuffered = true))
        assertEquals(100, MediaAudioBuffer.voiceReserveMillis("speechrecognition", 0, voiceLossBuffered = true))

        // When off, existing behaviour is unchanged.
        assertEquals(120, MediaAudioBuffer.voiceReserveMillis("telephony", wirelessCall, voiceLossBuffered = false))
        assertEquals(0, MediaAudioBuffer.voiceReserveMillis("telephony", 0, voiceLossBuffered = false))
        assertEquals(0, MediaAudioBuffer.voiceReserveMillis("telephony", -10, voiceLossBuffered = false))
        assertEquals(0, MediaAudioBuffer.voiceReserveMillis("speechrecognition", wirelessCall, voiceLossBuffered = false))

        for (audioType in listOf("media", "default", "alert")) {
            assertEquals(0, MediaAudioBuffer.voiceReserveMillis(audioType, wirelessCall, voiceLossBuffered = true))
            assertEquals(0, MediaAudioBuffer.voiceReserveMillis(audioType, wirelessCall, voiceLossBuffered = false))
        }
    }

    @Test
    fun `Siri with voice loss buffering plans 100 ms start plus headroom at 48 kHz mono and 24 kHz`() {
        val siriReserve = MediaAudioBuffer.voiceReserveMillis(
            audioType = "speechrecognition",
            callBufferMillis = MediaAudioBuffer.WIRELESS_CALL_MILLIS,
            voiceLossBuffered = true,
        )
        assertEquals(100, siriReserve)

        // 48 kHz mono 16-bit = 96 bytes/ms -> 100 ms start = 9 600 bytes, 300 ms track = 28 800 bytes.
        val plan48kMono = MediaAudioBuffer.plan(
            isMedia = false,
            sampleRate = 48_000,
            channels = 1,
            minBufferBytes = 3_840,
            mediaMillis = 1000,
            callMillis = siriReserve,
        )
        assertEquals(9_600, plan48kMono.startBytes)
        assertEquals(28_800, plan48kMono.trackBufferBytes)

        // 24 kHz mono 16-bit = 48 bytes/ms -> 100 ms start = 4 800 bytes; 300 ms (14 400) floors at 16 KiB.
        val plan24kMono = MediaAudioBuffer.plan(
            isMedia = false,
            sampleRate = 24_000,
            channels = 1,
            minBufferBytes = 1_920,
            mediaMillis = 1000,
            callMillis = siriReserve,
        )
        assertEquals(4_800, plan24kMono.startBytes)
        assertEquals(16 * 1024, plan24kMono.trackBufferBytes)

        // 24 kHz stereo 16-bit = 96 bytes/ms -> 100 ms start = 9 600 bytes, 300 ms track = 28 800 bytes.
        val plan24kStereo = MediaAudioBuffer.plan(
            isMedia = false,
            sampleRate = 24_000,
            channels = 2,
            minBufferBytes = 3_840,
            mediaMillis = 1000,
            callMillis = siriReserve,
        )
        assertEquals(9_600, plan24kStereo.startBytes)
        assertEquals(28_800, plan24kStereo.trackBufferBytes)

        // Without voice loss buffering, Siri keeps the low-latency floor.
        val lowLatencySiri = MediaAudioBuffer.plan(
            isMedia = false,
            sampleRate = 48_000,
            channels = 1,
            minBufferBytes = 3_840,
            mediaMillis = 1000,
            callMillis = MediaAudioBuffer.voiceReserveMillis(
                audioType = "speechrecognition",
                callBufferMillis = MediaAudioBuffer.WIRELESS_CALL_MILLIS,
                voiceLossBuffered = false,
            ),
        )
        assertEquals(4 * 1024, lowLatencySiri.startBytes)
        assertEquals(16 * 1024, lowLatencySiri.trackBufferBytes)
    }

    @Test
    fun `rebuffers enables underrun rebuffering for media and voice-loss-buffered streams only`() {
        assertTrue(MediaAudioBuffer.rebuffers(isMedia = true, voiceLossBuffered = false))
        assertTrue(MediaAudioBuffer.rebuffers(isMedia = true, voiceLossBuffered = true))
        assertTrue(MediaAudioBuffer.rebuffers(isMedia = false, voiceLossBuffered = true))
        assertFalse(MediaAudioBuffer.rebuffers(isMedia = false, voiceLossBuffered = false))
    }

    @Test
    fun `starved voice stream rebuffers with voice loss buffering and not without it`() {
        // 48 kHz mono 16-bit voice stream: frameBytes = 2, 100 ms start = 9 600 bytes, floor = 4 800 bytes.
        val startBytes = 9_600
        val floorBytes = startBytes / 2L

        val buffered = AudioBufferProgress(frameBytes = 2)
        buffered.written(startBytes)
        // 1 000 frames played (2 000 bytes) leaves 7 600 bytes queued > 4 800 floor: still playing.
        assertFalse(
            buffered.shouldRebuffer(
                MediaAudioBuffer.rebuffers(isMedia = false, voiceLossBuffered = true),
                playing = true,
                underrunSinceStart = true,
                compressedQueueEmpty = true,
                rawHead = 1_000,
                floorBytes = floorBytes,
            ),
        )
        // 4 000 frames played (8 000 bytes) leaves 1 600 bytes queued <= 4 800 floor: rebuffers.
        assertTrue(
            buffered.shouldRebuffer(
                MediaAudioBuffer.rebuffers(isMedia = false, voiceLossBuffered = true),
                playing = true,
                underrunSinceStart = true,
                compressedQueueEmpty = true,
                rawHead = 4_000,
                floorBytes = floorBytes,
            ),
        )

        // Same starved voice stream without voice loss buffering does not rebuffer.
        val unbuffered = AudioBufferProgress(frameBytes = 2)
        unbuffered.written(startBytes)
        assertFalse(
            unbuffered.shouldRebuffer(
                MediaAudioBuffer.rebuffers(isMedia = false, voiceLossBuffered = false),
                playing = true,
                underrunSinceStart = true,
                compressedQueueEmpty = true,
                rawHead = 4_000,
                floorBytes = floorBytes,
            ),
        )
    }
}
