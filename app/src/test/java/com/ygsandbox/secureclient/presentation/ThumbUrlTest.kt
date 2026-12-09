package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.data.resolveThumbUrl
import org.junit.Assert.assertEquals
import org.junit.Test

class ThumbUrlTest {
    private val document = "https://catalog.invalid/section/page?search=query"

    @Test fun usesTheActualDocumentHostAndDirectory() {
        assertEquals("https://catalog.invalid/section/img/16:9.jpg",
            resolveThumbUrl("img/16:9.jpg", document))
        assertEquals("https://catalog.invalid/cover.jpg?size=16:9",
            resolveThumbUrl("/cover.jpg?size=16:9", document))
        assertEquals("https://catalog.invalid/img.jpg", resolveThumbUrl("../img.jpg", document))
    }

    @Test fun queryOnlyReferenceKeepsTheDocumentPathAndReplacesItsQuery() {
        assertEquals("https://catalog.invalid/section/page?cover=1",
            resolveThumbUrl("?cover=1#ignored", "$document#old"))
        assertEquals("https://catalog.invalid/section/a%20b?sig=x%2By",
            resolveThumbUrl("?sig=x%2By", "https://catalog.invalid/section/a%20b?old=1"))
        assertEquals("", resolveThumbUrl("?cover=1", "https://user@catalog.invalid/page"))
    }

    @Test fun upgradesLegacyCdnReferencesWithoutChangingTheHostOrSignedPath() {
        val expected = "https://cdn.invalid/cover%20name.jpg?sig=x%2By"
        assertEquals(expected, resolveThumbUrl("http://cdn.invalid/cover%20name.jpg?sig=x%2By#fragment", document))
        assertEquals(expected, resolveThumbUrl("//cdn.invalid/cover%20name.jpg?sig=x%2By", document))
        assertEquals(expected, resolveThumbUrl(expected, document))
    }

    @Test fun unsupportedSchemesAndCredentialsAreNotImages() {
        for (raw in listOf("javascript:bad", "file:///image.png", "https://a@cdn.invalid/cover", "http://cdn.invalid:80/cover", " ")) {
            assertEquals("", resolveThumbUrl(raw, document))
        }
    }
}
