package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Test

class PluginImportTest {
    private val approved = InstalledPlugin(
        manifest = PluginManifest(id = "example.source"), checksum = "first", enabled = true, domainConfirmed = true,
    )

    @Test
    fun identicalImportPreservesApprovedStateWithoutWriting() {
        val incoming = approved.copy(enabled = false, domainConfirmed = false)
        val result = PluginImport.install(listOf(approved), incoming)
        assertSame(PluginImportResult.AlreadyInstalled, result)
        assertEquals(true, approved.enabled)
        assertEquals(true, approved.domainConfirmed)
    }

    @Test
    fun changedChecksumRequiresConfirmationBeforeAnyWrite() {
        val incoming = approved.copy(checksum = "different", enabled = false, domainConfirmed = false)
        val result = PluginImport.install(listOf(approved), incoming)
        assertEquals(PluginImportResult.Replacement(approved, incoming), result)
    }

    @Test
    fun staleConfirmationCannotOverwriteEvenAnIdenticalNewInstallation() {
        val incoming = approved.copy(checksum = "next", enabled = false, domainConfirmed = false)
        val replacement = PluginImport.install(listOf(approved), incoming) as PluginImportResult.Replacement
        val other = approved.copy(manifest = approved.manifest.copy(id = "other"))
        assertSame(approved, replacement.original)
        assertNull(replacement.confirmedPlugins(listOf(approved.copy())))
        assertNull(replacement.confirmedPlugins(listOf(other)))
        assertEquals(listOf(other, incoming), replacement.confirmedPlugins(listOf(approved, other)))
    }

    @Test
    fun newPluginProducesAnInstallCandidate() {
        val incoming = approved.copy(manifest = approved.manifest.copy(id = "other"), enabled = false, domainConfirmed = false)
        assertEquals(PluginImportResult.Installed(listOf(approved, incoming)),
            PluginImport.install(listOf(approved), incoming))
    }
}
