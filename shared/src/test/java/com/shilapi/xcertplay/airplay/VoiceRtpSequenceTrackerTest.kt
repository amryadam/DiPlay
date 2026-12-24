package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceRtpSequenceTrackerTest {
    private fun rtp(sequence: Int, payloadByte: Int = 0x55): ByteArray = ByteArray(16).also {
        it[2] = (sequence ushr 8).toByte()
        it[3] = sequence.toByte()
        it[12] = payloadByte.toByte()
    }

    @Test
    fun inOrderPacketsDeliverWithNoLoss() {
        val tracker = VoiceRtpSequenceTracker()
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(10))
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(11))
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(12))
        assertEquals(3, tracker.deliveredCount)
        assertEquals(0, tracker.gapEvents)
        assertEquals(0, tracker.lostCount)
        assertEquals(0, tracker.lateCount)
        assertEquals(0, tracker.resyncCount)
    }

    @Test
    fun sequenceWrapsFrom65535To0WithoutLoss() {
        val tracker = VoiceRtpSequenceTracker()
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(65_534))
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(65_535))
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(0))
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(1))
        assertEquals(4, tracker.deliveredCount)
        assertEquals(0, tracker.lostCount)
        assertEquals(0, tracker.lateCount)
    }

    @Test
    fun gapIsReportedAndCounted() {
        val tracker = VoiceRtpSequenceTracker()
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(100))
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(3), tracker.observe(104))
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(105))
        assertEquals(3, tracker.deliveredCount)
        assertEquals(1, tracker.gapEvents)
        assertEquals(3, tracker.lostCount)
    }

    @Test
    fun gapAcrossSequenceWrapIsCounted() {
        val tracker = VoiceRtpSequenceTracker()
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(65_534))
        // 65535 and 0 are missing before 1.
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(2), tracker.observe(1))
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(2))
        assertEquals(1, tracker.gapEvents)
        assertEquals(2, tracker.lostCount)
    }

    @Test
    fun lateAndDuplicatePacketsAreDroppedNeverDelivered() {
        val tracker = VoiceRtpSequenceTracker()
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(10))
        // Packet 11 is lost and concealed when 12 arrives.
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(1), tracker.observe(12))
        // Late packet 11 arrives after concealment: must be dropped.
        assertEquals(VoiceRtpSequenceTracker.Decision.Late, tracker.observe(11))
        // Duplicate of 12: must also be dropped.
        assertEquals(VoiceRtpSequenceTracker.Decision.Late, tracker.observe(12))
        // Next expected packet 13 delivers cleanly with no loss.
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(13))
        assertEquals(2, tracker.lateCount)
        assertEquals(3, tracker.deliveredCount)
    }

    @Test
    fun latePacketAcrossWrapIsDropped() {
        val tracker = VoiceRtpSequenceTracker()
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(65_534))
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(2), tracker.observe(1))
        assertEquals(VoiceRtpSequenceTracker.Decision.Late, tracker.observe(65_535))
        assertEquals(VoiceRtpSequenceTracker.Decision.Late, tracker.observe(0))
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(2))
        assertEquals(2, tracker.lateCount)
    }

    @Test
    fun largeJumpBeyondMaxGapResyncsWithoutReportingLoss() {
        val tracker = VoiceRtpSequenceTracker()
        assertEquals(VoiceRtpSequenceTracker.Decision.Deliver(0), tracker.observe(100))
        // Exact boundary: 512 missing packets is still a gap.
        assertEquals(
            VoiceRtpSequenceTracker.Decision.Deliver(lost = 512, resynced = false),
            tracker.observe(100 + 1 + VoiceRtpSequenceTracker.MAX_GAP),
        )
        // 513 missing packets triggers a resync with 0 lost packets reported.
        assertEquals(
            VoiceRtpSequenceTracker.Decision.Deliver(lost = 0, resynced = true),
            tracker.observe(100 + 1 + 512 + 1 + VoiceRtpSequenceTracker.MAX_GAP + 1),
        )
        // Following packet continues normally from the resynced sequence.
        assertEquals(
            VoiceRtpSequenceTracker.Decision.Deliver(lost = 0, resynced = false),
            tracker.observe(100 + 1 + 512 + 1 + VoiceRtpSequenceTracker.MAX_GAP + 2),
        )
        assertEquals(1, tracker.gapEvents)
        assertEquals(512, tracker.lostCount)
        assertEquals(1, tracker.resyncCount)
    }

    @Test
    fun statsLineIsEmittedEveryTenSeconds() {
        val tracker = VoiceRtpSequenceTracker()
        tracker.observe(1)
        tracker.observe(4)
        tracker.observe(2)
        assertNull(tracker.statsLineIfDue(100, 1_000_000_000L))
        assertNull(tracker.statsLineIfDue(100, 10_999_999_999L))
        val line = tracker.statsLineIfDue(100, 11_000_000_000L)
        assertNotNull(line)
        assertTrue(line!!.contains("type=100"))
        assertTrue(line.contains("delivered=2"))
        assertTrue(line.contains("gaps=1"))
        assertTrue(line.contains("lostPackets=2"))
        assertTrue(line.contains("late=1"))
        assertTrue(line.contains("resyncs=0"))
    }

    @Test
    fun audioStreamDropsLatePacketsAndDeliversLostCountWhenEnabled() {
        val delivered = mutableListOf<Pair<Int, Int>>()
        val listener = object : AudioStream.Listener {
            override fun onRtp(rtp: ByteArray, sample: Int, lostBefore: Int) {
                delivered += VoiceRtpSequenceTracker.rtpSequence(rtp)!! to lostBefore
            }
        }
        val stream = AudioStream(ByteArray(32), streamType = 100, lossRecovery = true)
        stream.deliverRtp(rtp(10), 1000, listener)
        stream.deliverRtp(rtp(13), 4000, listener) // 11 and 12 lost
        stream.deliverRtp(rtp(11), 2000, listener) // late: must be dropped
        stream.deliverRtp(rtp(14), 5000, listener)
        assertEquals(listOf(10 to 0, 13 to 2, 14 to 0), delivered)
    }

    @Test
    fun audioStreamLeavesPacketsUntouchedWhenLossRecoveryIsDisabled() {
        val delivered = mutableListOf<Pair<Int, Int>>()
        val listener = object : AudioStream.Listener {
            override fun onRtp(rtp: ByteArray, sample: Int, lostBefore: Int) {
                delivered += VoiceRtpSequenceTracker.rtpSequence(rtp)!! to lostBefore
            }
        }
        val stream = AudioStream(ByteArray(32), streamType = 100, lossRecovery = false)
        stream.deliverRtp(rtp(10), 1000, listener)
        stream.deliverRtp(rtp(13), 4000, listener)
        stream.deliverRtp(rtp(11), 2000, listener)
        assertEquals(listOf(10 to 0, 13 to 0, 11 to 0), delivered)
    }
}
