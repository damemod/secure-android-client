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
    fun exactMetadataRulesDoNotBlockSimilarNamesAndAreReversible() {
        val cards = listOf(
            Card(id = "tag", badges = listOf("SCIENCE")),
            Card(id = "author", author = "Ａｌｉｃｅ"),
            Card(id = "kept", title = "Science", badges = listOf("Science fiction"), author = "Alice Jr"),
            Card(id = "missing"),
        )
        val rules = BlockedContent(emptyList(), listOf("science"), listOf("alice"))
        assertEquals(listOf("kept", "missing"), rules.visible(cards).map { it.id })
        assertTrue(rules.matches("Title", listOf("science")))
        assertTrue(rules.matches("Title", author = "ALICE"))
        assertEquals(cards, BlockedContent(emptyList()).visible(cards))
        val prefix = "a".repeat(64)
        val longRule = BlockedContent.addMetadata(emptyList(), prefix + "first")
        val precise = BlockedContent(emptyList(), longRule)
        assertTrue(precise.matches("", listOf(prefix + "first")))
        assertFalse(precise.matches("", listOf(prefix + "second")))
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
