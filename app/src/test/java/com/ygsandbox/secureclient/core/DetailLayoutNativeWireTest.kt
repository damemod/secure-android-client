package com.ygsandbox.secureclient.core

import com.ygsandbox.secureclient.domain.model.DetailField
import com.ygsandbox.secureclient.domain.model.DetailLayoutNode
import com.ygsandbox.secureclient.domain.model.DetailMetadataSlotPatch
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.io.File

class DetailLayoutNativeWireTest {
    @Test fun validatedNativeManifestDecodesIntoBoundedKotlinTree() {
        val fixture = System.getenv("P4_LAYOUT_MANIFEST")
        // The host JNI integration test is enabled only with its explicit fixture and native library.
        assumeTrue(!fixture.isNullOrBlank())
        val source = File(requireNotNull(fixture)).readText()
        val plugin = NativeBridge.importPluginDecoded(source)
        assertFalse(plugin.enabled)
        assertFalse(plugin.domainConfirmed)
        val expected = DetailLayoutNode.Row(listOf(
            DetailLayoutNode.Field(DetailField.Description),
            DetailLayoutNode.Column(listOf(
                DetailLayoutNode.Field(DetailField.Author),
                DetailLayoutNode.Field(DetailField.Tags),
            )),
        ))
        assertEquals(expected, plugin.manifest.presentation?.detailLayout)
    }

    @Test fun conditionalLayoutMaintainsTypedFieldsAcrossJni() {
        val fixture = System.getenv("P4_CONDITIONAL_LAYOUT_MANIFEST")
        assumeTrue(!fixture.isNullOrBlank())
        val plugin = NativeBridge.importPluginDecoded(File(requireNotNull(fixture)).readText())
        assertEquals(
            DetailLayoutNode.WhenPresent(DetailField.Author, DetailLayoutNode.Field(DetailField.Description)),
            plugin.manifest.presentation?.detailLayout,
        )
    }

    @Test fun metadataSlotScopeIsPreservedAcrossJni() {
        val fixture = System.getenv("P4_METADATA_SLOT_MANIFEST")
        assumeTrue(!fixture.isNullOrBlank())
        val plugin = NativeBridge.importPluginDecoded(File(requireNotNull(fixture)).readText())
        val patch = plugin.manifest.presentation?.detailMetadataSlotV1
        assertTrue(patch is DetailMetadataSlotPatch.Replace)
        assertEquals(null, plugin.manifest.presentation?.detailLayout)
        assertTrue(plugin.manifest.permissions.isEmpty())
    }
}
