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
}
