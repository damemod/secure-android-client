package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginManifest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class DocumentAdmissionTest {
    private val first = InstalledPlugin(PluginManifest(id = "site"), installationId = "first")

    @Test fun queuedAndRunningWorkAreBoundedAndCancelReturnsOnlyItsOwnSlot() = runBlocking {
        val admission = DocumentAdmission(2, 1, 3, 2)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val running = async {
            admission.run(first) {
                withContext(Dispatchers.IO) {
                    started.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
        }
        try {
            withTimeout(5_000) { started.await() }
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { admission.run(first) { error("not dispatched") } }
            assertTrue(runCatching { admission.run(first.copy(enabled = true)) {} }.exceptionOrNull() is DocumentAdmission.Busy)
            // Equal bytes in a different installed instance get an independent source slot.
            val second = first.copy(installationId = "second")
            assertEquals("independent", admission.run(second) {
                assertTrue(runCatching { admission.run(first.copy(installationId = "third")) {} }.exceptionOrNull() is DocumentAdmission.Busy)
                "independent"
            })
            waiting.cancelAndJoin()
            running.cancel()
            val next = async(start = CoroutineStart.UNDISPATCHED) { admission.run(first) { "next" } }
            assertFalse(next.isCompleted)
            release.countDown()
            assertEquals("next", withTimeout(5_000) { next.await() })
        } finally {
            release.countDown()
        }
    }

    @Test fun expiredQueueEntryDoesNotRunOrKeepCapacity() = runBlocking {
        val admission = DocumentAdmission(1, 1, 2, 2, queueMillis = 50)
        val release = CompletableDeferred<Unit>()
        val active = async(start = CoroutineStart.UNDISPATCHED) { admission.run(first) { release.await() } }
        try {
            assertTrue(runCatching { admission.run(first.copy(installationId = "second")) { error("not dispatched") } }.exceptionOrNull() is DocumentAdmission.Busy)
        } finally {
            release.complete(Unit)
        }
        active.await()
        assertEquals("available", admission.run(first.copy(installationId = "second")) { "available" })
    }
}
