package com.shilapi.xcertplay.media

import java.io.ByteArrayOutputStream
import org.concentus.OpusDecoder

/**
 * Decodes wireless voice Opus streams (telephony and speech recognition) in software using
 * Concentus so that up to [MAX_CONCEALED_PACKETS] consecutive lost packets are concealed from the
 * preceding speech instead of playing as silence clicks.
 *
 * Adapted from harms-danil/DiPlay-Monjaro, GPL-3.0.
 *
 * Not thread-safe: the audio renderer's worker thread owns it. After [MAX_FAILURES] decode errors
 * [gaveUp] becomes permanently true and the renderer falls back to MediaCodec for the rest of the
 * stream.
 */
internal class VoiceLossConcealer(
    sampleRate: Int,
    private val channels: Int,
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
    create: () -> OpusDecoder = { OpusDecoder(sampleRate, channels) },
) {
    private val decoder: OpusDecoder = create()
    private val samples = ShortArray(MAX_FRAME_SAMPLES * channels)
    private var lastStatsNanos = 0L

    /** Samples per channel of the last decoded frame, repeated for PLC; starts at 20 ms. */
    var frameSamples: Int = (sampleRate / 50).coerceIn(1, MAX_FRAME_SAMPLES)
        private set
    var decoded = 0
        private set
    var concealed = 0
        private set
    var failures = 0
        private set
    var shortPackets = 0
        private set

    val gaveUp: Boolean
        get() = shouldFallBack(failures)

    /**
     * Produces little-endian 16-bit PCM for up to [MAX_CONCEALED_PACKETS] concealed frames
     * preceding [packet] (from [lostBefore]) followed by the decoded [packet] itself, or null when
     * no PCM was produced.
     */
    fun decode(packet: ByteArray, offset: Int, length: Int, lostBefore: Int): ByteArray? {
        if (gaveUp) return null
        val out = ByteArrayOutputStream()
        repeat(concealCount(lostBefore)) {
            val count = try {
                decoder.decode(null, 0, 0, samples, 0, frameSamples, false)
            } catch (error: Exception) {
                recordFailure(error)
                return out.toByteArray().takeIf { it.isNotEmpty() }
            } catch (error: AssertionError) {
                // Concentus checks the reference library's debug assertions and throws an Error (#865).
                recordFailure(error)
                return out.toByteArray().takeIf { it.isNotEmpty() }
            }
            if (count <= 0) {
                failures++
                return out.toByteArray().takeIf { it.isNotEmpty() }
            }
            concealed++
            writePcm16Le(out, count)
        }
        if (length < MIN_OPUS_PACKET_BYTES || offset < 0 || offset + length > packet.size) {
            shortPackets++
            return out.toByteArray().takeIf { it.isNotEmpty() }
        }
        val count = try {
            decoder.decode(packet, offset, length, samples, 0, MAX_FRAME_SAMPLES, false)
        } catch (error: Exception) {
            recordFailure(error)
            return out.toByteArray().takeIf { it.isNotEmpty() }
        } catch (error: AssertionError) {
            recordFailure(error)
            return out.toByteArray().takeIf { it.isNotEmpty() }
        }
        if (count <= 0) {
            failures++
            return out.toByteArray().takeIf { it.isNotEmpty() }
        }
        frameSamples = count
        decoded++
        writePcm16Le(out, count)
        return out.toByteArray()
    }

    /** Returns a periodic diagnostic summary when [STATS_INTERVAL_NANOS] have elapsed, or when [force] is set. */
    fun statsLineIfDue(audioType: String, nowNanos: Long, force: Boolean = false): String? {
        if (lastStatsNanos == 0L) lastStatsNanos = nowNanos
        if (!force && nowNanos - lastStatsNanos < STATS_INTERVAL_NANOS) return null
        lastStatsNanos = nowNanos
        return "Audio: voice concealment audioType=$audioType decoded=$decoded " +
            "concealed=$concealed failures=$failures frameSamples=$frameSamples"
    }

    private fun recordFailure(error: Throwable) {
        failures++
        if (failures <= MAX_REPORTED_FAILURES) {
            onError("audio Concentus decode failed", error)
        }
    }

    private fun writePcm16Le(out: ByteArrayOutputStream, sampleCount: Int) {
        val totalSamples = sampleCount * channels
        val bytes = ByteArray(totalSamples * 2)
        for (index in 0 until totalSamples) {
            val value = samples[index].toInt()
            bytes[index * 2] = (value and 0xff).toByte()
            bytes[index * 2 + 1] = ((value ushr 8) and 0xff).toByte()
        }
        out.write(bytes)
    }

    companion object {
        const val DEFAULT_FRAME_SAMPLES = 960
        /** 120 ms at 48 kHz, the longest Opus frame. */
        const val MAX_FRAME_SAMPLES = 5760
        const val MAX_CONCEALED_PACKETS = 6
        const val MAX_FAILURES = 5
        const val MIN_OPUS_PACKET_BYTES = 2
        const val STATS_INTERVAL_NANOS = 10_000_000_000L
        private const val MAX_REPORTED_FAILURES = 3
        private val OPUS_SAMPLE_RATES = setOf(8_000, 12_000, 16_000, 24_000, 48_000)

        /** Caps concealed packets per gap so long pauses do not synthesize runaway audio. */
        fun concealCount(lostBefore: Int): Int = lostBefore.coerceIn(0, MAX_CONCEALED_PACKETS)

        /** True once cumulative failures reach [MAX_FAILURES] and MediaCodec should take over for good. */
        fun shouldFallBack(failures: Int): Boolean = failures >= MAX_FAILURES

        /** Opus decodes at these rates and channel counts only. */
        fun supports(sampleRate: Int, channels: Int): Boolean =
            sampleRate in OPUS_SAMPLE_RATES && channels in 1..2
    }
}
