package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.MediaIdentity
import org.junit.Assert.assertEquals
import org.junit.Test

class ListingItemKeysTest {
    @Test fun retainsEveryOccurrenceWithoutCollidingWithOtherCardIds() {
        val card = Card(id = "video", sourceId = "source")
        val otherSource = card.copy(sourceId = "other")
        val unbound = Card(id = "listing:1:" + MediaIdentity.favoriteKey(card))
        val cards = listOf(card, card.copy(), otherSource, unbound, card)

        val keys = listingItemKeys(cards, cards)

        assertEquals(cards.size, keys.distinct().size)
        assertEquals(MediaIdentity.favoriteKey(card), keys[0])
        assertEquals(MediaIdentity.favoriteKey(otherSource), keys[2])
        assertEquals(MediaIdentity.favoriteKey(unbound), keys[3])
    }

    @Test fun sortingAndFilteringKeepTheKeysOfDistinctRowsSharingAnIdentity() {
        val first = Card(id = "video", sourceId = "source", title = "Zulu")
        val second = first.copy(title = "Alpha")
        val cards = listOf(first, second)
        val keys = listingItemKeys(cards, cards)
        val sorted = filterListing(cards, "", CardDurationFilter.ALL, "", ListingOrder.Title)
        val filtered = filterListing(cards, "", CardDurationFilter.ALL, "Alpha", ListingOrder.Original)

        assertEquals(keys.reversed(), listingItemKeys(cards, sorted))
        assertEquals(listOf(keys[1]), listingItemKeys(cards, filtered))
    }
}
