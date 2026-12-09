package com.ygsandbox.secureclient.core

import com.ygsandbox.secureclient.domain.usecase.AuthorEdit
import com.ygsandbox.secureclient.domain.usecase.RecoverySelection
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class RegistryAuthorWireTest {
    @Test fun explicitEditReopensWithNewIdentityAndNoPermissions() {
        assumeTrue(System.getenv("P4_LAYOUT_MANIFEST") != null)
        val root = Files.createTempDirectory("author-wire-").toFile()
        try {
            val bytes = requireNotNull(javaClass.getResourceAsStream("/recovery/invalid-card-author.json")).use { it.readBytes() }
            val source = root.resolve("source-registry.json")
            source.writeBytes(bytes)
            val preview = NativeBridge.previewRegistry(root.path)
            assertEquals("replace_invalid_author", preview.rows.single().status)
            val base = RecoverySelection(preview.snapshot, listOf(0))
            assertThrows(NativeBridge.CoreException::class.java) {
                NativeBridge.restoreRegistry(root.path, base)
            }
            assertArrayEquals(bytes, source.readBytes())
            NativeBridge.restoreRegistry(root.path, base.copy(authorEdits = listOf(AuthorEdit(0, ".creator"))))
            val item = NativeBridge.storageLoadPlugins(root.path).single()
            assertEquals(".creator", item.manifest.site?.selectors?.get("cardAuthor")?.selector)
            assertFalse(item.enabled || item.domainConfirmed)
            assertNotEquals("synthetic-before", item.installationId)
            assertArrayEquals(bytes, root.resolve("source-registry-recovery-backup.json").readBytes())
        } finally { root.deleteRecursively() }
    }
}
