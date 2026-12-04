package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStateTransitionsTest {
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
