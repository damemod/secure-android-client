package com.ygsandbox.secureclient.presentation
import com.ygsandbox.secureclient.domain.model.Card

import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind
import com.ygsandbox.secureclient.domain.model.Settings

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
    internal fun withPublishedSettings(
        state: AppState, latest: Settings, displayCards: (AppState) -> List<Card>,
    ): AppState {
        val next = state.copy(settings = latest)
        val featureChanged = state.settings.packBindings.filter { it.kind == PluginKind.Feature } !=
            latest.packBindings.filter { it.kind == PluginKind.Feature }
        if (!featureChanged && state.settings.hideWatched == latest.hideWatched) return next
        return next.copy(cards = displayCards(next), selectedCategory = "")
    }

    /** Switching destination drops everything scoped to the previous one:
     * all list filters and any detail overlay. Detail is a layer above a
     * destination, not a destination itself. */
    fun destinationChanged(state: AppState, tab: Tab): AppState = state.copy(
        tab = tab,
        searchOutcome = if (tab == state.tab) state.searchOutcome else SearchOutcome.Pending,
        listingAvailability = if (tab == state.tab) state.listingAvailability else ListingAvailability.NotLoaded,
        thumbnails = if (tab == state.tab) state.thumbnails else emptyMap(),
        listingHadRows = tab == state.tab && state.listingHadRows,
        cards = if (tab == state.tab) state.cards else emptyList(),
        homeCategoryLabels = if (tab == Tab.Home && state.tab == tab) state.homeCategoryLabels else emptyMap(),
        homeAnnouncements = if (tab == Tab.Home && state.tab == tab) state.homeAnnouncements else emptyList(),
        // A different destination never owns an in-flight listing indicator.
        isLoading = state.isLoading && tab == state.tab,
        isRefreshing = state.isRefreshing && tab == state.tab,
        message = null,
        selectedCategory = "",
        selectedStatus = "",
        selectedDuration = CardDurationFilter.ALL,
        detail = null,
        previousDetails = emptyList(),
        pendingPlayer = null,
        detailOriginId = "",
        catalogDetailPage = null,
        catalogPlayback = false,
        episodeLoading = false,
        detailLoading = false,
        detailFailure = null,
        openingCardId = null,
    )

    fun sameSearch(state: AppState, query: String): Boolean =
        state.tab == Tab.Search && state.query == query

    fun searchSubmitted(state: AppState, query: String, page: Int): AppState {
        val sameQuery = sameSearch(state, query)
        val base = if (sameQuery && page == state.searchPage) state else state.copy(
            listingAvailability = ListingAvailability.NotLoaded,
            listingHadRows = false,
            cards = emptyList(),
            selectedCategory = if (sameQuery) state.selectedCategory else "",
            selectedDuration = if (sameQuery) state.selectedDuration else CardDurationFilter.ALL,
            thumbnails = emptyMap(),
        )
        return base.copy(searchOutcome = SearchOutcome.Pending, query = query, searchPage = page, tab = Tab.Search,
            homeCategoryLabels = emptyMap(), homeAnnouncements = emptyList())
    }

    internal fun listingLoaded(
        state: AppState, page: Int, cards: List<Card>, rawHadRows: Boolean, fromCacheOnly: Boolean = false,
        homeCategoryLabels: Map<String, String> = emptyMap(), homeAnnouncements: List<String> = emptyList(),
    ): AppState {
        val loaded = state.copyAtCurrentPage(page).copy(
            cards = cards,
            homeCategoryLabels = if (state.tab == Tab.Home) homeCategoryLabels else emptyMap(),
            homeAnnouncements = if (state.tab == Tab.Home) homeAnnouncements else emptyList(),
            listingAvailability = if (fromCacheOnly) ListingAvailability.CacheOnly else ListingAvailability.ExplicitlyLoaded,
            thumbnails = if (fromCacheOnly) emptyMap() else state.thumbnails,
            listingHadRows = rawHadRows,
            searchOutcome = if (state.tab == Tab.Search) SearchOutcome.Success else state.searchOutcome,
            isLoading = false,
        )
        // Validate against the visible cards and the labels in the same snapshot.
        val available = CardCategories.collect(cards, loaded.categoryNames())
        return if (loaded.selectedCategory in available) loaded else loaded.copy(selectedCategory = "")
    }

    internal fun listingNotLoaded(state: AppState): AppState = state.copy(
        cards = emptyList(),
        homeCategoryLabels = emptyMap(),
        homeAnnouncements = emptyList(),
        thumbnails = emptyMap(),
        listingAvailability = ListingAvailability.NotLoaded,
        listingHadRows = false,
        selectedCategory = "",
        isLoading = false,
        isRefreshing = false,
    )

    /** Opening or clearing Home's search flow never resubmits a previous query. */
    fun searchReset(state: AppState): AppState = destinationChanged(state, Tab.Search).copy(
        query = "",
        searchOutcome = SearchOutcome.Pending,
        searchPage = 1,
        listingAvailability = ListingAvailability.NotLoaded,
        listingHadRows = false,
        cards = emptyList(),
        thumbnails = emptyMap(),
        isLoading = false,
        isRefreshing = false,
    )

    /** Detail opens as an optimistic placeholder while the real document loads. */
    fun detailOpened(state: AppState, placeholder: Detail?, id: String): AppState = state.copy(
        detail = placeholder,
        previousDetails = emptyList(),
        pendingPlayer = null,
        detailOriginId = id,
        catalogDetailPage = null,
        catalogPlayback = false,
        episodeLoading = false,
        detailLoading = true,
        detailFailure = null,
        openingCardId = id,
    )

    fun detailResolved(state: AppState, detail: Detail): AppState = state.copy(
        detail = detail,
        episodeLoading = false,
        detailLoading = false,
        detailFailure = null,
        openingCardId = null,
    )

    fun detailFailed(state: AppState, failure: DetailLoadFailure): AppState = state.copy(
        detailLoading = false,
        detailFailure = failure,
        openingCardId = null,
    )

    /** Closing a detail load returns to the list cleanly. */
    fun detailClosed(state: AppState): AppState = state.copy(
        detail = null,
        previousDetails = emptyList(),
        pendingPlayer = null,
        detailOriginId = "",
        catalogDetailPage = null,
        catalogPlayback = false,
        episodeLoading = false,
        detailLoading = false,
        detailFailure = null,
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
        searchOutcome = SearchOutcome.Pending,
        homePage = 1,
        searchPage = 1,
        listingAvailability = ListingAvailability.NotLoaded,
        listingHadRows = false,
        cards = emptyList(),
        homeCategoryLabels = emptyMap(),
        homeAnnouncements = emptyList(),
        detail = null,
        previousDetails = emptyList(),
        pendingPlayer = null,
        detailOriginId = "",
        catalogDetailPage = null,
        catalogPlayback = false,
        episodeLoading = false,
        detailLoading = false,
        detailFailure = null,
        openingCardId = null,
        thumbnails = emptyMap(),
        selectedCategory = "",
        selectedDuration = CardDurationFilter.ALL,
        // The request owner invalidates the listing generation, so its
        // callback returns early without clearing the spinner. When no successor
        // source takes ownership, nobody else would reset these flags. Clear
        // them here instead of leaving the UI stuck in a loading state.
        isLoading = false,
        isRefreshing = false,
    )

    /** Apply an already committed removal without clearing unrelated source UI. */
    fun sourceRemoved(state: AppState, sourceId: String, plugins: List<InstalledPlugin>, settings: Settings): AppState {
        val base = if (state.activePluginId == sourceId) {
            val next = plugins.firstOrNull { it.enabled && it.manifest.kind == PluginKind.Site }
            sourceCleared(state, next?.manifest?.id.orEmpty())
        } else state
        return base.copy(plugins = plugins, settings = settings)
    }

    /** Turning thumbnails off drops every cached image reference immediately. */
    fun imagesDisabled(state: AppState): AppState = state.copy(thumbnails = emptyMap())
}
