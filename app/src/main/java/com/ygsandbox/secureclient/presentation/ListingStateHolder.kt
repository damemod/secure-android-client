package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.MediaIdentity

/**
 * In-memory authority for display snapshots, kept out of the ViewModel so the
 * state transitions can be reasoned about (and tested) without Android
 * lifecycle or coroutine machinery. The native core remains the authority for
 * the watched/favorite id sets; this holder only caches display payloads and
 * generation counters used to discard stale async results.
 */
class ListingStateHolder {
    private val cardCache = object : LinkedHashMap<String, Card>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Card>?): Boolean =
            size > CACHE_LIMIT
    }

    private var watched: Set<String> = emptySet()
    private var favorites: Set<String> = emptySet()
    private var allCards: List<Card> = emptyList()
    private var loadGeneration = 0
    private var thumbGeneration = 0

    fun seed(
        watched: Set<String>,
        favorites: Set<String>,
        cards: List<Card>,
    ) {
        this.watched = watched
        this.favorites = favorites
        cards.forEach { cardCache[MediaIdentity.key(it)] = it }
    }

    fun card(id: String): Card? = cardCache[id]

    fun rememberCard(card: Card) { cardCache[MediaIdentity.key(card)] = card }

    fun rememberCards(cards: List<Card>) {
        cards.forEach { cardCache[MediaIdentity.key(it)] = it }
        allCards = cards
    }

    fun allCards(): List<Card> = allCards

    fun watched(): Set<String> = watched

    fun favorites(): Set<String> = favorites

    /** Returns the new favorite id set and the updated display list. */
    fun toggleFavorite(id: String, currentFavorites: List<Card>): FavoriteUpdate {
        val isNowFavorite = id !in favorites
        favorites = if (isNowFavorite) favorites + id else favorites - id
        val updated = cardCache[id]?.let { card ->
            if (isNowFavorite) currentFavorites.filterNot { MediaIdentity.key(it) == id } + card
            else currentFavorites.filterNot { MediaIdentity.key(it) == id }
        } ?: currentFavorites.filterNot { MediaIdentity.key(it) == id }
        return FavoriteUpdate(favorites, updated, isNowFavorite)
    }

    /** Returns the new watched id set. */
    fun setWatched(id: String, isWatched: Boolean): Set<String> {
        watched = if (isWatched) watched + id else watched - id
        return watched
    }

    fun nextLoadGeneration(): Int = ++loadGeneration

    fun isCurrentLoad(generation: Int): Boolean = generation == loadGeneration

    fun nextThumbGeneration(): Int = ++thumbGeneration

    fun isCurrentThumb(generation: Int): Boolean = generation == thumbGeneration

    /** Drop the source-derived card payload when the active source is removed
     * or replaced, and advance both generations so any in-flight load or
     * thumbnail write cannot resurrect its data. The watched/favorite id sets
     * are user-owned (native-backed) and are deliberately retained — clearing
     * them would make the next toggle disagree with the persisted state. */
    fun clearCards() {
        cardCache.clear()
        allCards = emptyList()
        loadGeneration++
        thumbGeneration++
    }

    data class FavoriteUpdate(
        val ids: Set<String>,
        val cards: List<Card>,
        val isNowFavorite: Boolean,
    )

    private companion object {
        const val CACHE_LIMIT = 500
    }
}
