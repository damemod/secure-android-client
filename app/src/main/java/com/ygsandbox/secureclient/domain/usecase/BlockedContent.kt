package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Card
import java.text.Normalizer
import java.util.Locale

/** Local presentation policy. Never include these rules in fetch options. */
internal class BlockedContent(terms: List<String>) {
    private val needles = terms.asSequence()
        .map(::keyword)
        .filter(String::isNotEmpty)
        .distinct()
        .take(MAX_TERMS)
        .toList()

    fun matches(title: String, tags: List<String> = emptyList()): Boolean {
        if (needles.isEmpty()) return false
        return matchesText(title) || tags.any(::matchesText)
    }

    fun visible(cards: List<Card>): List<Card> =
        if (needles.isEmpty()) cards else cards.filterNot { matches(it.title, it.badges) }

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
