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

        assertEquals(a, CardSource.resolve(card, listOf(b, a)))
        assertNull(CardSource.resolve(card, listOf(b)))
        assertNull(CardSource.resolve(card.copy(sourceId = ""), listOf(a, b)))
        assertNull(CardSource.resolve(card.copy(sourceChecksum = ""), listOf(a, b)))
        assertNull(CardSource.resolve(card, listOf(a.copy(checksum = "changed"), b)))
        assertNull(CardSource.resolve(card, listOf(a.copy(enabled = false), b)))
        assertNull(CardSource.resolve(card, listOf(a.copy(domainConfirmed = false), b)))
    }

    @Test fun historyKeepsBothCollidingLegacySpellingsAndUpdatesTheExactRow() {
        val scoped = Card(id = "1", sourceId = "a")
        val literal = Card(id = "v1:1:a:1")
        val latest = scoped.copy(title = "updated")
        assertEquals(listOf(literal, latest), MediaIdentity.appendHistory(listOf(scoped, literal), latest))
    }

    @Test fun favoriteIdentitiesMatchNativeUtf16Vectors() {
        assertEquals("s:1:a:1", MediaIdentity.favoriteKey("a", "1"))
        assertEquals("u:v1:1:a:1", MediaIdentity.favoriteKey("", "v1:1:a:1"))
        assertEquals("s:4:a:😀:x:y", MediaIdentity.favoriteKey("a:😀", "x:y"))
        assertEquals("s:1: :x", MediaIdentity.favoriteKey(" ", "x"))
    }

    @Test fun favoritesAndWatchedAreScopedToSource() {
        val a = Card(id = "shared", sourceId = "aaa", title = "A")
        val b = Card(id = "shared", sourceId = "bbb", title = "B")
        val holder = ListingStateHolder()
        holder.seed(emptySet(), emptySet(), listOf(a, b))
        val first = holder.toggleFavorite(MediaIdentity.favoriteKey(a), emptyList())
        val second = holder.toggleFavorite(MediaIdentity.favoriteKey(b), first.cards)
        assertEquals(listOf(a, b), second.cards)
        assertEquals(2, second.ids.size)
        assertEquals(listOf(b), holder.toggleFavorite(MediaIdentity.favoriteKey(a), second.cards).cards)
        assertEquals(listOf(b), FilterWatched()(listOf(a, b), setOf(MediaIdentity.favoriteKey(a)), true))
        assertEquals(listOf(a, b), FilterWatched()(listOf(a, b), setOf(MediaIdentity.favoriteKey(a)), false))
        assertNotEquals(MediaIdentity.key("aaa", "x:bbb"), MediaIdentity.key("aaa:x", "bbb"))
    }
}
