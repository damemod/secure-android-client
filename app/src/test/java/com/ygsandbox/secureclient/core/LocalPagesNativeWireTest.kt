package com.ygsandbox.secureclient.core

import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalPagesNativeWireTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun acceptedLocalPagesSurviveKotlinStorageRoundTripWithoutAuthority() {
        val fixture = System.getenv("P4_LOCAL_PAGES_MANIFEST")
        assumeTrue(!fixture.isNullOrBlank())
        val imported = NativeBridge.importPluginDecoded(File(requireNotNull(fixture)).readText())
        val plan = requireNotNull(imported.manifest.site?.localPages)
        assertEquals("catalog", plan.entry)
        assertEquals("credits", plan.pages.first().links.single().target)
        assertEquals("A local info page.", plan.pages.last().body)
        val installed = imported.copy(installationId = UUID.randomUUID().toString())
        assertFalse(installed.enabled)
        assertFalse(installed.domainConfirmed)
        NativeBridge.storageSavePlugins(folder.root.path, listOf(installed))
        assertEquals(installed, NativeBridge.storageLoadPlugins(folder.root.path).single())
    }

    @Test fun nativeManifestCarriesNamedCatalogDetailWithoutEnablingThePlugin() {
        val fixture = System.getenv("P4_CATALOG_DETAIL_MANIFEST")
        assumeTrue(!fixture.isNullOrBlank())
        val imported = NativeBridge.importPluginDecoded(File(requireNotNull(fixture)).readText())
        val route = requireNotNull(imported.manifest.site?.catalogDetailV1)
        assertEquals("work_details", route.id)
        assertEquals("Work details", route.title)
        assertFalse(route.directPlay)
        assertFalse(imported.enabled)
        assertFalse(imported.domainConfirmed)
    }

    @Test fun nativeCatalogDirectPlayIsExplicitAndDoesNotAuthorizeMedia() {
        val fixture = System.getenv("P5_DIRECT_PLAY_MANIFEST")
        assumeTrue(!fixture.isNullOrBlank())
        val imported = NativeBridge.importPluginDecoded(File(requireNotNull(fixture)).readText())
        assertTrue(imported.manifest.site?.catalogDetailV1?.directPlay == true)
        assertFalse(imported.enabled)
        assertFalse(imported.domainConfirmed)
    }
}
