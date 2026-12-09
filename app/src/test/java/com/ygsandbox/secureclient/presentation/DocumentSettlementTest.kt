package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.domain.usecase.SettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class DocumentSettlementTest {
    @Test
    fun publishingWindowObservesCommittedBlocksBeforeCheckingResult() = runBlocking {
        var window = Settings()
        val settings = SettingsStore({ window }, {})
        settings.load()
        val ready = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        val recorded = mutableListOf<String>()
        val request = async {
            settleDocument(
                settings, { true }, { ready.complete(Unit); reply.await() },
                syncSettings = { window = it },
            ) { _, _ ->
                recorded.add(if ("sample" in window.blockedTerms) "discard" else "publish")
            }
        }
        withTimeout(5_000) { ready.await() }
        settings.update { it.copy(blockedTerms = listOf("sample")) }
        assertEquals(emptyList<String>(), window.blockedTerms)
        reply.complete(Unit)
        withTimeout(5_000) { request.await() }
        assertEquals(listOf("discard"), recorded)
    }

    @Test
    fun optionalMediaFailureSettlesWithoutGrantAndCancellationStillPropagates() = runBlocking {
        val settings = SettingsStore({ Settings() }, {})
        val published = mutableListOf<String?>()
        settleDocument(settings, { true }, {
            optionalMediaGrant<String> { throw IllegalStateException("fixture") }
        }) { _, media -> published.add(media) }
        assertEquals(listOf(null), published)

        val cancelled = try {
            optionalMediaGrant<String> { throw kotlinx.coroutines.CancellationException("fixture") }
            false
        } catch (_: kotlinx.coroutines.CancellationException) {
            true
        }
        assertEquals(true, cancelled)
    }

    @Test
    fun lateMediaGrantCannotEnterOldDetailPublicationAfterReplacement() = runBlocking {
        val settings = SettingsStore({ Settings() }, {})
        val requests = WindowRequest()
        val old = requests.invalidate()
        val grantStarted = CompletableDeferred<Unit>()
        val grantResult = CompletableDeferred<String>()
        val published = mutableListOf<String>()

        // No coroutine cancellation: a late result must be rejected by the
        // production publication check itself.
        val stale = async {
            settleDocument(settings, { requests.isCurrent(old) }, {
                grantStarted.complete(Unit)
                grantResult.await()
            }) { _, media -> published.add(media) }
        }
        withTimeout(5_000) { grantStarted.await() }
        val current = requests.invalidate()
        settleDocument(settings, { requests.isCurrent(current) }, { "current" }) { _, media ->
            published.add(media)
        }
        grantResult.complete("old")
        withTimeout(5_000) { stale.await() }
        assertEquals(listOf("current"), published)
    }
}
