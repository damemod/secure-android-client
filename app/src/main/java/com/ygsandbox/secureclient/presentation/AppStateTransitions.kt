package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Detail

/**
 * Pure, cross-cutting state transitions. These rules used to be spread across
 * ViewModel methods as ad-hoc `copy(...)` calls; every new filter or overlay
 * field then had to be remembered in each place, and forgetting one leaked
 * state across tabs (duration filter surviving a tab switch) or let a detail
 * overlay outlive its navigation (bottom-nav tap changing the tab underneath a
 * still-open detail). Centralising them makes the invariants hold by
 * construction and keeps them independently testable. No network, storage or
 * native capability is touched here — only immutable display state.
 */
object AppStateTransitions {
    /** Switching destination drops everything scoped to the previous one:
     * all list filters and any detail overlay. Detail is a layer above a
     * destination, not a destination itself. */
    fun destinationChanged(state: AppState, tab: Tab): AppState = state.copy(
        tab = tab,
        cards = if (tab == state.tab) state.cards else emptyList(),
        // A different destination never owns an in-flight listing indicator.
        isLoading = state.isLoading && tab == state.tab,
        isRefreshing = state.isRefreshing && tab == state.tab,
        message = null,
        selectedCategory = "",
        selectedStatus = "",
        selectedDuration = CardDurationFilter.ALL,
        detail = null,
        detailOriginId = "",
        detailLoading = false,
        openingCardId = null,
    )

    /** Opening or clearing Home's search flow never resubmits a previous query. */
    fun searchReset(state: AppState): AppState = destinationChanged(state, Tab.Search).copy(
        query = "",
        searchPage = 1,
        cards = emptyList(),
        thumbnails = emptyMap(),
        isLoading = false,
        isRefreshing = false,
    )

    /** Detail opens as an optimistic placeholder while the real document loads. */
    fun detailOpened(state: AppState, placeholder: Detail?, id: String): AppState = state.copy(
        detail = placeholder,
        detailOriginId = id,
        detailLoading = true,
        openingCardId = id,
    )

    fun detailResolved(state: AppState, detail: Detail): AppState = state.copy(
        detail = detail,
        detailLoading = false,
        openingCardId = null,
    )

    /** Closing or failing a detail load returns to the list cleanly. */
    fun detailClosed(state: AppState): AppState = state.copy(
        detail = null,
        detailOriginId = "",
        detailLoading = false,
        openingCardId = null,
    )

    /**
     * Removing or replacing a source invalidates everything derived from it:
     * the loaded cards, any open detail and local thumbnails. User-owned data
     * (favorites, history, collection statuses) is deliberately kept — a
     * removed source must not erase the user's saved items.
     */
    fun sourceCleared(state: AppState, activePluginId: String): AppState = state.copy(
        activePluginId = activePluginId,
        // A query is sent only to the source where it was entered.
        query = "",
        homePage = 1,
        searchPage = 1,
        cards = emptyList(),
        detail = null,
        detailOriginId = "",
        detailLoading = false,
        openingCardId = null,
        thumbnails = emptyMap(),
        selectedCategory = "",
        selectedDuration = CardDurationFilter.ALL,
        // clearCards() invalidates the in-flight listing generation, so its
        // callback returns early without clearing the spinner. When no successor
        // source takes ownership, nobody else would reset these flags. Clear
        // them here instead of leaving the UI stuck in a loading state.
        isLoading = false,
        isRefreshing = false,
    )

    /** Turning thumbnails off drops every cached image reference immediately. */
    fun imagesDisabled(state: AppState): AppState = state.copy(thumbnails = emptyMap())
}
