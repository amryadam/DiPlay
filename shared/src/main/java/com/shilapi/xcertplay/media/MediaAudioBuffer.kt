package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.AudioCodecKind

/**
 * Jitter buffer for streams mapped to the media channel. Wireless CarPlay delivers audio over the same Wi-Fi link as
 * video; radio gaps of several hundred milliseconds are normal, so music needs a buffer that
 * outlasts them. Siri and navigation prompts keep the small low-latency buffer by default; calls keep it over USB
 * and start a little later over Wi-Fi ([WIRELESS_CALL_MILLIS]). When voice loss recovery is active (wireless OPUS
 * calls and Siri on the Monjaro KX11), those voice streams keep at least [VOICE_LOSS_RESERVE_MILLIS] and rebuffer
 * after an underrun just like music.
 * Wireless and wired USB keep separate settings. Wireless offers the classic presets that outlast Wi-Fi gaps.
 * Wired USB has no radio gaps, so it also offers short presets that let music start and pause sooner.
 * The device minimum AudioTrack size can still make the real buffer longer than a short preset.
 */
object MediaAudioBuffer {
    const val DEFAULT_MILLIS = 300
    const val MOST_STABLE_MILLIS = 1000
    val wirelessPresets = listOf(DEFAULT_MILLIS, 500, MOST_STABLE_MILLIS)
    val wiredPresets = listOf(50, 100, 150, 200) + (DEFAULT_MILLIS..MOST_STABLE_MILLIS step 100)
    /** Every delay a session can use; [plan] accepts any of them. */
    val presets = (wiredPresets + wirelessPresets).distinct().sorted()

    private const val HEADROOM_MILLIS = 200 // room above the start level so bursts after a gap fit
    private const val MIN_TRACK_BUFFER_BYTES = 16 * 1024
    private const val MIN_START_BUFFER_BYTES = 4 * 1024

    fun sanitize(millis: Int): Int = millis.takeIf { it in presets } ?: DEFAULT_MILLIS
    fun sanitizeWireless(millis: Int): Int = millis.takeIf { it in wirelessPresets } ?: DEFAULT_MILLIS
    fun sanitizeWired(millis: Int): Int = millis.takeIf { it in wiredPresets } ?: DEFAULT_MILLIS

    data class Plan(val trackBufferBytes: Int, val startBytes: Int)

    /**
     * Over Wi-Fi the iPhone sent call audio in bursts about 60 ms apart (Geely Monjaro, ECARX KX11, car hotspot),
     * and the low-latency start level (about 40 ms) ran dry after each burst: WhatsApp calls broke up.
     * Without voice loss recovery only the first fill gets it, with no rebuffering after a longer gap; with
     * voice loss recovery active (wireless OPUS calls and Siri), those voice streams keep at least
     * [VOICE_LOSS_RESERVE_MILLIS] and rebuffer after an underrun like music, while short Siri utterances
     * below the start level still play through the tail timeout.
     */
    const val WIRELESS_CALL_MILLIS = 120

    /** Minimum start reserve for wireless OPUS calls and Siri when voice loss recovery is active. */
    const val VOICE_LOSS_RESERVE_MILLIS = 100

    /** The call start level for a session: [WIRELESS_CALL_MILLIS] over Wi-Fi, the low-latency level over USB. */
    fun callMillis(wireless: Boolean): Int = if (wireless) WIRELESS_CALL_MILLIS else 0

    /**
     * Whether a stream uses voice-loss buffering (start reserve and underrun rebuffering): only wireless OPUS
     * telephony and speech recognition when [voiceLossRecovery] is enabled.
     */
    fun voiceLossBuffering(voiceLossRecovery: Boolean, audioType: String, codec: AudioCodecKind): Boolean =
        voiceLossRecovery &&
            codec == AudioCodecKind.OPUS &&
            (audioType == "telephony" || audioType == "speechrecognition")

    /**
     * Start reserve in milliseconds for a non-media stream.
     * Telephony keeps [callBufferMillis], raised to at least [VOICE_LOSS_RESERVE_MILLIS] when
     * [voiceLossBuffered] is true; speech recognition gets [VOICE_LOSS_RESERVE_MILLIS] only when
     * [voiceLossBuffered] is true. Every other stream keeps the low-latency buffer (0).
     */
    fun voiceReserveMillis(audioType: String, callBufferMillis: Int, voiceLossBuffered: Boolean): Int = when (audioType) {
        "telephony" -> {
            val base = callBufferMillis.coerceAtLeast(0)
            if (voiceLossBuffered) maxOf(base, VOICE_LOSS_RESERVE_MILLIS) else base
        }
        "speechrecognition" -> if (voiceLossBuffered) VOICE_LOSS_RESERVE_MILLIS else 0
        else -> 0
    }

    /** Whether a stream pauses and refills to its start level after a hardware underrun. */
    fun rebuffers(isMedia: Boolean, voiceLossBuffered: Boolean): Boolean = isMedia || voiceLossBuffered

    /**
     * AudioTrack capacity and the amount to queue before play() for one output stream. [callMillis] above
     * zero, passed for a non-media voice stream (a wireless call, or a wireless OPUS call/Siri stream with
     * voice loss recovery), queues at least that much before it starts, with the same headroom.
     */
    fun plan(isMedia: Boolean, sampleRate: Int, channels: Int, minBufferBytes: Int, mediaMillis: Int,
        callMillis: Int = 0): Plan {
        val lowLatency = Plan(
            trackBufferBytes = maxOf(minBufferBytes * 4, MIN_TRACK_BUFFER_BYTES),
            startBytes = maxOf(minBufferBytes, MIN_START_BUFFER_BYTES),
        )
        val bytesPerSecond = sampleRate.toLong() * channels.coerceIn(1, 2) * 2
        if (!isMedia) {
            if (callMillis <= 0) return lowLatency
            return Plan(
                trackBufferBytes = maxOf((bytesPerSecond * (callMillis + HEADROOM_MILLIS) / 1000).toInt(), lowLatency.trackBufferBytes),
                startBytes = maxOf((bytesPerSecond * callMillis / 1000).toInt(), lowLatency.startBytes),
            )
        }
        val start = (bytesPerSecond * sanitize(mediaMillis) / 1000).toInt()
        val capacity = (bytesPerSecond * (sanitize(mediaMillis) + HEADROOM_MILLIS) / 1000).toInt()
        return Plan(
            trackBufferBytes = maxOf(capacity, lowLatency.trackBufferBytes),
            startBytes = maxOf(start, lowLatency.startBytes),
        )
    }

    /**
     * The device may grant a smaller AudioTrack than requested. Writes block while the track is
     * paused and full, so the start level must stay below the real capacity or play() never runs.
     */
    fun startBytesFor(plannedStartBytes: Int, actualCapacityBytes: Int, writeChunkBytes: Int): Int {
        if (actualCapacityBytes <= 0) return plannedStartBytes
        return minOf(plannedStartBytes, actualCapacityBytes - writeChunkBytes).coerceAtLeast(writeChunkBytes)
    }
}
