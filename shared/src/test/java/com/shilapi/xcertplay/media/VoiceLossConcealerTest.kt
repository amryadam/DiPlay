package com.shilapi.xcertplay.media

import org.concentus.OpusApplication
import org.concentus.OpusDecoder
import org.concentus.OpusEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [VoiceLossConcealer].
 *
 * Adapted from harms-danil/DiPlay-Monjaro, GPL-3.0.
 */
class VoiceLossConcealerTest {
    private val rate = 48_000
    private val frame = 960 // 20 ms at 48 kHz

    private fun packets(count: Int): List<ByteArray> {
        val encoder = OpusEncoder(rate, 1, OpusApplication.OPUS_APPLICATION_VOIP)
        val out = ByteArray(1500)
        return (0 until count).map { n ->
            val pcm = ShortArray(frame) { i ->
                (8000 * Math.sin(2 * Math.PI * 300 * (n * frame + i) / rate)).toInt().toShort()
            }
            val length = encoder.encode(pcm, 0, frame, out, 0, out.size)
            out.copyOf(length)
        }
    }

    private fun decode(concealer: VoiceLossConcealer, packet: ByteArray, lost: Int) =
        concealer.decode(packet, 0, packet.size, lost)

    @Test
    fun eachPacketDecodesToOneFrameOfLittleEndianPcm() {
        val concealer = VoiceLossConcealer(rate, 1)
        packets(3).forEach { assertEquals(frame * 2, decode(concealer, it, 0)!!.size) }
        assertEquals(3, concealer.decoded)
        assertEquals(0, concealer.concealed)
        assertEquals(0, concealer.failures)
        assertFalse(concealer.gaveUp)
    }

    @Test
    fun lostPacketsAreConcealedInFrontOfTheNextPacket() {
        val concealer = VoiceLossConcealer(rate, 1)
        val (first, second) = packets(2)
        decode(concealer, first, 0)
        // Two packets lost before the second one: two concealed frames, then the packet itself.
        assertEquals(3 * frame * 2, decode(concealer, second, 2)!!.size)
        assertEquals(2, concealer.concealed)
        assertEquals(2, concealer.decoded)
    }

    @Test
    fun moreThanSixLostPacketsAreCappedAtSix() {
        assertEquals(0, VoiceLossConcealer.concealCount(-1))
        assertEquals(0, VoiceLossConcealer.concealCount(0))
        assertEquals(6, VoiceLossConcealer.concealCount(6))
        assertEquals(6, VoiceLossConcealer.concealCount(7))
        assertEquals(6, VoiceLossConcealer.concealCount(50))

        val concealer = VoiceLossConcealer(rate, 1)
        val (first, second, third) = packets(3)
        decode(concealer, first, 0)

        val pcmTen = decode(concealer, second, 10)
        assertEquals((VoiceLossConcealer.MAX_CONCEALED_PACKETS + 1) * frame * 2, pcmTen!!.size)
        assertEquals(VoiceLossConcealer.MAX_CONCEALED_PACKETS, concealer.concealed)

        val pcmFifty = decode(concealer, third, 50)
        assertEquals((VoiceLossConcealer.MAX_CONCEALED_PACKETS + 1) * frame * 2, pcmFifty!!.size)
        assertEquals(VoiceLossConcealer.MAX_CONCEALED_PACKETS * 2, concealer.concealed)
    }

    @Test
    fun shortPacketsAreSkippedWithoutCountingAsFailures() {
        val concealer = VoiceLossConcealer(rate, 1)
        val (first) = packets(1)
        decode(concealer, first, 0)

        assertNull(decode(concealer, byteArrayOf(0x00), 0))
        assertNull(decode(concealer, ByteArray(0), 0))
        assertEquals(2, concealer.shortPackets)
        assertEquals(0, concealer.failures)
        assertFalse(concealer.gaveUp)

        // Lost packets before a short packet are still concealed.
        val concealedOnly = decode(concealer, byteArrayOf(0x00), 2)
        assertEquals(2 * frame * 2, concealedOnly!!.size)
        assertEquals(3, concealer.shortPackets)
        assertEquals(0, concealer.failures)
    }

