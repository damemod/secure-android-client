package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.usecase.DownloadQueue
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class DownloadRemovalsTest {
    @Test fun deletionWaitsForAnEarlierDownloadStillAcquiringItsGrant() = runBlocking {
        val queue = DownloadQueue()
        val removals = DownloadRemovals(queue)
        val deleted = CompletableDeferred<Unit>()
        assertTrue(queue.reserve("item"))
        assertTrue(removals.start("item",this) { deleted.complete(Unit) })
        kotlinx.coroutines.yield()
        assertFalse(deleted.isCompleted)
        assertFalse(queue.reserve("item"))
        assertTrue(queue.reserve("other"))
        queue.release("item")
        withTimeout(5_000) { deleted.await(); removals.pending.first { it.isEmpty() } }
        assertTrue(queue.reserve("item"))
    }

    @Test fun pendingCoversWriterWaitAndPreventsDuplicateRequests() = runBlocking {
        val writer = Mutex(locked = true)
        val removals = DownloadRemovals(DownloadQueue(writer = writer))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val running = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var calls = 0
        try {
            assertTrue(removals.start("first", scope) {
                calls++
                running.complete(Unit)
                finish.await()
            })
            assertEquals(setOf("first"), removals.pending.value)
            assertFalse(removals.start("first", scope) { calls++ })
            writer.unlock()
            withTimeout(5_000) { running.await() }
            assertEquals(setOf("first"), removals.pending.value)
            assertTrue(removals.start("second", scope) { calls++ })
            assertEquals(setOf("first", "second"), removals.pending.value)
            finish.complete(Unit)
            withTimeout(5_000) { removals.pending.first { it.isEmpty() } }
            assertEquals(2, calls)
        } finally {
            scope.cancel()
        }
    }

    @Test fun cancellationWhileWaitingOrRunningClearsTheReservation() = runBlocking<Unit> {
        val writer = Mutex(locked = true)
        val removals = DownloadRemovals(DownloadQueue(writer = writer))
        val waiting = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val called = CompletableDeferred<Unit>()
        assertTrue(removals.start("item", waiting) { called.complete(Unit) })
        waiting.cancel()
        withTimeout(5_000) { removals.pending.first { it.isEmpty() } }
        assertFalse(called.isCompleted)
        writer.unlock()

        val running = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val entered = CompletableDeferred<Unit>()
        assertTrue(removals.start("item", running) { entered.complete(Unit); CompletableDeferred<Unit>().await() })
        withTimeout(5_000) { entered.await() }
        assertEquals(setOf("item"), removals.pending.value)
        running.cancel()
        withTimeout(5_000) { removals.pending.first { it.isEmpty() } }
    }

    @Test fun failureClearsOnlyItsKeyAndAllowsRetry() = runBlocking<Unit> {
        val caught = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ -> caught.complete(Unit) })
        val removals = DownloadRemovals(DownloadQueue())
        try {
            assertTrue(removals.start("item", scope) { throw IOException("failed") })
            withTimeout(5_000) { caught.await(); removals.pending.first { it.isEmpty() } }
            val retried = CompletableDeferred<Unit>()
            assertTrue(removals.start("item", scope) { retried.complete(Unit) })
            withTimeout(5_000) { retried.await(); removals.pending.first { it.isEmpty() } }
        } finally {
            scope.cancel()
        }
    }
}
