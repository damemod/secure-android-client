package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card

/**
 * Presentation-local aggregation of card metadata into selectable categories.
 * This is a pure UI filter: categories come from already-loaded display data,
 * add no network request, and never affect host authorization. Selecting a
 * category only narrows what is shown; an empty selection shows everything.
 *
 * Categories have two sources, in priority order:
 *  1. `badges` produced by the plugin's declared card selector (site-controlled);
 *  2. when no badges exist at all, the first character of each title, so a
 *     source without badge selectors still gets a usable A–Z / 首字 index.
 * Both are derived locally from text already on screen — no host is contacted.
 */
object CardCategories {
    /** Badge strings are already local, plain text from the native parser. */
    fun collect(cards: List<Card>): List<String> {
        val badges = cards.asSequence()
            .flatMap { it.badges.asSequence() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedBy { it.lowercase() }
            .take(24)
            .toList()
        if (badges.isNotEmpty()) return badges
        // Fallback index: first letter/digit/CJK character of the title.
        return cards.asSequence()
            .mapNotNull { firstCharacter(it.title) }
            .distinct()
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it })
            .take(24)
            .toList()
    }

    fun matches(card: Card, category: String): Boolean {
        if (category.isBlank()) return true
        if (card.badges.any { it.equals(category, ignoreCase = true) }) return true
        // A title-initial category matches only when this card has no badges;
        // otherwise a badge category and a title index could collide.
        return card.badges.isEmpty() && firstCharacter(card.title) == category
    }

    private fun firstCharacter(title: String): String? {
        val c = title.trim().firstOrNull() ?: return null
        return when {
            c.isAsciiLetter() -> c.uppercaseChar().toString()
            c.isDigit() -> "#"
            else -> c.toString()
        }
    }

    private fun Char.isAsciiLetter(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z'
}
