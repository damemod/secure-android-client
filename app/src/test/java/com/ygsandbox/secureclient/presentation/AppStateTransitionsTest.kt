package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginManifest
import com.ygsandbox.secureclient.domain.model.SiteSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class AppStateTransitionsTest {
    @Test
    fun cacheMissOffersInitialLoadButLoadedEmptyDoesNot() {
        val source = InstalledPlugin(
            PluginManifest(id = "source", site = SiteSpec(endpoints = mapOf("home" to "https://example.invalid/"))),
            "hash", enabled = true, domainConfirmed = true,
        )
        val current = AppState(activePluginId = "source", plugins = listOf(source), homePage = 3)
        val miss = AppStateTransitions.listingNotLoaded(current)
        assertTrue(miss.canLoadHomeContent)
        assertFalse(miss.copy(isLoading = true).canLoadHomeContent)
        assertEquals(3, miss.homePage)

        val cachedEmpty = AppStateTransitions.listingLoaded(miss, 3, emptyList(), false, fromCacheOnly = true)
        assertFalse(cachedEmpty.canLoadHomeContent)
        assertEquals(ListingAvailability.CacheOnly, cachedEmpty.listingAvailability)
        assertTrue(cachedEmpty.showEmptyPageNavigation)
        assertFalse(cachedEmpty.canFetchListingThumbnails)
    }

    @Test
    fun onlyExplicitCurrentListingCanStartThumbnails() {
        val cards = listOf(Card(id = "item"))
        val localPath = mapOf("item" to "thumbs/item.jpg")
        val explicit = AppStateTransitions.listingLoaded(AppState(), 1, cards, true).copy(thumbnails = localPath)
        assertTrue(explicit.canFetchListingThumbnails)

        val cached = AppStateTransitions.listingLoaded(explicit, 1, cards, true, fromCacheOnly = true)
        assertEquals(cards, cached.cards)
        assertTrue(cached.thumbnails.isEmpty())
        assertFalse(cached.canFetchListingThumbnails)
        assertFalse(AppStateTransitions.destinationChanged(explicit, Tab.Favorites).canFetchListingThumbnails)
        assertFalse(AppStateTransitions.sourceCleared(explicit, "replacement").canFetchListingThumbnails)

        val search = AppStateTransitions.searchSubmitted(explicit, "query", 1)
        assertFalse(search.canFetchListingThumbnails)
        assertTrue(AppStateTransitions.listingLoaded(search, 1, cards, true).canFetchListingThumbnails)
    }

    @Test
    fun filteredFirstPageKeepsNavigationOnlyForTheCurrentListing() {
        val filtered = AppState(tab = Tab.Search, query = "cat", listingHadRows = true)
        assertTrue(filtered.showEmptyPageNavigation)
        assertTrue(AppStateTransitions.searchSubmitted(filtered, "cat", 1).showEmptyPageNavigation)
        assertFalse(AppStateTransitions.searchSubmitted(filtered, "dog", 1).showEmptyPageNavigation)
        assertFalse(AppStateTransitions.searchReset(filtered).showEmptyPageNavigation)
        assertFalse(AppStateTransitions.destinationChanged(filtered, Tab.Home).showEmptyPageNavigation)
        assertFalse(AppStateTransitions.sourceCleared(filtered, "replacement").showEmptyPageNavigation)

        val secondPage = filtered.copyAtCurrentPage(2)
        assertFalse(secondPage.listingHadRows)
        assertTrue(secondPage.showEmptyPageNavigation)
        assertFalse(secondPage.copyAtCurrentPage(1).showEmptyPageNavigation)
    }

    @Test
    fun newQueryClearsOldCardsButSameQueryRefreshKeepsThem() {
        val shown = listOf(Card(id = "cat"))
        val initial = AppState(tab = Tab.Search, query = "cat", cards = shown, selectedCategory = "pets", selectedDuration = CardDurationFilter.LONG)
        val refresh = AppStateTransitions.searchSubmitted(initial, "cat", 1)
        assertEquals(shown, refresh.cards)
        assertEquals("pets", refresh.selectedCategory)
        assertEquals(CardDurationFilter.LONG, refresh.selectedDuration)
        val secondPage = AppStateTransitions.searchSubmitted(initial, "cat", 2)
        assertEquals(2, secondPage.searchPage)
        assertTrue(secondPage.cards.isEmpty())
        assertEquals(CardDurationFilter.LONG, secondPage.selectedDuration)
        val next = AppStateTransitions.searchSubmitted(initial, "dog", 1)
        assertEquals(CardDurationFilter.ALL, next.selectedDuration)
        assertEquals("dog", next.query)
        assertTrue(next.cards.isEmpty())
        assertEquals("", next.selectedCategory)
        assertTrue(AppStateTransitions.searchSubmitted(initial.copy(tab = Tab.Home), "cat", 1).cards.isEmpty())
    }

    @Test
    fun changingDestinationsDoesNotReuseAnotherQueryOrItsProgress() {
        val card = Card(id = "home-only")
        val current = AppState(cards = listOf(card), favorites = listOf(card), isLoading = true, isRefreshing = true)
        val search = AppStateTransitions.destinationChanged(current, Tab.Search)
        assertTrue(search.cards.isEmpty())
        assertFalse(search.isLoading)
        assertFalse(search.isRefreshing)
        assertEquals(listOf(card), search.favorites)
        assertEquals(listOf(card), AppStateTransitions.destinationChanged(current, Tab.Home).cards)
    }
    @Test
    fun detailOriginSurvivesResolutionButIsClearedOnNavigation() {
        val opened = AppStateTransitions.detailOpened(AppState(), null, "card-original")
        val resolved = AppStateTransitions.detailResolved(opened, com.ygsandbox.secureclient.domain.model.Detail(id = "parsed-media"))
        assertEquals("card-original", resolved.detailOriginId)
        assertEquals("", AppStateTransitions.detailClosed(resolved).detailOriginId)
        assertEquals("", AppStateTransitions.sourceCleared(resolved, "other").detailOriginId)
        assertEquals("", AppStateTransitions.destinationChanged(resolved, Tab.History).detailOriginId)
    }

    @Test
    fun detailFailureRetainsOriginAndTitleUntilRetryOrNavigation() {
        val source = InstalledPlugin(
            manifest = PluginManifest(id = "source"), checksum = "hash", enabled = true, domainConfirmed = true,
        )
        val card = Card(id = "video-1", title = "Selected item")
        val placeholder = Detail(id = card.id, title = card.title)
        val target = DetailLoadTarget(source, card)
        val opened = AppStateTransitions.detailOpened(AppState(), placeholder, card.id)
        val error = DetailLoadFailure(UserMessage.Res(R.string.msg_detail_failed), target)
        val failed = AppStateTransitions.detailFailed(opened, error)

        assertSame(placeholder, failed.detail)
        assertSame(target, failed.detailFailure?.retryTarget)
        assertEquals(card.id, failed.detailOriginId)
        assertFalse(failed.detailLoading)
        assertNull(failed.openingCardId)

        val loadingAgain = AppStateTransitions.detailOpened(failed, placeholder, card.id)
        assertTrue(loadingAgain.detailLoading)
        assertNull(loadingAgain.detailFailure)
        assertNull(AppStateTransitions.detailResolved(failed, Detail(title = "Loaded")).detailFailure)
        assertNull(AppStateTransitions.destinationChanged(failed, Tab.Search).detailFailure)
        assertNull(AppStateTransitions.detailClosed(failed).detailFailure)
        assertNull(AppStateTransitions.sourceCleared(failed, "replacement").detailFailure)
    }

    @Test
    fun sourceChangeClearsActiveQueryButPreservesLocalHistory() {
        val original = AppState(
            activePluginId = "previous", query = "private query",
            searchHistory = listOf("private query"), homePage = 3, searchPage = 4,
        )
        val updated = AppStateTransitions.sourceCleared(original, "new")
        assertEquals("new", updated.activePluginId)
        assertEquals("", updated.query)
        assertEquals(1, updated.homePage)
        assertEquals(1, updated.searchPage)
        assertEquals(original.searchHistory, updated.searchHistory)
    }

    @Test
    fun removalKeepsUnrelatedSourceAndUsesFallbackForActiveSource() {
        val first = com.ygsandbox.secureclient.domain.model.InstalledPlugin(
            manifest = com.ygsandbox.secureclient.domain.model.PluginManifest(id = "first"), enabled = true,
        )
        val second = first.copy(manifest = first.manifest.copy(id = "second"))
        val detail = com.ygsandbox.secureclient.domain.model.Detail(id = "one")
        val state = AppState(activePluginId = "first", plugins = listOf(first, second),
            cards = listOf(Card(id = "one")), detail = detail, query = "query")
        val unchanged = AppStateTransitions.sourceRemoved(state, "second", listOf(first), state.settings)
        assertEquals("first", unchanged.activePluginId)
        assertEquals(state.cards, unchanged.cards)
        assertEquals(detail, unchanged.detail)
        assertEquals("query", unchanged.query)
        val switched = AppStateTransitions.sourceRemoved(state, "first", listOf(second), state.settings)
        assertEquals("second", switched.activePluginId)
        assertTrue(switched.cards.isEmpty())
        assertEquals(null, switched.detail)
        assertEquals("", switched.query)
    }

    @Test
    fun homeSearchOpensEmptyAndKeepsHomePageAndLocalHistory() {
        val previous = AppState(
            tab = Tab.Home,
            homePage = 3,
            searchPage = 6,
            query = "previous search",
            searchHistory = listOf("previous search"),
            cards = listOf(Card(id = "home")),
            isLoading = true,
        )
        val search = AppStateTransitions.searchReset(previous)
        assertEquals(Tab.Search, search.tab)
        assertEquals("", search.query)
        assertEquals(1, search.searchPage)
        assertEquals(3, search.homePage)
        assertEquals(previous.searchHistory, search.searchHistory)
        assertTrue(search.cards.isEmpty())
        assertFalse(search.isLoading)

        val cleared = AppStateTransitions.searchReset(search.copy(query = "current", isRefreshing = true))
        assertEquals("", cleared.query)
        assertFalse(cleared.isRefreshing)
        assertEquals(search.homePage, cleared.homePage)
    }
}
