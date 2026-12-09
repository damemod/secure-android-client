package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Settings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SettingsStoreTest {
    private val hosts = listOf("origin.invalid")
    private val legacy = Settings(connectionMode = "auto", bridgeUrl = "http://127.0.0.1:8787/fetch", relayHttpsOnly = false)

    @Test fun localHttpIsOptOutAndUnconfirmedEditsCannotDisableProtection() = runBlocking {
        var disk = Settings()
        val store = SettingsStore({ disk }, { disk = it })
        val auth = DownloadAuthorizations().issue("site", hosts)!!
        val strict = store.documentOptions(auth, false)
        assertTrue(strict.relayHttpsOnly)
        assertTrue(runCatching { store.update { it.copy(relayHttpsOnly = false) } }.isFailure)
        assertTrue(strict.isCurrent)
        store.update(confirmTransport = true) { it.copy(relayHttpsOnly = false) }
        assertFalse(strict.isCurrent)
        assertFalse(store.documentOptions(auth, false).relayHttpsOnly)
    }

    @Test fun windowsSharePolicyGenerationButNotSourceRevocation() = runBlocking {
        var disk = legacy
        val network = SettingsStore({ disk }, { disk = it })
        val source = DownloadAuthorizations()
        val first = source.issue("site", hosts)!!
        val second = DownloadAuthorizations().issue("site", hosts)!!
        val firstRequest = network.documentOptions(first, false)
        val secondRequest = network.documentOptions(second, true)
        network.update(confirmTransport = true) { it.copy(relayHttpsOnly = true) }
        assertFalse(firstRequest.isCurrent)
        assertFalse(secondRequest.isCurrent)
        assertTrue(first.isCurrent)
        val strict = network.documentOptions(second, false)
        assertTrue(strict.relayHttpsOnly)
        assertTrue(strict.isCurrent)
        assertEquals(legacy.bridgeUrl, strict.relayUrl)
        network.update { it.copy(palette = "slate") }
        assertTrue(strict.isCurrent)
        val recreated = SettingsStore({ disk }, { disk = it }).documentOptions(second, false)
        assertTrue(recreated.relayHttpsOnly)
        assertEquals("auto", recreated.connectionMode)
    }

    @Test fun failedPolicyWriteRevokesQueuedRequestsUntilExplicitRetry() = runBlocking {
        var fail = true
        var disk = legacy
        val network = SettingsStore({ disk }, {
            disk = it
            if (fail) error("directory sync failed")
        })
        val authorization = DownloadAuthorizations().issue("site", hosts)!!
        val stale = network.documentOptions(authorization, false)
        assertTrue(runCatching { network.update(confirmTransport = true) { it.copy(relayHttpsOnly = true) } }.isFailure)
        assertFalse(stale.isCurrent)
        assertFalse(network.documentOptions(authorization, false).isCurrent)
        assertTrue(runCatching { network.update { it.copy(palette = "slate") } }.isFailure)
        assertTrue(disk.relayHttpsOnly)
        fail = false
        network.update(confirmTransport = true) { it.copy(relayHttpsOnly = true) }
        assertTrue(network.documentOptions(authorization, false).isCurrent)
        assertFalse(stale.isCurrent)
    }
    @Test fun explicitConfirmationCanRestoreOriginalPolicyWithoutReusingOldGrant() = runBlocking {
        var disk = legacy
        var fail = true
        val network = SettingsStore({ disk }, {
            disk = it
            if (fail) error("possibly published")
        })
        val auth = DownloadAuthorizations().issue("site", hosts)!!
        val before = network.documentOptions(auth, false)
        assertTrue(runCatching {
            network.update(confirmTransport = true) { it.copy(connectionMode = "relay") }
        }.isFailure)
        assertEquals("relay", disk.connectionMode)
        assertFalse(before.isCurrent)
        fail = false
        network.update(confirmTransport = true) { it.copy(connectionMode = legacy.connectionMode) }
        val after = network.documentOptions(auth, false)
        assertTrue(after.isCurrent)
        assertEquals(legacy.connectionMode, after.connectionMode)
        assertEquals(legacy, disk)
        assertFalse(before.isCurrent)
    }
    @Test fun confirmedReselectionReopensSameDirectPolicyAfterFailedWriteBeforeCommit() = runBlocking {
        var disk = Settings()
        var fail = true
        val writes = mutableListOf<String>()
        val store = SettingsStore({ disk }, {
            writes.add(it.connectionMode)
            if (fail) error("not committed")
            disk = it
        })
        val grant = DownloadAuthorizations().issue("site", hosts)!!
        val stale = store.documentOptions(grant, false)
        assertTrue(runCatching { store.update(confirmTransport = true) { it.copy(connectionMode = "relay") } }.isFailure)
        assertEquals("direct", disk.connectionMode)
        assertFalse(stale.isCurrent)
        assertFalse(store.documentOptions(grant, false).isCurrent)
        fail = false
        store.update(confirmTransport = true) { it.copy(connectionMode = "direct") }
        assertEquals(listOf("relay","direct"), writes)
        assertTrue(store.documentOptions(grant, false).isCurrent)
        assertFalse(stale.isCurrent)
    }

    @Test fun unrelatedWindowEditPreservesSettingPublishedByFailedWrite() = runBlocking {
        var disk = legacy
        var readable = true
        var fail = true
        val store = SettingsStore({ check(readable); disk }, {
            disk = it
            if (fail) { readable = false; error("directory sync") }
        })
        assertTrue(runCatching { store.update { it.copy(hideWatched = false) } }.isFailure)
        assertNull(store.publishDocument { it })
        assertTrue(runCatching { store.update { it.copy(palette = "slate") } }.isFailure)
        readable = true
        fail = false
        store.update { it.copy(palette = "slate") }
        assertFalse(disk.hideWatched)
        assertEquals(disk, store.publishDocument { it })
    }
}
