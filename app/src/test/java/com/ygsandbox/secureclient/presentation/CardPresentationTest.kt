package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card
import org.junit.Assert.assertEquals
import org.junit.Test

class CardPresentationTest {
    private val items = listOf(
        Card(id = "unknown", title = "River path", badges = listOf("Nature")),
        Card(id = "longer", title = "River currents", duration = "10:00", badges = listOf("Nature")),
        Card(id = "other", title = "City river", duration = "2:00", badges = listOf("Architecture")),
        Card(id = "shorter", title = "River rocks", duration = "9:40", badges = listOf("Nature")),
    )

    @Test
    fun combinesTitleAndCategoryAndOrdersDurationNumerically() {
        val result = filterListing(items, "Nature", CardDurationFilter.ALL, " RIVER ", ListingOrder.Shortest)
        assertEquals(listOf("shorter", "longer", "unknown"), result.map { it.id })
    }

    @Test
    fun unknownDurationIsASeparateFilter() {
        val result = filterListing(items, "", CardDurationFilter.UNKNOWN, "", ListingOrder.Original)
        assertEquals(listOf("unknown"), result.map { it.id })
    }
}
