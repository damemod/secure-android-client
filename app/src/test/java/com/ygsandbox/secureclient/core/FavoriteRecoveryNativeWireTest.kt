package com.ygsandbox.secureclient.core

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.FavoriteRecoveryScope
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FavoriteRecoveryNativeWireTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun bulkPreviewRejectsStaleChangesAndCannotWidenScope() {
        assumeTrue(System.getenv("FAVORITE_RECOVERY_JNI") == "1")
        val root = temp.root.absolutePath
        val legacy = File(temp.root, "favorites.json")
        legacy.writeText("""["a","v1:1:s:c","present"]""")
        NativeBridge.storageSaveCards(root, "favorites", listOf(Card(id = "present", title = "Retain")))
        val scope = FavoriteRecoveryScope.Missing
        val preview = NativeBridge.previewFavoriteBulkRecovery(root, scope)
        assertEquals(1, preview.missing)
        assertEquals(0, preview.unresolved)
        assertTrue(runCatching {
            NativeBridge.applyFavoriteBulkRecovery(root, FavoriteRecoveryScope.Both, preview.snapshot)
        }.isFailure)
        legacy.writeText("""["a","b","v1:1:s:c","present"]""")
        assertTrue(runCatching { NativeBridge.applyFavoriteBulkRecovery(root, scope, preview.snapshot) }.isFailure)
        val fresh = NativeBridge.previewFavoriteBulkRecovery(root, scope)
        assertEquals(2, fresh.missing)
        val saved = NativeBridge.applyFavoriteBulkRecovery(root, scope, fresh.snapshot)
        assertEquals(setOf("u:present"), saved.ids)
        assertEquals(setOf("v1:1:s:c"), saved.unresolved.keys)
        assertEquals(saved, NativeBridge.favorites(root))
    }

    @Test fun selectedBatchPreservesResolvedCardsAndLegacyFiles() {
        assumeTrue(System.getenv("FAVORITE_RECOVERY_JNI") == "1")
        val root = temp.root.absolutePath
        val legacy = File(temp.root, "favorites.json")
        legacy.writeText("""["a","b","v1:1:s:c","present"]""")
        NativeBridge.storageSaveCards(root, "favorites", listOf(Card(id = "present", title = "Retain")))
        val originals = legacy.readText()
        assertTrue(runCatching { NativeBridge.removeUnavailableFavorites(root, listOf("u:a","u:present"), emptyList()) }.isFailure)
        assertFalse(File(temp.root, "favorite_library_v2.json").exists())
        val saved = NativeBridge.removeUnavailableFavorites(root, listOf("u:a","u:b"), listOf("v1:1:s:c"))
        assertEquals(setOf("u:present"), saved.ids)
        assertEquals(listOf("present"), saved.cards.map { it.id })
        assertTrue(saved.unresolved.isEmpty())
        assertEquals(originals, legacy.readText())
        assertEquals(saved, NativeBridge.favorites(root))
    }
}
