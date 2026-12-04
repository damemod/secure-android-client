package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.MediaIdentity
import com.ygsandbox.secureclient.domain.model.PluginKind
import com.ygsandbox.secureclient.domain.model.PluginManifest
import com.ygsandbox.secureclient.domain.model.SiteSpec
import com.ygsandbox.secureclient.presentation.ListingStateHolder
import org.junit.Assert.*
import org.junit.Test

class CardSourceTest {
    private fun source(id: String) = InstalledPlugin(
        manifest = PluginManifest(id = id, kind = PluginKind.Site,
            site = SiteSpec(domains = listOf("$id.invalid"), endpoints = mapOf("detail" to "template"))),
        checksum = "checksum-$id", enabled = true, domainConfirmed = true,
    )

    @Test fun savedCardsResolveOnlyTheirOriginalConfirmedManifest() {
        val a = source("aaa")
        val b = source("bbb")
        val card = Card(id = "shared", sourceId = "aaa", sourceChecksum = a.checksum)
        val grants = listOf("aaa.invalid", "bbb.invalid")
        assertEquals(a, CardSource.resolve(card, listOf(b, a), grants))
        assertNull(CardSource.resolve(card, listOf(b), grants))
        assertNull(CardSource.resolve(card.copy(sourceId = ""), listOf(a, b), grants))
        assertNull(CardSource.resolve(card.copy(sourceChecksum = ""), listOf(a, b), grants))
        assertNull(CardSource.resolve(card, listOf(a.copy(checksum = "changed"), b), grants))
        assertNull(CardSource.resolve(card, listOf(a.copy(enabled = false), b), grants))
        assertNull(CardSource.resolve(card, listOf(a.copy(domainConfirmed = false), b), grants))
        assertNull(CardSource.resolve(card, listOf(a, b), listOf("bbb.invalid")))
    }

    @Test fun favoritesAndWatchedAreScopedToSource() {
        val a = Card(id = "shared", sourceId = "aaa", title = "A")
        val b = Card(id = "shared", sourceId = "bbb", title = "B")
        val holder = ListingStateHolder()
        holder.seed(emptySet(), emptySet(), listOf(a, b))
        val first = holder.toggleFavorite(MediaIdentity.key(a), emptyList())
        val second = holder.toggleFavorite(MediaIdentity.key(b), first.cards)
        assertEquals(listOf(a, b), second.cards)
        assertEquals(2, second.ids.size)
        assertEquals(listOf(b), holder.toggleFavorite(MediaIdentity.key(a), second.cards).cards)
        assertEquals(listOf(b), FilterWatched()(listOf(a, b), setOf(MediaIdentity.key(a)), true))
        assertEquals(listOf(a, b), FilterWatched()(listOf(a, b), setOf(MediaIdentity.key(a)), false))
        assertNotEquals(MediaIdentity.key("aaa", "x:bbb"), MediaIdentity.key("aaa:x", "bbb"))
    }
}
