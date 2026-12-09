package com.ygsandbox.secureclient.domain.model

import org.junit.Assert.*
import org.junit.Test

class MetadataLookupTest {
    private val detail = Detail(tags = listOf("科幻 & page=9"), author = "林见")
    private val site = SiteSpec(endpoints = mapOf(
        "tag" to "https://{domain}/tags?name={query}",
        "search" to "https://{domain}/search?q={query}&page={page}",
    ))

    @Test fun dedicatedRouteWinsAndEncodesValue() {
        val lookup = MetadataLookup(MetadataKind.Tag, detail.tags.single())
        val endpoint = requireNotNull(lookup.resolve(site, detail))
        assertEquals("tag", endpoint)
        assertEquals("https://example.invalid/tags?name=%E7%A7%91%E5%B9%BB+%26+page%3D9",
            site.listingUrl(endpoint, "example.invalid", lookup.value, 1))
    }

    @Test fun searchFallbackUsesPathAndQueryEncodingIndependently() {
        val mixed = SiteSpec(endpoints = mapOf(
            "search" to "https://{domain}/search/{query}?q={query}",
        ))
        assertEquals("https://example.invalid/search/a%2Bb%20c%2F%E9%9B%AA?q=a%2Bb+c%2F%E9%9B%AA",
            mixed.listingUrl("search", "example.invalid", "a+b c/雪", 1))
        for (query in listOf(".", "..")) {
            assertThrows(IllegalArgumentException::class.java) {
                mixed.listingUrl("search", "example.invalid", query, 1)
            }
        }
        assertEquals("https://example.invalid/search?q=..&page=1",
            site.listingUrl("search", "example.invalid", "..", 1))
    }

    @Test fun fallbackPreservesExistingSourcesAndRejectsUnknownValues() {
        assertEquals("search", MetadataLookup(MetadataKind.Author, "林见").resolve(site, detail))
        assertNull(MetadataLookup(MetadataKind.Tag, "林见").resolve(site, detail))
        assertNull(MetadataLookup(MetadataKind.Author, "").resolve(site, detail))
        assertNull(MetadataLookup(MetadataKind.Author, "林见").resolve(SiteSpec(), detail))
    }
}
