package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card

/**
 * Presentation-local aggregation of card badges into selectable categories.
 * This is a pure UI filter: categories come from already-loaded display data,
 * add no network request, and never affect host authorization. Selecting a
 * category only narrows what is shown; an empty selection shows everything.
 */
object CardCategories {
    /** Badge strings are already local, plain text from the native parser. */
    fun collect(cards: List<Card>): List<String> =
        cards.asSequence()
            .flatMap { it.badges.asSequence() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedBy { it.lowercase() }
            .take(24)
            .toList()

    fun matches(card: Card, category: String): Boolean =
        category.isBlank() || card.badges.any { it.equals(category, ignoreCase = true) }
}
