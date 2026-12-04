package com.ygsandbox.secureclient.domain.model

/** Local user data is scoped by source. Unbound old records retain their raw key. */
object MediaIdentity {
    fun key(card: Card): String = key(card.sourceId, card.id)

    fun key(sourceId: String, id: String): String =
        if (sourceId.isBlank()) id else "v1:${sourceId.length}:$sourceId:$id"
}
