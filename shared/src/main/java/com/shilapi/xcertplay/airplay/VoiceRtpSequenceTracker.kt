package com.shilapi.xcertplay.airplay

/**
 * Tracks 16-bit RTP sequence numbers for wireless voice streams (telephony and speech recognition)
 * so missing packets are concealed before the next arriving packet and late/duplicate packets are
 * dropped instead of playing after concealment.
 *
 * Not thread-safe on its own; callers serialize access (e.g. from the stream's receive thread).
 */
internal class VoiceRtpSequenceTracker(
    private val maxGap: Int = MAX_GAP,
) {
    sealed class Decision {
        /** Deliver this packet, concealing [lost] missing packets right before it. */
        data class Deliver(val lost: Int, val resynced: Boolean = false) : Decision()

        /** Packet is behind the expected sequence (duplicate or already concealed); drop it. */
        data object Late : Decision()
    }

    private var nextSeq = -1
    private var lastStatsNanos = 0L

    var deliveredCount = 0
        private set
    var gapEvents = 0
        private set
    var lostCount = 0
        private set
    var lateCount = 0
        private set
    var resyncCount = 0
        private set

    /** Evaluates the next arriving packet's 16-bit RTP [sequence] number. */
    fun observe(sequence: Int): Decision {
        val seq = sequence and 0xffff
        val expected = if (nextSeq < 0) seq else nextSeq
        val delta = (seq - expected) and 0xffff
        if (delta >= LATE_THRESHOLD) {
            lateCount++
            return Decision.Late
        }
        val resynced = delta > maxGap
        val lost = when {
            resynced -> {
                resyncCount++
                0
            }
            delta > 0 -> {
                gapEvents++
                lostCount += delta
                delta
            }
            else -> 0
        }
        nextSeq = (seq + 1) and 0xffff
        deliveredCount++
        return Decision.Deliver(lost = lost, resynced = resynced)
    }

    /** Returns a periodic diagnostic summary when [STATS_INTERVAL_NANOS] have elapsed. */
    fun statsLineIfDue(streamType: Int, nowNanos: Long): String? {
        if (lastStatsNanos == 0L) lastStatsNanos = nowNanos
        if (nowNanos - lastStatsNanos < STATS_INTERVAL_NANOS) return null
        lastStatsNanos = nowNanos
        return "Audio: loss concealment type=$streamType delivered=$deliveredCount " +
            "gaps=$gapEvents lostPackets=$lostCount late=$lateCount resyncs=$resyncCount"
    }

    companion object {
        const val MAX_GAP = 512
        const val LATE_THRESHOLD = 0x8000
        const val STATS_INTERVAL_NANOS = 10_000_000_000L

        /** Extracts the 16-bit big-endian RTP sequence number from [rtp], or null if too short. */
        fun rtpSequence(rtp: ByteArray): Int? =
            if (rtp.size >= 4) {
                ((rtp[2].toInt() and 0xff) shl 8) or (rtp[3].toInt() and 0xff)
            } else {
                null
            }
    }
}
