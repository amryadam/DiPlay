package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NightModeControllerTest {

    private class ScheduledTask(val delayMillis: Long, private val task: () -> Unit) {
        var cancelled = false
            private set

        fun cancel() {
            cancelled = true
        }

        fun fireIfActive() {
            if (!cancelled) task()
        }

        /** Simulates a timer callback that raced with cancellation and still ran. */
        fun fireEvenIfCancelled() {
            task()
        }
    }

    private class FakeScheduler {
        val tasks = mutableListOf<ScheduledTask>()

        fun schedule(delayMillis: Long, task: () -> Unit): () -> Unit {
            val scheduled = ScheduledTask(delayMillis, task)
            tasks += scheduled
            return { scheduled.cancel() }
        }
    }

    @Test
    fun refreshSendsOppositeThenRestoresWanted() {
        val lock = Any()
        val scheduler = FakeScheduler()
        val sent = mutableListOf<Boolean>()
        val logs = mutableListOf<String>()
        val controller = NightModeController(
            lock = lock,
            delayMillis = 300L,
            isClosed = { false },
            sendCommand = { night ->
                sent += night
                true
            },
            log = logs::add,
            scheduleRestore = scheduler::schedule,
        )

        // Refresh before any theme is known does nothing.
        controller.refreshForCluster()
        assertTrue(sent.isEmpty())
        assertTrue(scheduler.tasks.isEmpty())

        assertTrue(controller.setNightMode(true))
        assertEquals(listOf(true), sent)

        controller.refreshForCluster()
        assertEquals(listOf(true, false), sent)
        assertEquals(1, scheduler.tasks.size)
        assertEquals(300L, scheduler.tasks.single().delayMillis)
        assertEquals(listOf("Cluster map: theme refresh, light then dark"), logs)

        scheduler.tasks.single().fireIfActive()
        assertEquals(listOf(true, false, true), sent)

        // Light wanted theme flips to dark then restores light.
        assertTrue(controller.setNightMode(false))
        controller.refreshForCluster()
        assertEquals(listOf(true, false, true, false, true), sent)
        scheduler.tasks.last().fireIfActive()
        assertEquals(listOf(true, false, true, false, true, false), sent)
    }

    @Test
    fun twoQuickRefreshesEndInWantedThemeAndFirstTimerDoesNothing() {
        val lock = Any()
        val scheduler = FakeScheduler()
        val sent = mutableListOf<Boolean>()
        val controller = NightModeController(
            lock = lock,
            delayMillis = 300L,
            isClosed = { false },
            sendCommand = { night ->
                sent += night
                true
            },
            scheduleRestore = scheduler::schedule,
        )

        assertTrue(controller.setNightMode(true))
        controller.refreshForCluster()
        val firstTimer = scheduler.tasks[0]
        assertEquals(listOf(true, false), sent)

        // Second refresh before the first timer fires still sends the opposite of wanted (false).
        controller.refreshForCluster()
        assertEquals(2, scheduler.tasks.size)
        val secondTimer = scheduler.tasks[1]
        assertTrue(firstTimer.cancelled)
        assertFalse(secondTimer.cancelled)
        assertEquals(listOf(true, false, false), sent)

        // Even if the first timer woke up before observing cancel, its stale generation does nothing.
        firstTimer.fireEvenIfCancelled()
        assertEquals(listOf(true, false, false), sent)

        // The second timer restores the wanted theme.
        secondTimer.fireIfActive()
        assertEquals(listOf(true, false, false, true), sent)
    }

    @Test
    fun setNightModeDuringRefreshWinsAndLateTimerDoesNothing() {
        val lock = Any()
        val scheduler = FakeScheduler()
        val sent = mutableListOf<Boolean>()
        val controller = NightModeController(
            lock = lock,
            delayMillis = 300L,
            isClosed = { false },
            sendCommand = { night ->
                sent += night
                true
            },
            scheduleRestore = scheduler::schedule,
        )

        assertTrue(controller.setNightMode(true))
        controller.refreshForCluster()
        val timer = scheduler.tasks.single()
        assertEquals(listOf(true, false), sent)

        // Driver changes theme while the refresh timer is pending: new theme wins immediately.
        assertTrue(controller.setNightMode(false))
        assertTrue(timer.cancelled)
        assertEquals(listOf(true, false, false), sent)

        // Late timer callback must not revert to the old wanted theme or emit another command.
        timer.fireEvenIfCancelled()
        assertEquals(listOf(true, false, false), sent)

        // Same-value setNightMode during a refresh also cancels and invalidates the late timer.
        controller.refreshForCluster()
        val secondTimer = scheduler.tasks.last()
        assertEquals(listOf(true, false, false, true), sent)
        assertTrue(controller.setNightMode(false))
        assertTrue(secondTimer.cancelled)
        assertEquals(listOf(true, false, false, true, false), sent)
        secondTimer.fireEvenIfCancelled()
        assertEquals(listOf(true, false, false, true, false), sent)
    }

    @Test
    fun themeQueuedBeforeChannelIsReadyIsSentByFlushPendingLocked() {
        val lock = Any()
        val scheduler = FakeScheduler()
        var channelReady = false
        val sent = mutableListOf<Boolean>()
        val controller = NightModeController(
            lock = lock,
            delayMillis = 300L,
            isClosed = { false },
            sendCommand = { night ->
                if (!channelReady) {
                    false
                } else {
                    sent += night
                    true
                }
            },
            scheduleRestore = scheduler::schedule,
        )

        // Channel not ready yet: themes queue instead of being dropped.
        assertFalse(controller.setNightMode(true))
        assertFalse(controller.setNightMode(false))
        assertTrue(sent.isEmpty())

        // Refresh while channel is not ready keeps wanted pending and does not schedule a restore.
        controller.refreshForCluster()
        assertTrue(sent.isEmpty())
        assertTrue(scheduler.tasks.isEmpty())

        // Once the event channel connects, flushPendingLocked delivers the queued wanted theme once.
        channelReady = true
        synchronized(lock) {
            assertTrue(controller.flushPendingLocked())
        }
        assertEquals(listOf(false), sent)

        // Subsequent flushes with nothing pending send nothing.
        synchronized(lock) {
            assertTrue(controller.flushPendingLocked())
        }
        assertEquals(listOf(false), sent)
    }

    @Test
    fun nothingIsSentAfterClose() {
        val lock = Any()
        val scheduler = FakeScheduler()
        var sessionClosed = false
        val sent = mutableListOf<Boolean>()
        val controller = NightModeController(
            lock = lock,
            delayMillis = 300L,
            isClosed = { sessionClosed },
            sendCommand = { night ->
                sent += night
                true
            },
            scheduleRestore = scheduler::schedule,
        )

        assertTrue(controller.setNightMode(true))
        controller.refreshForCluster()
        val inFlightTimer = scheduler.tasks.single()
        assertEquals(listOf(true, false), sent)

        sessionClosed = true
        controller.close()
        assertTrue(inFlightTimer.cancelled)

        // Late timer, new refresh, and new setNightMode after close must send nothing.
        inFlightTimer.fireEvenIfCancelled()
        controller.refreshForCluster()
        assertFalse(controller.setNightMode(false))
        assertEquals(1, scheduler.tasks.size)
        assertEquals(listOf(true, false), sent)

        // Pending theme queued before close() is also never flushed after close(), even if isClosed() is still false.
        val queuedSent = mutableListOf<Boolean>()
        var ready = false
        val queuedScheduler = FakeScheduler()
        val queuedController = NightModeController(
            lock = lock,
            delayMillis = 300L,
            isClosed = { false },
            sendCommand = { night ->
                if (!ready) false else {
                    queuedSent += night
                    true
                }
            },
            scheduleRestore = queuedScheduler::schedule,
        )
        assertFalse(queuedController.setNightMode(true))
        queuedController.close()
        ready = true
        synchronized(lock) {
            assertFalse(queuedController.flushPendingLocked())
        }
        assertFalse(queuedController.setNightMode(false))
        queuedController.refreshForCluster()
        assertTrue(queuedSent.isEmpty())
        assertTrue(queuedScheduler.tasks.isEmpty())
    }
}
