package com.ygsandbox.secureclient.presentation

import androidx.annotation.StringRes
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.Card

/**
 * Presentation-local, pure transforms over already-loaded cards. Nothing here
 * fetches or authorizes anything — every request still goes through the native
 * core and its confirmed allowlist.
 */
object CardCategories {
    /** Categories come only from the site-declared badge selector. When a
     * source declares no badges the list is empty and the UI hides the chip
     * row. Title-initial schemes were tried and dropped: they describe text
     * formatting, not content. */
    fun collect(cards: List<Card>): List<String> = cards.asSequence()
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

/**
 * Duration is a FILTER, not a category and not an ordering. It narrows the
 * visible list by the parser's own `duration` field. Buckets are surfaced only
 * when the current list actually contains them, so a source whose items are
 * all short never shows an empty "long" chip — that is the adaptive behaviour
 * a fixed category scheme could not give.
 */
object CardDurationFilter {
    const val ALL = "all"
    const val SHORT = "short"    // < 10 min
    const val MEDIUM = "medium"  // 10–30 min
    const val LONG = "long"      // >= 30 min

    data class Option(val id: String, @StringRes val label: Int)

    private val allOptions = listOf(
        Option(ALL, R.string.filter_all),
        Option(SHORT, R.string.filter_short),
        Option(MEDIUM, R.string.filter_medium),
        Option(LONG, R.string.filter_long),
    )

    /** Only buckets present in the current list are returned (plus "all"). */
    fun collect(cards: List<Card>): List<Option> {
        val present = cards.mapNotNull { bucketOf(it) }.toSet()
        return allOptions.filter { it.id == ALL || it.id in present }
    }

    fun matches(card: Card, filter: String): Boolean =
        filter == ALL || bucketOf(card) == filter

    private fun bucketOf(card: Card): String? {
        val seconds = durationSeconds(card.duration) ?: return null
        return when {
            seconds < 10 * 60 -> SHORT
            seconds < 30 * 60 -> MEDIUM
            else -> LONG
        }
    }

    /** Accepts `MM:SS` and `HH:MM:SS`; anything else has no duration. */
    private fun durationSeconds(value: String): Long? {
        val parts = value.trim().split(":").map { it.toIntOrNull() ?: return null }
        if (parts.isEmpty() || parts.any { it < 0 }) return null
        return when (parts.size) {
            1 -> parts[0].toLong()
            2 -> parts[0] * 60L + parts[1]
            3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
            else -> null
        }
    }
}
