package com.ygsandbox.secureclient.presentation

import androidx.annotation.StringRes
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.MediaDuration

/**
 * Presentation-local, pure transforms over already-loaded cards. Nothing here
 * fetches or authorizes anything — every request still goes through the native
 * core and its confirmed allowlist.
 */
object CardCategories {
    // A declared category recipe owns this field, even for an empty result.
    // Legacy sources keep their badge-based filters. Filter keys stay as the
    // source emitted them even when a pack binding renames the visible label.
    private fun filterKeys(card: Card): List<String> =
        card.categoryIds ?: card.badges.map { it.trim() }

    fun collect(cards: List<Card>, names: Map<String,String> = emptyMap()): List<String> = cards.asSequence()
        .flatMap { filterKeys(it).asSequence() }
        .filter { it.isNotEmpty() }.distinct().sortedBy { it.lowercase() }.take(24).toList()

    fun matches(card: Card, category: String, names: Map<String,String> = emptyMap()): Boolean =
        category.isBlank() || filterKeys(card).any { it.equals(category, ignoreCase = card.categoryIds == null) }

    /** Category text shown on a card; only this rendering path applies pack bindings. */
    fun displayLabel(key: String, names: Map<String, String> = emptyMap(), fallback: String = key.trim()): String =
        names.entries.lastOrNull { it.key.equals(key.trim(), ignoreCase = true) }?.value ?: fallback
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
    const val UNKNOWN = "unknown"
    const val LONG = "long"      // >= 30 min

    data class Option(val id: String, @StringRes val label: Int)

    private val allOptions = listOf(
        Option(ALL, R.string.filter_all),
        Option(SHORT, R.string.filter_short),
        Option(MEDIUM, R.string.filter_medium),
        Option(LONG, R.string.filter_long),
        Option(UNKNOWN, R.string.filter_unknown_duration),
    )

    /** Only buckets present in the current list are returned (plus "all"). */
    fun collect(cards: List<Card>): List<Option> {
        val present = cards.mapTo(mutableSetOf()) { bucketOf(it) }
        return allOptions.filter { it.id == ALL || it.id in present }
    }

    fun matches(card: Card, filter: String): Boolean =
        filter == ALL || bucketOf(card) == filter

    private fun bucketOf(card: Card): String {
        val seconds = MediaDuration.seconds(card.duration) ?: return UNKNOWN
        return when {
            seconds < 10 * 60 -> SHORT
            seconds < 30 * 60 -> MEDIUM
            else -> LONG
        }
    }

}

internal enum class ListingOrder(@StringRes val label: Int) {
    Original(R.string.filter_order_original),
    Title(R.string.filter_order_title),
    Shortest(R.string.filter_order_shortest),
}

internal fun filterListing(
    cards: List<Card>,
    category: String,
    duration: String,
    title: String,
    order: ListingOrder,
    names: Map<String,String> = emptyMap(),
): List<Card> {
    val term = title.trim()
    val filtered = if (category.isBlank() && duration == CardDurationFilter.ALL && term.isEmpty()) cards
    else cards.filter { card ->
        CardCategories.matches(card, category,names) && CardDurationFilter.matches(card, duration) &&
            (term.isEmpty() || card.title.contains(term, ignoreCase = true))
    }
    return when (order) {
        ListingOrder.Original -> filtered
        ListingOrder.Title -> filtered.sortedWith(compareBy<Card, String>(String.CASE_INSENSITIVE_ORDER) { it.title })
        ListingOrder.Shortest -> MediaDuration.sort(filtered)
    }
}
