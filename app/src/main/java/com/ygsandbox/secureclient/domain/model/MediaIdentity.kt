package com.ygsandbox.secureclient.domain.model

/** Local user data is scoped by source. Unbound old records retain their raw key. */
object MediaIdentity {
    // Favorite v2 always tags the identity, even for unbound IDs.
    fun favoriteKey(card: Card): String = favoriteKey(card.sourceId, card.id)
    fun favoriteKey(sourceId: String, id: String): String =
        if (sourceId.isEmpty()) "u:$id" else "s:${sourceId.length}:$sourceId:$id"

    fun appendHistory(cards: List<Card>, latest: Card): List<Card> =
        (cards.filterNot { it.sourceId == latest.sourceId && it.id == latest.id } + latest).takeLast(50)

    fun key(card: Card): String = key(card.sourceId, card.id)

    fun key(sourceId: String, id: String): String =
        if (sourceId.isBlank()) id else "v1:${sourceId.length}:$sourceId:$id"
}
