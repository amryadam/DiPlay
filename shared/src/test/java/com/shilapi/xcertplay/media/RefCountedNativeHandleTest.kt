package com.shilapi.xcertplay.media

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

class RefCountedNativeHandleTest {

    @Test
    fun closeDuringBlockedUseReturnsAtOnceAndFreesOnlyAfterUseExits() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val freed = CountDownLatch(1)
        val freedHandles = CopyOnWriteArrayList<Long>()
        val handle = RefCountedNativeHandle(42L) { h ->
            freedHandles += h
            freed.countDown()
        }
        val result = AtomicReference<Int>()
        val worker = thread(name = "test-ref-blocked-use") {
            result.set(
                handle.withHandle(-1) { h ->
                    entered.countDown()
                    assertTrue(unblock.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    h.toInt()
                },
            )
        }
        try {
            assertTrue(entered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(handle.isOpen)

            // close() must return immediately without waiting for the blocked user or freeing yet.
            handle.close()
            assertFalse(handle.isOpen)
            assertEquals(1L, freed.count)
            assertTrue(freedHandles.isEmpty())

            // New callers after close() must not enter native code.
            val lateCalls = AtomicInteger()
            assertEquals(-3, handle.withHandle(-3) { lateCalls.incrementAndGet() })
            assertEquals(0, lateCalls.get())

            // Duplicate close() while still in flight stays safe.
            handle.close()
            assertEquals(1L, freed.count)

            unblock.countDown()
            assertTrue(freed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            worker.join(TIMEOUT_MILLIS)
            assertFalse(worker.isAlive)
            assertEquals(42, result.get())
            assertEquals(listOf(42L), freedHandles.toList())

            // Closing again after free does not double-free.
            handle.close()
            assertEquals(listOf(42L), freedHandles.toList())
        } finally {
            unblock.countDown()
            worker.join(TIMEOUT_MILLIS)
        }
    }

    @Test
    fun concurrentUsersRunTogetherAndOnlyTheLastOneFreesAfterClose() {
        val readEntered = CountDownLatch(1)
        val unblockRead = CountDownLatch(1)
        val stopEntered = CountDownLatch(1)
        val unblockStop = CountDownLatch(1)
        val stopDone = CountDownLatch(1)
        val freed = CountDownLatch(1)
        val freeCount = AtomicInteger()
        val handle = RefCountedNativeHandle(99L) {
            freeCount.incrementAndGet()
            freed.countDown()
        }

        val reader = thread(name = "test-ref-reader") {
            handle.withHandle(Unit) {
                readEntered.countDown()
                assertTrue(unblockRead.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            }
        }
        var stopper: Thread? = null
        try {
            assertTrue(readEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

            // A second concurrent user (e.g. stop()) enters and runs while the first is blocked.
            stopper = thread(name = "test-ref-stopper") {
                handle.withHandle(Unit) {
                    stopEntered.countDown()
                    assertTrue(unblockStop.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                }
                stopDone.countDown()
            }
            assertTrue(stopEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

            handle.close()
            assertFalse(handle.isOpen)
            assertEquals(0, freeCount.get())

            // First concurrent user finishing must not free while another user still holds a ref.
            unblockStop.countDown()
            assertTrue(stopDone.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(0, freeCount.get())

            // Final user finishing frees exactly once.
            unblockRead.countDown()
            assertTrue(freed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            reader.join(TIMEOUT_MILLIS)
            stopper.join(TIMEOUT_MILLIS)
            assertFalse(reader.isAlive)
            assertFalse(stopper.isAlive)
            assertEquals(1, freeCount.get())
        } finally {
            unblockStop.countDown()
            unblockRead.countDown()
            stopper?.join(TIMEOUT_MILLIS)
            reader.join(TIMEOUT_MILLIS)
        }
    }

    @Test
    fun concurrentClosesWhenIdleFreeExactlyOnce() {
        val freeCount = AtomicInteger()
        val handle = RefCountedNativeHandle(7L) { freeCount.incrementAndGet() }
        val start = CountDownLatch(1)
        val threads = (0 until 8).map { index ->
            thread(name = "test-ref-close-$index") {
                assertTrue(start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                handle.close()
            }
        }
        start.countDown()
        threads.forEach { worker ->
            worker.join(TIMEOUT_MILLIS)
            assertFalse(worker.isAlive)
        }
        assertFalse(handle.isOpen)
        assertEquals(1, freeCount.get())
    }

    @Test
    fun exceptionInsideWithHandleStillReleasesAndFreesAfterClose() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val freed = CountDownLatch(1)
        val freeCount = AtomicInteger()
        val caught = AtomicReference<Throwable>()
        val handle = RefCountedNativeHandle(55L) {
            freeCount.incrementAndGet()
            freed.countDown()
        }
        val worker = thread(name = "test-ref-throwing") {
            try {
                handle.withHandle(Unit) {
                    entered.countDown()
                    assertTrue(unblock.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    throw IllegalStateException("simulated native failure")
                }
            } catch (error: Throwable) {
                caught.set(error)
            }
        }
        try {
            assertTrue(entered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            handle.close()
            assertEquals(0, freeCount.get())
            unblock.countDown()
            assertTrue(freed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            worker.join(TIMEOUT_MILLIS)
            assertFalse(worker.isAlive)
            assertTrue(caught.get() is IllegalStateException)
            assertEquals(1, freeCount.get())
        } finally {
            unblock.countDown()
            worker.join(TIMEOUT_MILLIS)
        }
    }

    @Test
    fun zeroHandleStartsClosedAndNeverCallsNativeOrFree() {
        val freeCount = AtomicInteger()
        val blockCalls = AtomicInteger()
        val handle = RefCountedNativeHandle(0L) { freeCount.incrementAndGet() }
        assertFalse(handle.isOpen)
        assertEquals(-3, handle.withHandle(-3) { blockCalls.incrementAndGet() })
        assertEquals(0, blockCalls.get())
        handle.close()
        assertEquals(0, freeCount.get())
    }

    private companion object {
        const val TIMEOUT_SECONDS = 5L
        const val TIMEOUT_MILLIS = 5_000L
    }
}
