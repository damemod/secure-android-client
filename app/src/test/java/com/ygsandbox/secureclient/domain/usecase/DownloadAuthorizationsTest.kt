package com.ygsandbox.secureclient.domain.usecase

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadAuthorizationsTest {
    @org.junit.Test fun revokedImagesDisappearBeforeRegistryPublicationAndCannotReturn() {
        val shown = mutableMapOf<String, String>()
        val owner = DownloadAuthorizations { shown.remove(it) }
        val permit = requireNotNull(owner.issue("a", listOf("a.invalid")))
        permit.publishIfCurrent { shown["a"] = "old" }
        shown["b"] = "independent"
        owner.revoke("a")
        permit.publishIfCurrent { shown["a"] = "late" }
        org.junit.Assert.assertEquals(mapOf("b" to "independent"), shown)
    }

    @Test
    fun finalPublicationDoesNotBorrowTheNativeDiskMonitor() {
        val owner = DownloadAuthorizations()
        val document = checkNotNull(owner.issue("a", listOf("a.invalid")))
        val media = checkNotNull(owner.issue("a", listOf("cdn.a.invalid")))
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            synchronized(document.revoked) {
                assertTrue(executor.submit<Boolean> {
                    document.publishIfCurrent { assertTrue(media.publishIfCurrent {}) }
                }.get(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            owner.revoke("a")
            assertFalse(document.publishIfCurrent { error("revoked document was published") })
            assertFalse(media.publishIfCurrent { error("revoked media was published") })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun revokingOneSourceNeverRevivesItsOutstandingRequests() {
        val authority = DownloadAuthorizations()
        val hosts = listOf("media.example.invalid")
        val running = checkNotNull(authority.issue("a", hosts))
        val queued = checkNotNull(authority.issue("a", hosts))
        val unrelated = checkNotNull(authority.issue("b", hosts))

        authority.revoke("a")
        assertFalse(running.isCurrent)
        assertFalse(queued.isCurrent)
        assertTrue(unrelated.isCurrent)
        // A persistence failure leaves old UI state present but can't issue a permit.
        assertNull(authority.issue("a", hosts))

        authority.sourceChangePublished("a")
        assertTrue(checkNotNull(authority.issue("a", hosts)).isCurrent)
        assertFalse(queued.isCurrent)
    }

    @Test
    fun closingAnIssuerRevokesEveryPermitAndPreventsReissuance() {
        val old = DownloadAuthorizations()
        val hosts = listOf("media.example.invalid")
        val first = checkNotNull(old.issue("a", hosts))
        val second = checkNotNull(old.issue("b", hosts))

        val closed = synchronized(first.revoked) {
            old.close().also {
                assertNull(old.issue("a", hosts))
                assertFalse(it.isCompleted)
            }
        }
        kotlinx.coroutines.runBlocking { closed.await() }
        assertTrue(first.revoked.get())
        old.sourceChangePublished("a")

        assertFalse(first.isCurrent)
        assertFalse(second.isCurrent)
        assertNull(old.issue("a", hosts))
        assertTrue(checkNotNull(DownloadAuthorizations().issue("a", hosts)).isCurrent)
    }
}