    @Test
    fun afterFiveFailuresConcealerGivesUpForGood() {
        assertFalse(VoiceLossConcealer.shouldFallBack(0))
        assertFalse(VoiceLossConcealer.shouldFallBack(4))
        assertTrue(VoiceLossConcealer.shouldFallBack(5))
        assertTrue(VoiceLossConcealer.shouldFallBack(6))

        val errors = mutableListOf<String>()
        val concealer = VoiceLossConcealer(rate, 1, onError = { message, _ -> errors += message })
        val (valid) = packets(1)
        // A TOC byte for a code 3 packet with an impossible frame count.
        val bad = byteArrayOf(0xff.toByte(), 0x00, 0x00)
        repeat(VoiceLossConcealer.MAX_FAILURES - 1) {
            assertNull(decode(concealer, bad, 0))
            assertFalse(concealer.gaveUp)
        }
        assertEquals(VoiceLossConcealer.MAX_FAILURES - 1, concealer.failures)
        assertNull(decode(concealer, bad, 0))
        assertTrue(concealer.gaveUp)
        assertEquals(VoiceLossConcealer.MAX_FAILURES, concealer.failures)
        // Only the first three decode errors are logged to keep logs quiet.
        assertEquals(3, errors.size)
        // Once given up, stays permanently disabled even if a valid packet arrives.
        assertNull(decode(concealer, valid, 0))
        assertTrue(concealer.gaveUp)
    }

    @Test
    fun supportsOpusSampleRatesAndChannelCounts() {
        assertTrue(VoiceLossConcealer.supports(8_000, 1))
        assertTrue(VoiceLossConcealer.supports(12_000, 1))
        assertTrue(VoiceLossConcealer.supports(16_000, 1))
        assertTrue(VoiceLossConcealer.supports(24_000, 2))
        assertTrue(VoiceLossConcealer.supports(48_000, 2))
        assertFalse(VoiceLossConcealer.supports(44_100, 2))
        assertFalse(VoiceLossConcealer.supports(32_000, 1))
        assertFalse(VoiceLossConcealer.supports(48_000, 0))
        assertFalse(VoiceLossConcealer.supports(48_000, 3))
        assertNotNull(VoiceLossConcealer(24_000, 2))
    }

    @Test
    fun statsLineFormatsCountersOnIntervalAndWhenForced() {
        val concealer = VoiceLossConcealer(rate, 1)
        val (first, second) = packets(2)
        decode(concealer, first, 0)
        decode(concealer, second, 2)
        assertNull(concealer.statsLineIfDue("telephony", 1_000_000_000L))
        assertNull(concealer.statsLineIfDue("telephony", 10_999_999_999L))
        val due = concealer.statsLineIfDue("telephony", 11_000_000_000L)
        assertNotNull(due)
        assertTrue(due!!.contains("audioType=telephony"))
        assertTrue(due.contains("decoded=2"))
        assertTrue(due.contains("concealed=2"))
        assertTrue(due.contains("failures=0"))
        assertTrue(due.contains("frameSamples=$frame"))
        assertNotNull(concealer.statsLineIfDue("telephony", 11_000_000_001L, force = true))
    }

    @Test
    fun assertionErrorCountsTowardFallbackWithoutCrashing() {
        val errors = mutableListOf<Throwable>()
        val concealer = VoiceLossConcealer(
            sampleRate = rate,
            channels = 1,
            onError = { _, error -> errors += error },
            create = {
                object : OpusDecoder(rate, 1) {
                    override fun decode(
                        inData: ByteArray?,
                        inDataOffset: Int,
                        len: Int,
                        outPcm: ShortArray?,
                        outPcmOffset: Int,
                        frameSize: Int,
                        decodeFec: Boolean,
                    ): Int = throw AssertionError("concentus check")
                }
            },
        )
        val (valid) = packets(1)
        repeat(VoiceLossConcealer.MAX_FAILURES - 1) {
            assertNull(decode(concealer, valid, 0))
            assertFalse(concealer.gaveUp)
        }
        assertNull(decode(concealer, valid, 0))
        assertTrue(concealer.gaveUp)
        assertEquals(VoiceLossConcealer.MAX_FAILURES, concealer.failures)
        assertEquals(3, errors.size)
        assertTrue(errors.all { it is AssertionError })
    }
}
