package com.ygsandbox.secureclient.domain.usecase

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class DownloadQueueTest {
    @Test fun explicitCleanupExcludesPendingWorkAndReleasesReservationOnCancel() = runBlocking {
        val queue = DownloadQueue()
        assertTrue(queue.reserve("waiting"))
        assertNull(queue.tryCleanup { error("queue is not idle") })
        queue.release("waiting")
        assertNotNull(queue.reserveRemoval("old"))
        assertNull(queue.tryCleanup { error("deletion is pending") })
        queue.releaseRemoval("old")

        val started = CompletableDeferred<Unit>()
        val held = CompletableDeferred<Unit>()
        val cleanup = async { queue.tryCleanup {
            started.complete(Unit)
            held.await()
        } }
        withTimeout(5_000) { started.await() }
        assertFalse(queue.reserve("new"))
        assertNull(queue.reserveRemoval("old"))
        assertNull(queue.tryCleanup { error("cleanup already running") })
        cleanup.cancelAndJoin()
        assertTrue(queue.reserve("new"))
        queue.release("new")
        assertEquals("done", queue.tryCleanup { "done" })
    }

    @Test fun waitingAndRunningItemsShareABoundedReservation() {
        val queue = DownloadQueue(2)
        assertTrue(queue.reserve("a"))
        assertFalse(queue.reserve("a"))
        assertTrue(queue.reserve("b"))
        assertFalse(queue.reserve("c"))
        queue.release("a")
        assertTrue(queue.reserve("a"))
        queue.release("b")
        assertTrue(queue.reserve("c"))
    }
}
