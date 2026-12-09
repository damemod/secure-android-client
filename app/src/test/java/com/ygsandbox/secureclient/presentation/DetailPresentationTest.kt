package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class DetailPresentationTest {
    @Test fun selectedFieldsAreOrderedAndMissingFieldsDoNotCreateEmptyRows() {
        val detail = Detail(title = "Title", description = "Body", tags = listOf("Drama"))
        val fields = listOf(DetailField.Tags, DetailField.Author, DetailField.Description)
        assertEquals(listOf(DetailField.Tags, DetailField.Description), detailPresentationFields(fields, detail))
        assertNull(detailPresentationFields(listOf(DetailField.Author), detail))
        assertNull(detailPresentationFields(null, detail))
        assertNull(detailPresentationFields(emptyList(), detail))
        assertNull(detailPresentationFields(listOf(DetailField.Tags, DetailField.Tags), detail))
    }

    @Test fun nativeLayoutProjectsFieldsAndFallsBackOnInvalidPlans() {
        val description = DetailLayoutNode.Field(DetailField.Description)
        val author = DetailLayoutNode.Field(DetailField.Author)
        val tags = DetailLayoutNode.Field(DetailField.Tags)
        val original = DetailLayoutNode.Row(listOf(description, DetailLayoutNode.Column(listOf(author, tags))))
        val detail = Detail(title = "Title", description = "Body", tags = listOf("Drama"))
        assertEquals(DetailLayoutNode.Row(listOf(description, DetailLayoutNode.Column(listOf(tags)))), detailLayoutProjection(original, detail)?.root)
        assertNull(detailLayoutProjection(original, Detail()))
        assertNull(detailLayoutProjection(DetailLayoutNode.Row(emptyList()), detail))
        assertNull(detailLayoutProjection(DetailLayoutNode.Row(List(9) { tags }), detail))
        var deep: DetailLayoutNode = tags
        repeat(8) { deep = DetailLayoutNode.Column(listOf(deep)) }
        assertNull(detailLayoutProjection(deep, detail))
        assertEquals(2, original.children.size)
    }

    @Test fun conditionsUseOnlyCurrentMetadataAndNeverRestoreHiddenDefaults() {
        val description = DetailLayoutNode.Field(DetailField.Description)
        val conditional = DetailLayoutNode.WhenPresent(DetailField.Author, description)
        val detail = Detail(description = "Body", author = " ")
        assertEquals(DetailLayoutProjection(null), detailLayoutProjection(conditional, detail))
        assertEquals(DetailLayoutProjection(description), detailLayoutProjection(conditional, detail.copy(author = "Author")))
        var deep: DetailLayoutNode = conditional
        repeat(7) { deep = DetailLayoutNode.WhenPresent(DetailField.Tags, deep) }
        assertNull(detailLayoutProjection(deep, detail))
    }

    @Test fun optionalMetadataCanBeRemovedOrReplacedWithoutRestoringHostFields() {
        val description = DetailLayoutNode.Field(DetailField.Description)
        val tags = DetailLayoutNode.Field(DetailField.Tags)
        val detail = Detail(description = "Description")
        assertEquals(DetailLayoutProjection(description), detailSlotProjection(null, description, detail))
        assertEquals(DetailLayoutProjection(null), detailSlotProjection(DetailMetadataSlotPatch.Remove, null, detail))
        val replace = DetailMetadataSlotPatch.Replace(tags)
        assertEquals(DetailLayoutProjection(null), detailSlotProjection(replace, null, detail))
        assertEquals(DetailLayoutProjection(tags), detailSlotProjection(replace, null, detail.copy(tags = listOf("Tag"))))
        val bad = DetailMetadataSlotPatch.Replace(DetailLayoutNode.Row(emptyList()))
        assertNull(detailSlotProjection(bad, null, detail))
    }

    @Test fun sourceBindingPauseReplacementAndTemporarySessionControlDetail() {
        val site = InstalledPlugin(PluginManifest(id="source"), "s", true, true, "site")
        val other = InstalledPlugin(PluginManifest(id="other"), "o", true, true, "other")
        val pack = InstalledPlugin(PluginManifest(id="layout", kind=PluginKind.Presentation,
            presentation=PresentationSpec("grid", "sheet", detailFields=listOf(DetailField.Tags, DetailField.Description))),
            checksum="p", installationId="pack")
        val initial = AppState(plugins=listOf(site, other, pack), activePluginId="source")
        val bound = initial.copy(settings=initial.updatedPackBindings(initial.settings, pack, site, "", false)!!)
        fun AppState.fields() = effectivePack(PluginKind.Presentation)?.first?.manifest?.presentation?.detailFields
        assertEquals(listOf(DetailField.Tags, DetailField.Description), bound.fields())
        assertNull(bound.copy(activePluginId="other").fields())
        assertNull(bound.copy(temporary=true).fields())
        assertNull(bound.copy(plugins=listOf(site.copy(domainConfirmed=false), other, pack)).fields())
        assertNull(bound.copy(plugins=listOf(site, other, pack.copy(checksum="replacement"))).fields())
        assertNull(bound.copy(settings=bound.pauseVisual(bound.settings, pack, true)!!).fields())
    }
}
