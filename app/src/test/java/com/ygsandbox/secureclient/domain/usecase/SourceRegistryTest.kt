package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginManifest
import com.ygsandbox.secureclient.domain.model.SiteSpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SourceRegistryTest {
    private val browsing = listOf("shared.example.invalid")
    private val media = listOf("media.example.invalid")

    private fun source(id: String) = InstalledPlugin(
        manifest = PluginManifest(id = id, site = SiteSpec(domains = browsing, mediaHosts = media)),
        enabled = true,
        domainConfirmed = true,
    )

    @Test
    fun recoveryRequiresFailedFirstReadAndPublishesInertReadbackOnlyOnce() = runBlocking {
        val inert = source("restored").copy(enabled = false, domainConfirmed = false, installationId = "fresh")
        var disk: List<InstalledPlugin>? = null
        val preview = RecoveryPreview(RecoverySnapshot("registry", "fixture"), listOf(RecoveryRow("restored", "review")))
        var writes = 0
        var publish = false
        val registry = SourceRegistry({ disk ?: throw IOException("broken registry") }, { error("normal write") },
            object : RegistryRecovery {
                override fun preview() = preview
                override fun restore(selection: RecoverySelection) {
                    assertEquals(preview.snapshot, selection.snapshot)
                    if (publish) disk = listOf(inert)
                    writes++
                    throw IOException("rename committed; sync uncertain")
                }
            })
        val selection = RecoverySelection(preview.snapshot, listOf(0))
        assertTrue(runCatching { registry.previewRecovery() }.isFailure)
        assertTrue(runCatching { registry.load() }.isFailure)
        assertTrue(registry.canRecover.value)
        assertEquals(preview, registry.previewRecovery())
        assertTrue(runCatching { registry.restoreSelection(selection) }.isFailure)
        assertTrue(registry.canRecover.value)
        assertFalse(registry.recoveryWriteWarning.value)
        publish = true
        assertTrue(runCatching { registry.restoreSelection(selection) }.isFailure)
        assertTrue(registry.recoveryWriteWarning.value)
        assertSame(inert, registry.snapshots.value!!.plugins.single())
        assertFalse(registry.canRecover.value)
        assertNull(registry.issue(DownloadAuthorizations(), inert, browsing, media = false))
        assertTrue(runCatching { registry.restoreSelection(selection) }.isFailure)
        assertEquals(2, writes)
    }

    @Test
    fun identityWriteFailureDoesNotOfferArchiveRecoveryOrPublishUndurableSources() = runBlocking {
        val old = source("old")
        val identified = old.copy(installationId = "durable-id")
        var writable = false
        val summary = SourceIdentitySummary(1, listOf("Existing source"))
        val registry = SourceRegistry(read = {
            if (!writable) throw SourceIdentityWriteException(summary, IOException("disk full"))
            listOf(identified)
        }, save = { error("unexpected save") }, recovery = object : RegistryRecovery {
            override fun preview(): RecoveryPreview = error("recovery unavailable")
            override fun restore(selection: RecoverySelection) = error("recovery unavailable")
        })
        val owner = DownloadAuthorizations()
        assertTrue(runCatching { registry.load() }.exceptionOrNull() is SourceIdentityWriteException)
        assertEquals(summary, registry.identityWritePending.value)
        assertFalse(registry.canRecover.value)
        assertNull(registry.snapshots.value)
        assertNull(registry.issue(owner, old, browsing, media = false))

        writable = true
        assertSame(identified, registry.load().single())
        assertNull(registry.identityWritePending.value)
        assertFalse(registry.canRecover.value)
        assertNull(registry.issue(owner, old, browsing, media = false))
        assertNotNull(registry.issue(owner, identified, browsing, media = false))
    }

    @Test
    fun identityCapacityFailureOffersSelectionWithoutPublishingSources() = runBlocking {
        val preview = RecoveryPreview(RecoverySnapshot("registry", "fixture"), emptyList())
        val registry = SourceRegistry(read = {
            throw SourceIdentityWriteException(SourceIdentitySummary(1, emptyList()), IOException("capacity"), capacity = true)
        }, save = { error("unexpected save") }, recovery = object : RegistryRecovery {
            override fun preview() = preview
            override fun restore(selection: RecoverySelection) = error("unexpected restore")
        })
        assertTrue(runCatching { registry.load() }.isFailure)
        assertNull(registry.snapshots.value)
        assertTrue(registry.canRecover.value)
        assertEquals(preview, registry.previewRecovery())
    }

    @Test
    fun firstImportReadbackPublishesPersistedUnconfirmedSourceAfterWriteError() = runBlocking {
        val imported = source("fresh").copy(domainConfirmed = false, enabled = false)
        var disk = emptyList<InstalledPlugin>()
        val registry = SourceRegistry({ disk }, {
            disk = it
            throw IOException("sync reported an error after rename")
        })
        val original = registry.load()
        assertTrue(original.isEmpty())
        assertTrue(runCatching { registry.commit(original, listOf(imported)) }.isFailure)
        val recovered = registry.load()
        assertSame(imported, recovered.single())
        assertNull(registry.issue(DownloadAuthorizations(), recovered.single(), browsing, media = false))
    }

    @Test
    fun removingSourceRevokesAcrossOwnersWithoutTransferringSharedHostConsent() = runBlocking {
        val old = source("original")
        val other = source("other")
        val imported = source("new").copy(enabled = false, domainConfirmed = false)
        var disk = listOf(old, other, imported)
        val registry = SourceRegistry({ disk }, { disk = it })
        val before = registry.load()
        val first = DownloadAuthorizations()
        val second = DownloadAuthorizations()
        val browsingPermit = checkNotNull(registry.issue(first, old, browsing, media = false))
        val mediaPermit = checkNotNull(registry.issue(second, old, media, media = true))
        val survivor = checkNotNull(registry.issue(second, other, browsing, media = false))
        assertNull(registry.issue(first, old, media, media = false))
        registry.commit(before, listOf(other, imported))
        assertFalse(browsingPermit.isCurrent)
        assertFalse(mediaPermit.isCurrent)
        assertTrue(survivor.isCurrent)
        assertNull(registry.issue(first, old, browsing, media = false))
        assertNull(registry.issue(first, imported, browsing, media = false))
        val reinstalled = old.copy()
        registry.commit(registry.load(), disk + reinstalled)
        assertNull(registry.issue(first, old, browsing, media = false))
        assertNotNull(registry.issue(first, reinstalled, browsing, media = false))
    }

    @Test
    fun uncertainCommitBlocksPermitsAndOtherWritersUntilDurableReadback() = runBlocking {
        val plugin = source("original")
        var disk = listOf(plugin)
        var failRead = false
        var writes = 0
        val registry = SourceRegistry({
            if (failRead) throw IOException("sync still unavailable")
            disk
        }, {
            disk = it
            writes++
            failRead = true
            throw IOException("directory sync failed")
        })
        val original = registry.load()
        val first = DownloadAuthorizations()
        val second = DownloadAuthorizations()
        val permit = checkNotNull(registry.issue(first, plugin, browsing, media = false))
        assertTrue(runCatching { registry.commit(original, emptyList()) }.exceptionOrNull() is IOException)
        assertFalse(permit.isCurrent)
        assertNull(registry.issue(second, plugin, browsing, media = false))
        assertTrue(runCatching { registry.commit(original, original + source("other")) }.isFailure)
        failRead = false
        // A successful readback of the removal still cannot authorize the old instance.
        assertNull(registry.issue(second, plugin, browsing, media = false))
        assertTrue(checkNotNull(registry.snapshots.value).plugins.isEmpty())
        assertTrue(registry.load().isEmpty())
        assertTrue(runCatching { registry.commit(original, original + source("other")) }.isFailure)
        assertEquals(1, writes)
        assertNull(registry.issue(second, plugin, browsing, media = false))
    }

    @Test
    fun retryReissuesOnlyAfterReadbackVerifiesTheOriginalInstallation() = runBlocking {
        val plugin = source("original")
        var durable = true
        val registry = SourceRegistry({
            if (!durable) throw IOException("sync unavailable")
            listOf(plugin.copy())
        }, {
            durable = false
            throw IOException("write failed")
        })
        val installed = registry.load().single()
        val owner = DownloadAuthorizations()
        val original = checkNotNull(registry.issue(owner, installed, browsing, media = false))
        assertTrue(runCatching { registry.commit(listOf(installed), emptyList()) }.isFailure)
        assertFalse(original.isCurrent)
        assertNull(registry.issue(owner, installed, browsing, media = false))

        durable = true
        val retried = checkNotNull(registry.issue(owner, installed, browsing, media = false))
        assertTrue(retried.isCurrent)
        assertFalse(original.isCurrent)
    }
}
