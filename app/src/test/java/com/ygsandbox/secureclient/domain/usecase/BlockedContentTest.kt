package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Card
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockedContentTest {
    @Test
    fun matchesLiteralTermsOnTitlesAndTagsWithoutDeletingSourceCards() {
        val cards = listOf(
            Card(id = "title", title = "ＳＰＯＩＬＥＲ release"),
            Card(id = "tag", title = "Episode", badges = listOf("Behind the Scenes")),
            Card(id = "kept", title = "Unrelated"),
        )
        val terms = listOf(" spoiler ", "SCENES")
        assertEquals(listOf("kept"), BlockedContent(terms).visible(cards).map { it.id })
        assertEquals(cards, BlockedContent(emptyList()).visible(cards))
        assertFalse(BlockedContent(listOf("a.*")).matches("abc"))
        assertTrue(BlockedContent(listOf("a.*")).matches("a.*"))
    }

    @Test
    fun addRejectsBlankAndNormalizedDuplicatesAndEnforcesCap() {
        val terms = BlockedContent.add(emptyList(), "Ｏｃｅａｎ")
        assertEquals(listOf("ocean"), terms)
        assertEquals(terms, BlockedContent.add(terms, "Ocean"))
        assertEquals(terms, BlockedContent.add(terms, "    "))
        val full = (1..BlockedContent.MAX_TERMS).map { "term-$it" }
        assertEquals(full, BlockedContent.add(full, "extra"))
    }
}
