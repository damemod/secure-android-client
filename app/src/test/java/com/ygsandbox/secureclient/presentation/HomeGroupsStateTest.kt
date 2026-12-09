package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card
import org.junit.Assert.*
import org.junit.Test

class HomeGroupsStateTest {
    private val card = Card(id = "video", title = "Video", categoryIds = listOf("weekly"))
    private val labels = mapOf("weekly" to "Weekly picks")
    private val notices = listOf("Schedule changed")

    @Test fun groupedHomePublishesAtomicallyAndDoesNotCarryExtrasAcrossSourcesOrTabs() {
        for (cached in listOf(false, true)) {
            val home = AppStateTransitions.listingLoaded(
                AppState(tab = Tab.Home, selectedCategory = "weekly"), 1, listOf(card), true, cached, labels, notices,
            )
            assertEquals(listOf(card), home.cards)
            assertEquals(labels, home.categoryNames())
            assertEquals(notices, home.homeAnnouncements)
            assertEquals(listOf("weekly"), CardCategories.collect(home.cards, home.categoryNames()))
            assertTrue(CardCategories.matches(card, home.selectedCategory, home.categoryNames()))
            assertEquals(notices, AppStateTransitions.destinationChanged(home, Tab.Home).homeAnnouncements)
            val reset = listOf(
                AppStateTransitions.sourceCleared(home, "new-source"),
                AppStateTransitions.destinationChanged(home, Tab.Search),
                AppStateTransitions.searchSubmitted(home, "query", 1),
                AppStateTransitions.listingNotLoaded(home),
            )
            reset.forEach { state ->
                assertTrue(state.homeAnnouncements.isEmpty())
                assertTrue(state.homeCategoryLabels.isEmpty())
            }
        }
    }

    @Test fun pageUsesItsOwnCategoryLabelsToPreserveOrClearTheSelection() {
        val previous = AppState(tab = Tab.Home, selectedCategory = "Drama", homeCategoryLabels = mapOf("old" to "Drama"))
        val renamed = Card(id = "second", title = "Second", badges = listOf("new"))
        val refreshed = AppStateTransitions.listingLoaded(
            previous, 2, listOf(renamed), true, homeCategoryLabels = mapOf("new" to "Drama"),
        )
        assertEquals("Drama", refreshed.selectedCategory)
        assertEquals(listOf("Drama"), CardCategories.collect(refreshed.cards, refreshed.categoryNames()))

        val removed = AppStateTransitions.listingLoaded(
            previous, 2, listOf(renamed.copy(badges = listOf("old"))), true, homeCategoryLabels = mapOf("old" to "News"),
        )
        assertEquals("", removed.selectedCategory)
        assertEquals(listOf("News"), CardCategories.collect(removed.cards, removed.categoryNames()))
    }

    @Test fun noticesOnlyHomeKeepsVideoPaginationBasedOnVideoRows() {
        val home = AppStateTransitions.listingLoaded(
            AppState(tab = Tab.Home), 1, emptyList(), false, homeAnnouncements = notices,
        )
        assertEquals(notices, home.homeAnnouncements)
        assertFalse(home.listingHadRows)
    }
}
