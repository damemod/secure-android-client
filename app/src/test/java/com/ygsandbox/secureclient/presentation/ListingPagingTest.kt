package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginManifest
import com.ygsandbox.secureclient.domain.model.SiteSpec
import com.ygsandbox.secureclient.domain.model.listingUrl
import org.junit.Assert.*
import org.junit.Test

class ListingPagingTest {
    private val host = "example.invalid"
    private val site = SiteSpec(
        domains = listOf(host),
        endpoints = mapOf(
            "home" to "https://{domain}/videos?ps=20",
            "search" to "https://{domain}/search?p={page}&q={query}",
        ),
    )
    private val source = InstalledPlugin(PluginManifest(id = "source", site = site), "hash", true, true, "install")
    private val home = AppState(plugins = listOf(source), activePluginId = "source", tab = Tab.Home)

    @Test fun staticHomeCannotTurnOrFetchAnotherPageWhileSearchCan() {
        assertFalse(home.canPaginateListing)
        assertNull(home.listingPageToLoad(1))
        assertEquals("https://example.invalid/videos?ps=20", site.listingUrl("home", host, "", 1))
        assertThrows(IllegalArgumentException::class.java) { site.listingUrl("home", host, "", 2) }
        val search = home.copy(tab = Tab.Search, query = "title")
        assertTrue(search.canPaginateListing)
        assertNull(search.copy(query = "").listingPageToLoad(1))
        assertNull(search.copy(plugins = listOf(source.copy(domainConfirmed = false))).listingPageToLoad(1))
        assertNull(search.copy(tab = Tab.Favorites).listingPageToLoad(1))
    }

    @Test fun pagedUrlsPreservePageSizeAndKeepUserQueryEncoded() {
        val paged = site.copy(endpoints = site.endpoints + ("home" to "https://{domain}/videos?pn={page}&ps=20"))
        assertEquals("https://example.invalid/videos?pn=1&ps=20", paged.listingUrl("home", host, "", 1))
        assertEquals("https://example.invalid/videos?pn=2&ps=20", paged.listingUrl("home", host, "", 2))
        assertEquals(
            "https://example.invalid/search?p=2&q=%7Bpage%7D+%26p%3D99%23",
            paged.listingUrl("search", host, "{page} &p=99#", 2),
        )
    }

    @Test fun requestKeepsCurrentPageAndReadbackPublishesOnlyTheVisibleList() {
        val first = Card(id = "query-page-1")
        val second = Card(id = "query-page-2")
        val search = home.copy(tab = Tab.Search, query = "title", homePage = 7, cards = listOf(first))
        val request = search.listingPageToLoad(1)!!
        assertEquals(2, request)
        assertEquals(1, search.searchPage)
        assertEquals(listOf(first), search.cards)
        assertNull(search.copy(isLoading = true).listingPageToLoad(1))
        assertNull(search.copy(searchPage = Int.MAX_VALUE).listingPageToLoad(1))
        val loaded = AppStateTransitions.listingLoaded(search, request, listOf(second), true)
        assertEquals(2, loaded.searchPage)
        assertEquals(7, loaded.homePage)
        assertEquals(listOf(second), loaded.cards)
        assertEquals(SearchOutcome.Success, loaded.searchOutcome)

        // A server can provide an empty later page. Previous must still work.
        val end = AppStateTransitions.listingLoaded(loaded, 3, emptyList(), false)
        assertTrue(end.showEmptyPageNavigation)
        assertEquals(2, end.listingPageToLoad(-1))

        val homeLoaded = AppStateTransitions.listingLoaded(home.copy(searchPage = 4), 2, listOf(second), true)
        assertEquals(2, homeLoaded.homePage)
        assertEquals(4, homeLoaded.searchPage)
    }
}
