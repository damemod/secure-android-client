package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class PluginImportTest {
    private val approved = InstalledPlugin(
        manifest = PluginManifest(id = "example.source"), checksum = "first", enabled = true, domainConfirmed = true,
    )

    @Test
    fun identicalImportPreservesApprovedStateWithoutWriting() {
        val incoming = approved.copy(enabled = false, domainConfirmed = false)
        val result = PluginImport.install(listOf(approved), incoming) { fail("must not rewrite approved state") }
        assertSame(PluginImportResult.AlreadyInstalled, result)
        assertEquals(true, approved.enabled)
        assertEquals(true, approved.domainConfirmed)
    }

    @Test
    fun changedChecksumRequiresConfirmationBeforeAnyWrite() {
        val incoming = approved.copy(checksum = "different", enabled = false, domainConfirmed = false)
        val result = PluginImport.install(listOf(approved), incoming) { fail("must not replace before confirmation") }
        assertEquals(PluginImportResult.Replacement(incoming), result)
    }

    @Test
    fun newPluginIsPersistedBeforeItsResultIsReturned() {
        val incoming = approved.copy(manifest = approved.manifest.copy(id = "other"), enabled = false, domainConfirmed = false)
        var written: List<InstalledPlugin>? = null
        val result = PluginImport.install(listOf(approved), incoming) { written = it }
        assertEquals(listOf(approved, incoming), written)
        assertEquals(PluginImportResult.Installed(written!!), result)
        try {
            PluginImport.install(listOf(approved), incoming) { error("write failed") }
            fail("write failure must not produce a success result")
        } catch (expected: IllegalStateException) {
            assertEquals("write failed", expected.message)
        }
    }
}
