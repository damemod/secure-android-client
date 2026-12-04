package com.ygsandbox.secureclient.presentation

import androidx.compose.runtime.Immutable
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.Settings

enum class Tab { Home, Search, Favorites, History, Downloads, Plugins, Subscriptions, Settings }

/**
 * A single immutable snapshot of the screen. Every mutation goes through
 * StateFlow via a fresh `copy`, so the fields never change in place. Marking
 * it immutable lets Compose skip recomposing screens whose snapshot instance
 * did not change; without it, the List/Map/Set fields are treated as unstable
 * and any state update (even a toast message) recomposes the whole tree.
 */
@Immutable
data class AppState(
    val tab: Tab = Tab.Home,
    val plugins: List<InstalledPlugin> = emptyList(),
    val activePluginId: String = "",
    val settings: Settings = Settings(),
    val cards: List<Card> = emptyList(),
    val favorites: List<Card> = emptyList(),
    val history: List<Card> = emptyList(),
    val downloads: List<DownloadRecord> = emptyList(),
    val detail: Detail? = null,
    /** Source card identifier used for local playback progress; not a URL. */
    val detailOriginId: String = "",
    /** The detail shown is a placeholder built from the tapped card while the
     * real document loads; drives an inline progress cue instead of a dead tap. */
    val detailLoading: Boolean = false,
    val query: String = "",
    /** Recent local queries, most-recent-first. Stored by SearchHistoryStore in
     * app-private prefs; used only to prefill the search box. */
    val searchHistory: List<String> = emptyList(),
    /** Home and Search keep independent pages: returning to a tab restores its
     * own position instead of leaking one tab's page into the other's fetch. */
    val homePage: Int = 1,
    val searchPage: Int = 1,
    val isLoading: Boolean = false,
    /** Only pull-to-refresh drives this, so detail/navigation loads do not
     * trigger the refresh indicator or blank local-only tabs. */
    val isRefreshing: Boolean = false,
    val message: UserMessage? = null,
    val pluginImportText: String = "",
    val pendingDomain: String = "",
    /** Manifest id awaiting re-import overwrite confirmation (checksum changed). */
    val pendingReimport: InstalledPlugin? = null,
    /** card id -> app-private thumbnail relative path, populated only when enabled. */
    val thumbnails: Map<String, String> = emptyMap(),
    val watchedIds: Set<String> = emptySet(),
    val favoriteIds: Set<String> = emptySet(),
    /** Empty means no category filter; selecting one narrows the visible list. */
    val selectedCategory: String = "",
    /** Empty means no duration filter; adaptive buckets come from the list. */
    val selectedDuration: String = CardDurationFilter.ALL,
    /** Per-item collection status (watching / planned / ...), local-only. */
    val favoriteStatuses: Map<String, String> = emptyMap(),
    /** Empty means all statuses; filtering narrows the saved list only. */
    val selectedStatus: String = "",
    /** One-time welcome flow; persisted so it appears only on first launch. */
    val showOnboarding: Boolean = false,
    /** Card-grid density ("compact"/"cozy"/"roomy"), a pure UI preference. */
    val layoutDensity: String = "cozy",
    /** Offline document cache, shared by direct and relay fetches. */
    val documentCacheEnabled: Boolean = true,
    /** User trust choice: relay pages may be hit after switching to Direct.
     * Default false keeps transports isolated. */
    val relayCacheShared: Boolean = false,
    /** Id of a card whose detail is being fetched; drives an inline opening cue. */
    val openingCardId: String? = null,
) {
    val activePlugin: InstalledPlugin?
        get() = plugins.firstOrNull { it.manifest.id == activePluginId && it.enabled }

    /** Page shown by the pager for the currently visible list. */
    val page: Int
        get() = if (tab == Tab.Search) searchPage else homePage

    /** Set the active list's page without touching the other tab's page. */
    fun copyAtCurrentPage(next: Int): AppState =
        if (tab == Tab.Search) copy(searchPage = next) else copy(homePage = next)
}

sealed interface Effect {
    data class Toast(val text: UserMessage) : Effect
    data class OpenPlayer(
        val url: String,
        val title: String,
        val allowed: List<String>,
        val playbackIdentity: String,
        val sourceId: String,
        val related: List<Card>,
        val canSearch: Boolean,
    ) : Effect
    /** Local app-private file playback: no network allowlist is involved. */
    data class OpenLocalPlayer(val path: String, val title: String) : Effect
    /** Ask the host Activity to open the system file picker for a manifest. */
    data object PickPluginFile : Effect
}
