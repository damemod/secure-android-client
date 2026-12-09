package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.CatalogDetailPage
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginManifest
import com.ygsandbox.secureclient.domain.model.SiteSpec
import org.junit.Assert.*
import org.junit.Test

class CatalogDetailTargetTest {
    private val page = CatalogDetailPage("work_details", "Work details")
    private val source = InstalledPlugin(
        manifest = PluginManifest(id = "source", site = SiteSpec(
            domains = listOf("example.invalid"), endpoints = mapOf("detail" to "https://example.invalid/{id}"),
            catalogDetailV1 = page,
        )),
        checksum = "digest", enabled = true, domainConfirmed = true, installationId = "first",
    )
    private val card = Card(id = "work", title = "Catalog item", sourceId = "source", sourceChecksum = "digest")
    private val home = AppState(plugins = listOf(source), activePluginId = "source", cards = listOf(card))

    @Test fun onlyTheRenderedCatalogOfferFromTheCurrentInstallationCanOpen() {
        val open = catalogDetailTarget(home, home.copy(isLoading = false), card)
        assertEquals(page, open?.catalogPage)
        assertSame(card, open?.card)
        assertNull(catalogDetailTarget(home, home, card.copy()))
        assertNull(catalogDetailTarget(home, home.copy(cards = listOf(card)), card))
        assertNull(catalogDetailTarget(home, home.copy(tab = Tab.Search), card))
        assertNull(catalogDetailTarget(home, home.copy(detail = Detail(id = "other")), card))
        assertNull(catalogDetailTarget(home, home.copy(sessionEpoch = 1), card))
        assertNull(catalogDetailTarget(home, home.copy(plugins = listOf(source.copy(installationId = "second"))), card))
        assertNull(catalogDetailTarget(home, home.copy(plugins = listOf(source.copy(domainConfirmed = false))), card))
    }

    @Test fun directPlaybackRequiresAnExplicitOptInAndTheCurrentHomeCard() {
        assertNull(catalogPlaybackTarget(home, home, card))
        val enabled = source.copy(manifest = source.manifest.copy(site =
            source.manifest.site?.copy(catalogDetailV1 = page.copy(directPlay = true))))
        val catalog = home.copy(plugins = listOf(enabled))
        assertSame(enabled, catalogPlaybackTarget(catalog, catalog, card)?.source)
        assertNull(catalogPlaybackTarget(catalog, catalog.copy(sessionEpoch = 1), card))
        assertNull(catalogPlaybackTarget(catalog, catalog.copy(tab = Tab.Search), card))
        assertNull(catalogPlaybackTarget(catalog, home, card))

        val direct = AppStateTransitions.detailOpened(catalog, Detail(id = card.id), card.id)
            .copy(catalogPlayback = true)
        val closed = AppStateTransitions.detailClosed(direct)
        assertFalse(closed.catalogPlayback)
        assertSame(catalog.cards, closed.cards)
    }

    @Test fun closingDetailKeepsTheCatalogWithoutKeepingItsRoute() {
        val opened = AppStateTransitions.detailOpened(home, Detail(id = card.id), card.id).copy(catalogDetailPage = page)
        val after = AppStateTransitions.detailClosed(opened)
        assertSame(home.cards, after.cards)
        assertNull(after.catalogDetailPage)
        assertNull(AppStateTransitions.sourceCleared(opened, "other").catalogDetailPage)
    }
}
