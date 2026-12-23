package com.shilapi.xcertplay.media

import android.media.AudioRecord
import android.media.AudioTimestamp
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class EcarxCallMicrophoneTest {

    @Test
    fun releaseDuringBlockedReadReturnsAtOnceAndFreesAndLogsOnceAfterReadReturns() {
        val readEntered = CountDownLatch(1)
        val unblockRead = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val logLatch = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val closeCalls = AtomicInteger()
        val levelLogs = CopyOnWriteArrayList<String>()

        val mic = EcarxCallMicrophone(
            handle = 77L,
            gain = 4.0,
            onStart = { 0 },
            onStop = { 0 },
            onRead = { _, buf, off, size, _ ->
                readEntered.countDown()
                assertTrue(unblockRead.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                fillPcm16Le(buf, off, size, sampleValue = 16_000)
                events += "read-return"
                size
            },
            onTimestamp = { _, _ -> 0 },
            onClose = { h ->
                events += "close:$h"
                closeCalls.incrementAndGet()
                closedLatch.countDown()
            },
            onLevelLog = { message ->
                events += "log"
                levelLogs += message
                logLatch.countDown()
            },
        )

        mic.startRecording()
        assertEquals(AudioRecord.STATE_INITIALIZED, mic.state)
        assertEquals(AudioRecord.RECORDSTATE_RECORDING, mic.recordingState)

        val readResult = AtomicReference<Int>()
        val reader = thread(name = "test-ecarx-blocked-read") {
            readResult.set(mic.read(ByteArray(2_000), 0, 2_000))
        }
        try {
            assertTrue(readEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

            // release() must return at once while read() is blocked, without freeing or logging yet.
            mic.release()
            assertEquals(AudioRecord.STATE_UNINITIALIZED, mic.state)
            assertEquals(AudioRecord.RECORDSTATE_STOPPED, mic.recordingState)
            assertEquals(0, closeCalls.get())
            assertTrue(levelLogs.isEmpty())

            // A second release() while read is still in flight does not double-free.
            mic.release()
            assertEquals(0, closeCalls.get())

            unblockRead.countDown()
            assertTrue(closedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(logLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            reader.join(TIMEOUT_MILLIS)
            assertFalse(reader.isAlive)

            assertEquals(2_000, readResult.get())
            assertEquals(1, closeCalls.get())
            assertEquals(1, levelLogs.size)
            assertTrue(levelLogs.single().contains("1k samples"))
            assertTrue(levelLogs.single().contains("gain=4.0x"))
            assertEquals(listOf("read-return", "close:77", "log"), events.toList())

            // Calling release() again after free still keeps close and level log at exactly once.
            mic.release()
            assertEquals(1, closeCalls.get())
            assertEquals(1, levelLogs.size)
        } finally {
            unblockRead.countDown()
            reader.join(TIMEOUT_MILLIS)
        }
    }

    @Test
    fun stopWorksWhileReadIsBlocked() {
        val readEntered = CountDownLatch(1)
        val unblockRead = CountDownLatch(1)
        val stopReached = CountDownLatch(1)
        val closeCalls = AtomicInteger()
        val stoppedHandle = AtomicReference<Long>()

        val mic = EcarxCallMicrophone(
            handle = 88L,
            gain = 4.0,
            onStart = { 0 },
            onStop = { h ->
                stoppedHandle.set(h)
                stopReached.countDown()
                0
            },
            onRead = { _, _, _, _, _ ->
                readEntered.countDown()
                assertTrue(unblockRead.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                0
            },
            onTimestamp = { _, _ -> 0 },
            onClose = { closeCalls.incrementAndGet() },
            onLevelLog = {},
        )

        mic.startRecording()
        assertEquals(AudioRecord.RECORDSTATE_RECORDING, mic.recordingState)

        val reader = thread(name = "test-ecarx-read-during-stop") {
            mic.read(ByteArray(64), 0, 64)
        }
        try {
            assertTrue(readEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

            // stop() must reach native code even though read() holds an active reference.
            mic.stop()
            assertTrue(stopReached.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(88L, stoppedHandle.get())
            assertEquals(AudioRecord.RECORDSTATE_STOPPED, mic.recordingState)
            assertEquals(AudioRecord.STATE_INITIALIZED, mic.state)
            assertEquals(0, closeCalls.get())

            unblockRead.countDown()
            reader.join(TIMEOUT_MILLIS)
            assertFalse(reader.isAlive)

            mic.release()
            assertEquals(1, closeCalls.get())
        } finally {
            unblockRead.countDown()
            reader.join(TIMEOUT_MILLIS)
        }
    }

    @Test
    fun afterReleaseNoCallReachesNativeAndOldErrorValuesAreReturned() {
        val startCalls = AtomicInteger()
        val stopCalls = AtomicInteger()
        val readCalls = AtomicInteger()
        val timestampCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
        val nextReadReturn = AtomicInteger(0)

        val mic = EcarxCallMicrophone(
            handle = 91L,
            gain = 1.0,
            onStart = {
                startCalls.incrementAndGet()
                0
            },
            onStop = {
                stopCalls.incrementAndGet()
                0
            },
            onRead = { _, _, _, _, _ ->
                readCalls.incrementAndGet()
                nextReadReturn.get()
            },
            onTimestamp = { _, out ->
                timestampCalls.incrementAndGet()
                out[0] = 500L
                out[1] = 1_234_567L
                0
            },
            onClose = { closeCalls.incrementAndGet() },
            onLevelLog = {},
        )

        // Verify live calls and AAudio error mappings before release.
        mic.startRecording()
        assertEquals(AudioRecord.RECORDSTATE_RECORDING, mic.recordingState)
        val liveStamp = AudioTimestamp()
        assertTrue(mic.timestamp(liveStamp))
        assertEquals(500L, liveStamp.framePosition)
        assertEquals(1_234_567L, liveStamp.nanoTime)

        nextReadReturn.set(-899) // AAUDIO_ERROR_DISCONNECTED
        assertEquals(AudioRecord.ERROR_DEAD_OBJECT, mic.read(ByteArray(64), 0, 64))
        nextReadReturn.set(-895) // generic negative AAudio error
        assertEquals(AudioRecord.ERROR, mic.read(ByteArray(64), 0, 64))

        val startsBefore = startCalls.get()
        val stopsBefore = stopCalls.get()
        val readsBefore = readCalls.get()
        val timestampsBefore = timestampCalls.get()

        mic.release()
        assertEquals(1, closeCalls.get())
        assertEquals(AudioRecord.STATE_UNINITIALIZED, mic.state)
        assertEquals(AudioRecord.RECORDSTATE_STOPPED, mic.recordingState)

        // After release, no call reaches native code and every method returns its closed/error value.
        mic.startRecording()
        assertEquals(AudioRecord.RECORDSTATE_STOPPED, mic.recordingState)
        mic.stop()
        assertEquals(AudioRecord.ERROR_INVALID_OPERATION, mic.read(ByteArray(64), 0, 64))

        val closedStamp = AudioTimestamp().apply {
            framePosition = 12L
            nanoTime = 34L
        }
        assertFalse(mic.timestamp(closedStamp))
        assertEquals(12L, closedStamp.framePosition)
        assertEquals(34L, closedStamp.nanoTime)

        mic.release()

        assertEquals(startsBefore, startCalls.get())
        assertEquals(stopsBefore, stopCalls.get())
        assertEquals(readsBefore, readCalls.get())
        assertEquals(timestampsBefore, timestampCalls.get())
        assertEquals(1, closeCalls.get())
    }

    @Test
    fun levelLogIsWrittenOnceAfterLastReadAndSkippedWhenNoSamplesWereRead() {
        val levelLogs = CopyOnWriteArrayList<String>()
        val mic = EcarxCallMicrophone(
            handle = 101L,
            gain = 4.0,
            onStart = { 0 },
            onStop = { 0 },
            onRead = { _, buf, off, size, _ ->
                fillPcm16Le(buf, off, size, sampleValue = 8_000)
                size
            },
            onTimestamp = { _, _ -> 0 },
            onClose = {},
            onLevelLog = levelLogs::add,
        )

        assertEquals(2_000, mic.read(ByteArray(2_000), 0, 2_000))
        assertEquals(2_000, mic.read(ByteArray(2_000), 0, 2_000))
        assertTrue("level summary waits until release", levelLogs.isEmpty())

        mic.release()
        mic.release()
        assertEquals(1, levelLogs.size)
        assertTrue(levelLogs.single().contains("2k samples"))

        val silentLogs = CopyOnWriteArrayList<String>()
        val silentMic = EcarxCallMicrophone(
            handle = 102L,
            gain = 1.0,
            onStart = { 0 },
            onStop = { 0 },
            onRead = { _, _, _, _, _ -> 0 },
            onTimestamp = { _, _ -> 0 },
            onClose = {},
            onLevelLog = silentLogs::add,
        )
        silentMic.release()
        assertTrue(silentLogs.isEmpty())
    }

    private fun fillPcm16Le(buffer: ByteArray, offset: Int, bytes: Int, sampleValue: Int) {
        val low = (sampleValue and 0xff).toByte()
        val high = ((sampleValue shr 8) and 0xff).toByte()
        var i = offset
        val end = offset + bytes - 1
        while (i < end) {
            buffer[i] = low
            buffer[i + 1] = high
            i += 2
        }
    }

    private companion object {
        const val TIMEOUT_SECONDS = 5L
        const val TIMEOUT_MILLIS = 5_000L
    }
}
