package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.isRelatedWorkIdentity
import com.ygsandbox.secureclient.domain.usecase.CardSource

internal fun catalogPlaybackTarget(rendered: AppState, current: AppState, card: Card): DetailLoadTarget? =
    catalogDetailTarget(rendered, current, card)?.takeIf { it.catalogPage?.directPlay == true }

/** Only a still-rendered Home card can invoke the source's named destination. */
internal fun catalogDetailTarget(rendered: AppState, current: AppState, card: Card): DetailLoadTarget? {
    val source = rendered.activePlugin ?: return null
    val page = source.manifest.site?.catalogDetailV1 ?: return null
    if (rendered.tab != Tab.Home || current.tab != Tab.Home || current.detail != null ||
        rendered.sessionEpoch != current.sessionEpoch || rendered.cards !== current.cards ||
        current.activePlugin !== source || source.bindingIdentity() == null ||
        !isRelatedWorkIdentity(card.id) || current.cards.none { it === card } ||
        CardSource.resolve(card, current.plugins) !== source
    ) return null
    return DetailLoadTarget(source, card, page)
}
