package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.Settings
import java.text.Normalizer
import java.util.Locale

/** Local presentation policy. Never include these rules in fetch options. */
internal class BlockedContent(
    terms: List<String>,
    blockedTags: List<String> = emptyList(),
    blockedAuthors: List<String> = emptyList(),
) {
    private val tags = blockedTags.map(::metadataKey).filter(String::isNotEmpty).toSet()
    private val authors = blockedAuthors.map(::metadataKey).filter(String::isNotEmpty).toSet()
    constructor(settings: Settings) : this(settings.blockedTerms, settings.blockedTags, settings.blockedAuthors)
    private val needles = terms.asSequence()
        .map(::keyword)
        .filter(String::isNotEmpty)
        .distinct()
        .take(MAX_TERMS)
        .toList()

    fun matches(title: String, tags: List<String> = emptyList(), author: String = ""): Boolean =
        matchesText(title) || tags.any(::matchesText) ||
            tags.any { metadataKey(it) in this.tags } ||
            (author.isNotBlank() && metadataKey(author) in authors)

    fun visible(cards: List<Card>): List<Card> =
        if (needles.isEmpty() && tags.isEmpty() && authors.isEmpty()) cards
        else cards.filterNot { matches(it.title, it.badges, it.author) }

    private fun matchesText(value: String): Boolean {
        val text = normalize(value)
        return needles.any { text.contains(it) }
    }

    companion object {
        const val MAX_TERMS = 32
        const val MAX_INPUT_LENGTH = 128

        fun keyword(value: String): String =
            normalize(value.take(MAX_INPUT_LENGTH)).let { normalized ->
                val count = normalized.codePointCount(0, normalized.length).coerceAtMost(64)
                normalized.substring(0, normalized.offsetByCodePoints(0, count))
            }

        fun metadataKey(value: String): String = normalize(value.take(1024))

        fun addMetadata(values: List<String>, raw: String): List<String> {
            if (raw.length > 1024) return values
            val value = metadataKey(raw)
            if (value.isBlank() || values.size >= MAX_TERMS ||
                values.any { metadataKey(it) == value }
            ) return values
            return values + value
        }

        fun add(terms: List<String>, raw: String): List<String> {
            val term = keyword(raw)
            if (term.isEmpty() || terms.size >= MAX_TERMS || terms.any { keyword(it) == term }) return terms
            return terms + term
        }

        private fun normalize(value: String): String =
            Normalizer.normalize(value, Normalizer.Form.NFKC)
                .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
                .trim().lowercase(Locale.ROOT)
    }
}
