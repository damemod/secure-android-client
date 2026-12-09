package com.ygsandbox.secureclient.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RelatedEndpointTest {
    private val site = SiteSpec(endpoints = mapOf("related" to "https://{domain}/related?work={id}"))

    @Test fun relatedUsesOnlyTheCurrentWorkIdentityAndDoesNotPaginate() {
        assertEquals("https://example.invalid/related?work=work_1-A",
            site.listingUrl("related", "example.invalid", "work_1-A", 1))
        for (id in listOf("", "../one", "one&x=2", "{id}", "é", "a".repeat(129))) {
            assertThrows(IllegalArgumentException::class.java) {
                site.listingUrl("related", "example.invalid", id, 1)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            site.listingUrl("related", "example.invalid", "one", 2)
        }
    }

    @Test fun invalidAndCurrentIdsDoNotBecomeRecommendationActions() {
        val rows = listOf(Card(id = "current"), Card(id = "bad/path"),
            Card(id = "other", title = "Other"), Card(id = ""))
        assertEquals(listOf(Card(id = "other", title = "Other")), relatedCards(rows, "current"))
    }
}
