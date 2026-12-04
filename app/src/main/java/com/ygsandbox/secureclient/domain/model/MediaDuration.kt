package com.ygsandbox.secureclient.domain.model

/** Plain-text metadata supplied by an installed source. */
internal object MediaDuration {
    /** Parse each duration once; keep missing values last in either direction. */
    fun sort(cards: List<Card>, descending: Boolean = false): List<Card> {
        val known = ArrayList<Pair<Card, Long>>(cards.size)
        val unknown = ArrayList<Card>()
        for (card in cards) {
            val seconds = seconds(card.duration)
            if (seconds == null) unknown.add(card) else known.add(card to seconds)
        }
        known.sortWith(if (descending) compareByDescending { it.second } else compareBy { it.second })
        return buildList(cards.size) {
            known.forEach { add(it.first) }
            addAll(unknown)
        }
    }

    fun seconds(value: String): Long? {
        val parts = value.trim().split(':')
        if (parts.size !in 1..3) return null
        val numbers = parts.map { it.toIntOrNull() ?: return null }
        if (numbers.any { it < 0 } || numbers.drop(1).any { it >= 60 }) return null
        return numbers.fold(0L) { total, part -> total * 60 + part }
    }
}
