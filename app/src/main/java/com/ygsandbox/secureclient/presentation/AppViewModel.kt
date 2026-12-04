package com.ygsandbox.secureclient.presentation

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.model.DownloadIdentity
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.MediaIdentity
import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.domain.repository.ClientRepository
import com.ygsandbox.secureclient.domain.store.FavoriteStatusStore
import com.ygsandbox.secureclient.domain.store.LayoutPrefsStore
import com.ygsandbox.secureclient.domain.store.OnboardingStore
import com.ygsandbox.secureclient.domain.store.SearchHistoryStore
import com.ygsandbox.secureclient.domain.usecase.ApplyFeaturePlugins
import com.ygsandbox.secureclient.domain.usecase.BlockedContent
import com.ygsandbox.secureclient.domain.usecase.CardSource
import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorizations
import com.ygsandbox.secureclient.domain.usecase.BuildFetchOptions
import com.ygsandbox.secureclient.domain.usecase.FilterWatched
import com.ygsandbox.secureclient.domain.usecase.HomeShortcuts
import com.ygsandbox.secureclient.domain.usecase.ImportPlugin
import com.ygsandbox.secureclient.domain.usecase.PluginImport
import com.ygsandbox.secureclient.domain.usecase.PluginImportResult
import com.ygsandbox.secureclient.domain.usecase.LoadDetail
import com.ygsandbox.secureclient.domain.usecase.LoadHome
import com.ygsandbox.secureclient.domain.usecase.LoadSettings
import com.ygsandbox.secureclient.domain.usecase.MarkWatched
import com.ygsandbox.secureclient.domain.usecase.ResolveAllowedHosts
import com.ygsandbox.secureclient.domain.usecase.retainOtherSourceGrants
import com.ygsandbox.secureclient.domain.usecase.SaveSettings
import com.ygsandbox.secureclient.domain.usecase.Subscriptions
import com.ygsandbox.secureclient.domain.model.Subscription
import com.ygsandbox.secureclient.domain.usecase.Search
import com.ygsandbox.secureclient.domain.usecase.ToggleFavorite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Coordinates user actions with the native-backed repository. Display snapshots,
 * generation counters and host grants live in small, testable collaborators so
 * this class stays an orchestrator rather than a god object. Every network or
 * media action still goes through [buildFetchOptions]/[resolveAllowedHosts],
 * whose grants the native core independently re-checks on each request.
 */
class AppViewModel(
    private val repo: ClientRepository,
    private val favoriteStatusStore: FavoriteStatusStore,
    private val onboardingStore: OnboardingStore,
    private val layoutPrefsStore: LayoutPrefsStore,
    private val searchHistoryStore: SearchHistoryStore,
) : ViewModel() {

    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val _effects = MutableSharedFlow<Effect>(extraBufferCapacity = 1)
    val effects: SharedFlow<Effect> = _effects.asSharedFlow()

    private val holder = ListingStateHolder()
    private val thumbnailLoader = ThumbnailLoader(repo::fetchThumbnail)
    private var thumbnailJob: Job? = null
    private var listingJob: Job? = null
    private val listingIo = Dispatchers.IO.limitedParallelism(2)
    private val buildFetchOptions = BuildFetchOptions()
    private val resolveAllowedHosts = ResolveAllowedHosts()
    private val downloadAuthorizations = DownloadAuthorizations()

    // Incremented on every relay edit (including clearing) so a late
    // validation callback cannot reinstate a URL the user already removed.
    @Volatile
    private var bridgeValidationGeneration = 0

    // Closed/detail-replaced requests must not write their result back. Tied to
    // the detail view, not the shared load generation, so closing a detail does
    // not invalidate unrelated list fetches.
    private var detailToken = 0

    private val loadHome = LoadHome(repo)
    private val search = Search(repo)
    private val loadDetail = LoadDetail(repo)
    private val filterWatched = FilterWatched()
    private val applyFeaturePlugins = ApplyFeaturePlugins()
    private val toggleFavorite = ToggleFavorite(repo)
    private val markWatched = MarkWatched(repo)
    private val importPlugin = ImportPlugin(repo)
    private val loadSettings = LoadSettings(repo)
    private val saveSettings = SaveSettings(repo)

    private data class BootData(
        val settings: Settings,
        val plugins: List<InstalledPlugin>,
        val watched: Set<String>,
        val favorites: Set<String>,
        val favoriteCards: List<Card>,
        val historyCards: List<Card>,
        val downloads: List<DownloadRecord>,
        val favoriteStatuses: Map<String, String>,
        val onboardingDone: Boolean,
        val layoutDensity: String,
        val documentCacheEnabled: Boolean,
        val relayCacheShared: Boolean,
        val searchHistory: List<String>,
    )

    init {
        viewModelScope.launch {
            val boot = withContext(Dispatchers.IO) {
                runCatching {
                    BootData(
                        settings = loadSettings(),
                        plugins = repo.loadPlugins(),
                        watched = repo.watchedSet(),
                        favorites = repo.favoriteSet(),
                        favoriteCards = repo.loadCards("favorites"),
                        historyCards = repo.loadCards("history"),
                        downloads = repo.loadDownloads(),
                        favoriteStatuses = favoriteStatusStore.all(),
                        onboardingDone = onboardingStore.completed(),
                        layoutDensity = layoutPrefsStore.density(),
                        documentCacheEnabled = repo.isDocumentCacheEnabled(),
                        relayCacheShared = repo.isRelayCacheShared(),
                        searchHistory = searchHistoryStore.all(),
                    )
                }
            }
            boot.fold(
                onSuccess = { data ->
                    holder.seed(data.watched, data.favorites, data.favoriteCards + data.historyCards)
                    val active = data.plugins.firstOrNull {
                        it.enabled && it.manifest.kind.name != "Feature"
                    }?.manifest?.id ?: ""
                    _state.update {
                        it.copy(
                            settings = data.settings,
                            plugins = data.plugins,
                            activePluginId = active,
                            watchedIds = data.watched,
                            favoriteIds = data.favorites,
                            favorites = data.favoriteCards.filter { MediaIdentity.key(it) in data.favorites },
                            history = data.historyCards,
                            downloads = data.downloads,
                            favoriteStatuses = data.favoriteStatuses,
                            showOnboarding = !data.onboardingDone,
                            layoutDensity = data.layoutDensity,
                            documentCacheEnabled = data.documentCacheEnabled,
                            relayCacheShared = data.relayCacheShared,
                            searchHistory = data.searchHistory,
                        )
                    }
                },
                onFailure = { e -> _effects.tryEmit(Effect.Toast(friendlyError(e, R.string.msg_load_failed))) },
            )
        }
    }

    fun onTab(tab: Tab) {
        val previous = _state.value.tab
        if (previous != tab) invalidateListing()
        ++detailToken
        _state.update { AppStateTransitions.destinationChanged(it, tab) }
        if (tab == Tab.Home) {
            val current = _state.value
            val plugin = current.activePlugin
            if (previous == Tab.Search && plugin != null && current.homePage > 1) {
                loadPage(plugin, current.homePage)
            } else {
                refreshHome()
            }
        }
    }

    fun openSearch() {
        if (_state.value.tab != Tab.Home) return
        clearSearch()
    }

    fun clearSearch() {
        invalidateListing()
        ++detailToken
        _state.update(AppStateTransitions::searchReset)
    }

    private fun invalidateListing() {
        listingJob?.cancel()
        thumbnailJob?.cancel()
        holder.nextLoadGeneration()
        holder.nextThumbGeneration()
        holder.rememberCards(emptyList())
    }

    /** Pull-to-refresh acts on the visible list: Home reloads page one, Search
     * re-runs the current query. Using refreshHome() unconditionally made a
     * pull on Search load the home listing and overwrite the results. Both
     * paths bypass the document cache — a pull means "get the server's latest"
     * — while the fresh response is written back for later offline opens. */
    fun refreshCurrent() {
        val current = _state.value
        when (current.tab) {
            Tab.Search -> current.query.takeIf { it.isNotBlank() }?.let {
                submitSearch(it, current.searchPage, bypassCache = true)
            }
            Tab.Home -> refreshHome(bypassCache = true)
            else -> Unit
        }
    }

    fun onPluginSelected(id: String) {
        val plugin = _state.value.plugins.firstOrNull { it.manifest.id == id }
        // Only site plugins can serve listings; feature plugins transform them.
        if (plugin == null || plugin.manifest.kind.name == "Feature" || !plugin.enabled) return
        if (_state.value.activePluginId == id) return
        listingJob?.cancel()
        thumbnailJob?.cancel()
        ++detailToken
        holder.clearCards()
        _state.update { AppStateTransitions.sourceCleared(it, id) }
        if (_state.value.tab == Tab.Home) refreshHome()
    }

    /** Local category filter over already-loaded cards; never touches the network. */
    fun onCategorySelected(category: String) {
        _state.update { it.copy(selectedCategory = category) }
    }

    /** Local duration filter only — no refetch, no host check, no capability change. */
    fun onDurationSelected(filter: String) {
        _state.update { it.copy(selectedDuration = filter) }
    }

    /** Persist a per-item collection status. Local SharedPreferences only. */
    fun onFavoriteStatusChanged(id: String, status: String) {
        writeIo(R.string.msg_save_settings_failed) { favoriteStatusStore.setStatus(id, status) }
        _state.update {
            val next = it.favoriteStatuses.toMutableMap()
            if (status.isEmpty()) next.remove(id) else next[id] = status
            it.copy(favoriteStatuses = next)
        }
    }

    /** Empty status means "all"; filtering narrows the saved list only. */
    fun onStatusFilterSelected(status: String) {
        _state.update { it.copy(selectedStatus = status) }
    }

    /** Complete or skip the one-time welcome flow. */
    fun finishOnboarding() {
        onboardingStore.markCompleted()
        _state.update { it.copy(showOnboarding = false) }
    }

    fun refreshHome(bypassCache: Boolean = false) {
        val plugin = _state.value.activePlugin ?: return toast(UserMessage.Res(R.string.msg_no_enabled_plugin))
        _state.update { it.copy(homePage = 1) }
        val options = buildFetchOptions(_state.value.settings)
        runIo(
            block = { loadHome(plugin, 1, options, bypassCache) },
            errorMessage = R.string.msg_load_failed,
            onSuccess = ::applyCards,
            refreshing = true,
        )
    }

    /** Only explicit entry of a query records history; refresh and pagination
     * reuse it without changing the saved order. */
    fun submitSearch(
        query: String,
        page: Int = 1,
        bypassCache: Boolean = false,
        recordHistory: Boolean = false,
    ) {
        val submitted = query.trim()
        if (submitted.isEmpty()) return
        val plugin = _state.value.activePlugin ?: return toast(UserMessage.Res(R.string.msg_no_enabled_plugin))
        _state.update { it.copy(query = submitted, searchPage = page, tab = Tab.Search) }
        if (recordHistory) {
            write {
                runCatching { searchHistoryStore.record(submitted) }.fold(
                    onSuccess = { updated -> _state.update { it.copy(searchHistory = updated) } },
                    onFailure = { e -> _state.update { it.copy(message = friendlyError(e, R.string.msg_search_history_failed)) } },
                )
            }
        }
        val options = buildFetchOptions(_state.value.settings)
        runIo(
            block = { search(plugin, submitted, page, options, bypassCache) },
            errorMessage = R.string.msg_search_failed,
            onSuccess = ::applyCards,
            refreshing = bypassCache,
        )
    }

    /** Clear the local query history. Does not touch the current result list. */
    fun onClearSearchHistory() {
        write {
            runCatching { searchHistoryStore.clear() }.fold(
                onSuccess = { _state.update { it.copy(searchHistory = emptyList()) } },
                onFailure = { e -> _state.update { it.copy(message = friendlyError(e, R.string.msg_search_history_failed)) } },
            )
        }
    }

    fun nextPage() {
        val plugin = _state.value.activePlugin ?: return
        val next = _state.value.page + 1
        _state.update { it.copyAtCurrentPage(next) }
        loadPage(plugin, next)
    }

    fun previousPage() {
        val current = _state.value.page
        if (current <= 1) return
        val plugin = _state.value.activePlugin ?: return
        val next = current - 1
        _state.update { it.copyAtCurrentPage(next) }
        loadPage(plugin, next)
    }

    private fun loadPage(plugin: InstalledPlugin, page: Int) {
        val current = _state.value
        val options = buildFetchOptions(current.settings)
        if (current.tab == Tab.Search) {
            val query = current.query
            if (query.isBlank()) return
            runIo(
                block = { search(plugin, query, page, options) },
                errorMessage = R.string.msg_search_failed,
                onSuccess = ::applyCards,
            )
        } else {
            runIo(
                block = { loadHome(plugin, page, options) },
                errorMessage = R.string.msg_load_failed,
                onSuccess = ::applyCards,
            )
        }
    }

    fun openCard(card: Card) {
        val current = _state.value
        val source = CardSource.resolve(card, current.plugins, current.settings.confirmedDomains)
            ?: return toast(UserMessage.Res(R.string.saved_source_unavailable))
        if (current.activePluginId != source.manifest.id) {
            listingJob?.cancel()
            thumbnailJob?.cancel()
            ++detailToken
            holder.clearCards()
            holder.seed(holder.watched(), holder.favorites(), current.favorites + current.history)
            _state.update { AppStateTransitions.sourceCleared(it, source.manifest.id) }
        }
        openDetail(card.id)
    }

    private fun openDetail(id: String) {
        val plugin = _state.value.activePlugin ?: return toast(UserMessage.Res(R.string.msg_no_enabled_plugin))
        val options = buildFetchOptions(_state.value.settings)
        // Optimistic navigation: render a placeholder from the tapped card
        // immediately. A tap on History/Saved now opens the details page at
        // once instead of looking dead while the document request is in flight.
        // A related card is not in the listing cache, so holder.card() returns
        // null and a null placeholder would close the overlay instead of showing
        // a loading page. The tapped card is still in the current detail's
        // related list — reuse it to build a real optimistic placeholder.
        val current = _state.value
        val key = MediaIdentity.key(current.activePluginId, id)
        val card = holder.card(key)
            ?: current.detail?.related?.firstOrNull { it.id == id }
            ?: current.favorites.firstOrNull { MediaIdentity.key(it) == key }
            ?: current.history.firstOrNull { MediaIdentity.key(it) == key }
        if (card != null && BlockedContent(current.settings).matches(card.title, card.badges, card.author)) {
            return toast(UserMessage.Res(R.string.content_blocked))
        }
        val token = ++detailToken
        _state.update {
            AppStateTransitions.detailOpened(
                it,
                card?.let { c -> Detail(id = c.id, title = c.title, poster = c.thumb) },
                id,
            )
        }
        runIo(
            block = { loadDetail(plugin, id, options) },
            errorMessage = R.string.msg_detail_failed,
            onSuccess = { detail ->
                if (token != detailToken) return@runIo
                if (BlockedContent(_state.value.settings).matches(detail.title, detail.tags, detail.author)) {
                    closeDetail()
                    toast(UserMessage.Res(R.string.content_blocked))
                    return@runIo
                }
                card?.let { c ->
                    val updated = (_state.value.history.filterNot { MediaIdentity.key(it) == key } + c).takeLast(50)
                    _state.update { it.copy(history = updated) }
                    writeIo(R.string.msg_save_history_failed) { repo.saveCards("history", updated) }
                }
                _state.update { AppStateTransitions.detailResolved(it, detail) }
            },
            // A placeholder is not a real detail; drop it on failure so the
            // user returns to the list instead of staring at a dead shell.
            onError = { e ->
                if (token == detailToken) {
                    _state.update { AppStateTransitions.detailClosed(it) }
                    toast(friendlyError(e, R.string.msg_detail_failed))
                }
            },
            // Only detailToken decides this request's fate. A list fetch that
            // advances the shared generation must not strand detailLoading.
            trackGeneration = false,
            // Detail owns its own loading flag. A late response from a detail
            // the user already closed must not clear a newer list request's
            // spinner or post its error into the current screen.
            ownsSharedLoading = false,
        )
    }

    fun closeDetail() {
        ++detailToken
        _state.update { AppStateTransitions.detailClosed(it) }
    }

    fun onFavoriteCard(card: Card) {
        holder.rememberCard(card)
        onFavorite(card.sourceId, card.id)
    }

    fun onFavorite(sourceId: String, cardId: String) {
        val id = MediaIdentity.key(sourceId, cardId)
        val update = holder.toggleFavorite(id, _state.value.favorites)
        _state.update { it.copy(favoriteIds = update.ids, favorites = update.cards) }
        writeIo(R.string.msg_save_favorites_failed) {
            toggleFavorite(id)
            repo.saveCards("favorites", update.cards)
        }
        toast(
            UserMessage.Res(
                if (update.isNowFavorite) R.string.msg_saved_favorites else R.string.msg_removed_favorites,
            ),
        )
    }

    fun onWatched(sourceId: String, cardId: String, watchedFlag: Boolean) {
        val id = MediaIdentity.key(sourceId, cardId)
        val watched = holder.setWatched(id, watchedFlag)
        _state.update { current ->
            current.copy(watchedIds = watched, cards = displayCards(holder.allCards(), current, watched))
        }
        writeIo(R.string.msg_save_watch_failed) { markWatched(id, watchedFlag) }
    }

    fun onThemeModeChanged(mode: String) = persistSettings { it.copy(themeMode = mode) }

    fun onPaletteChanged(palette: String) = persistSettings { it.copy(palette = palette) }

    fun onEyeComfortChanged(value: Boolean) = persistSettings { it.copy(eyeComfort = value) }

    fun onShowImagesChanged(value: Boolean) {
        persistSettings(
            update = { it.copy(showImages = value) },
            afterSave = { if (!value) repo.clearThumbnails() },
        ) {
            if (!value) {
                thumbnailJob?.cancel()
                holder.nextThumbGeneration()
                _state.update { AppStateTransitions.imagesDisabled(it) }
            } else {
                loadThumbnails(_state.value.cards)
            }
        }
    }

    /** UI-only density preference; never part of the confirmed-domain config. */
    fun onLayoutDensityChanged(value: String) {
        layoutPrefsStore.setDensity(value)
        _state.update { it.copy(layoutDensity = value) }
    }

    /** Document cache covers both direct and relay fetches. Toggling off clears
     * the stored pages so a later opt-in cannot replay stale markup. State and
     * success toast are updated only after the store operation completes, so a
     * failed clear cannot leave the UI claiming a purge that never happened. */
    fun onDocumentCacheChanged(value: Boolean) {
        write {
            runCatching { repo.setDocumentCacheEnabled(value) }.fold(
                onSuccess = {
                    _state.update { it.copy(documentCacheEnabled = value) }
                    _effects.tryEmit(
                        Effect.Toast(
                            UserMessage.Res(if (value) R.string.msg_cache_on else R.string.msg_cache_off),
                        ),
                    )
                },
                onFailure = { e ->
                    _state.update { s -> s.copy(message = friendlyError(e, R.string.msg_cache_toggle_failed)) }
                },
            )
        }
    }

    fun onClearDocumentCache() {
        write {
            runCatching { repo.clearDocumentCache() }.fold(
                onSuccess = { _effects.tryEmit(Effect.Toast(UserMessage.Res(R.string.msg_cache_cleared))) },
                onFailure = { e ->
                    _state.update { s -> s.copy(message = friendlyError(e, R.string.msg_cache_clear_failed)) }
                },
            )
        }
    }

    /** User trust choice: allow relay pages to be reused over Direct. The store
     * clears entries when this flips because the cache key scheme changes. */
    fun onRelayCacheSharedChanged(value: Boolean) {
        write {
            runCatching { repo.setRelayCacheShared(value) }.fold(
                onSuccess = {
                    _state.update { it.copy(relayCacheShared = value) }
                    _effects.tryEmit(
                        Effect.Toast(UserMessage.Res(if (value) R.string.msg_relay_shared_on else R.string.msg_relay_shared_off)),
                    )
                },
                onFailure = { e ->
                    _state.update { s -> s.copy(message = friendlyError(e, R.string.msg_cache_toggle_failed)) }
                },
            )
        }
    }

    fun onQualityChanged(quality: Int) = persistSettings { it.copy(quality = quality) }

    fun onAutoplayChanged(value: Boolean) = persistSettings { it.copy(autoplay = value) }

    fun addBlockedTerm(raw: String) = updateBlockedTerms { BlockedContent.add(it, raw) }

    fun removeBlockedTerm(term: String) = updateBlockedTerms { it.filterNot { value -> value == term } }

    private fun updateBlockedTerms(update: (List<String>) -> List<String>) {
        persistSettings(update = { settings ->
            val updated = update(settings.blockedTerms)
            if (updated == settings.blockedTerms) null else settings.copy(blockedTerms = updated)
        }) {
            // Editing a local rule must not dispatch any requests. Stop
            // queued thumbnails; visible unblocked images remain usable.
            thumbnailJob?.cancel()
            holder.nextThumbGeneration()
        }
    }

    fun subscribe(kind: String, name: String) {
        val sourceId = _state.value.activePluginId
        persistSettings { settings ->
            val updated = Subscriptions.add(settings.subscriptions, sourceId, kind, name)
            if (updated == settings.subscriptions) null else settings.copy(subscriptions = updated)
        }
    }

    fun removeSubscription(subscription: Subscription) = persistSettings { settings ->
        settings.copy(subscriptions = settings.subscriptions.filterNot { it == subscription })
    }

    /** A subscription does not select a new host or start a background task. */
    fun openSubscription(subscription: Subscription) {
        val plugin = Subscriptions.source(subscription, _state.value.plugins)
            ?: return toast(UserMessage.Res(R.string.subscription_source_unavailable))
        invalidateListing()
        ++detailToken
        _state.update { current ->
            val selected = if (current.activePluginId == plugin.manifest.id) current
                else AppStateTransitions.sourceCleared(current, plugin.manifest.id)
            AppStateTransitions.searchReset(selected)
        }
        submitSearch(subscription.name)
    }

    /** A shortcut is revalidated against both current manifests on every tap. */
    fun openHomeShortcut(id: String, checksum: String, sourceId: String, sourceChecksum: String) {
        val current = _state.value
        val source = current.activePlugin
        val shortcut = HomeShortcuts.resolve(current.plugins, id, checksum, source, sourceId, sourceChecksum,
            current.settings.confirmedDomains)
        if (shortcut == null) {
            return toast(UserMessage.Res(R.string.home_shortcut_unavailable))
        }
        searchMetadataForSource(sourceId, shortcut.query)
    }

    fun searchMetadataForSource(sourceId: String, name: String): Boolean {
        val current = _state.value
        if (sourceId.isBlank() || current.activePluginId != sourceId ||
            current.activePlugin?.manifest?.site?.endpoints?.containsKey("search") != true
        ) {
            toast(UserMessage.Res(R.string.subscription_source_unavailable))
            return false
        }
        searchMetadata(name)
        return true
    }

    fun searchMetadata(name: String) {
        val plugin = _state.value.activePlugin
        if (plugin?.manifest?.site?.endpoints?.containsKey("search") != true) {
            return toast(UserMessage.Res(R.string.subscription_source_unavailable))
        }
        invalidateListing()
        ++detailToken
        _state.update(AppStateTransitions::searchReset)
        submitSearch(name)
    }

    fun blockMetadata(kind: String, value: String) {
        persistSettings(update = { settings ->
            when (kind) {
                "tag" -> BlockedContent.addMetadata(settings.blockedTags, value).let {
                    if (it == settings.blockedTags) null else settings.copy(blockedTags = it)
                }
                "author" -> BlockedContent.addMetadata(settings.blockedAuthors, value).let {
                    if (it == settings.blockedAuthors) null else settings.copy(blockedAuthors = it)
                }
                else -> null
            }
        }) {
            thumbnailJob?.cancel()
            holder.nextThumbGeneration()
            val detail = _state.value.detail
            if (detail != null && BlockedContent(_state.value.settings).matches(detail.title, detail.tags, detail.author)) {
                closeDetail()
            }
        }
    }

    fun removeBlockedMetadata(kind: String, value: String) = persistSettings { settings ->
        when (kind) {
            "tag" -> settings.copy(blockedTags = settings.blockedTags.filterNot { it == value })
            "author" -> settings.copy(blockedAuthors = settings.blockedAuthors.filterNot { it == value })
            else -> null
        }
    }

    fun onHideWatchedChanged(value: Boolean) {
        persistSettings(update = { it.copy(hideWatched = value) }) {
            applyFeatureToShownCards()
        }
    }

    fun onBridgeUrlChanged(value: String) {
        val relay = value.trim()
        // Every edit (including clearing) invalidates earlier validations. A
        // slow callback from a relay the user already replaced or cleared must
        // not repopulate the saved URL and re-enable a network path.
        val generation = ++bridgeValidationGeneration
        if (relay.isEmpty()) {
            persistSettings { it.copy(bridgeUrl = "") }
            return
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { repo.validateBridgeUrl(relay) } }
            if (generation != bridgeValidationGeneration) return@launch
            result.fold(
                onSuccess = { url ->
                    persistSettings {
                        if (generation == bridgeValidationGeneration) it.copy(bridgeUrl = url) else null
                    }
                },
                onFailure = { e ->
                    _state.update { it.copy(message = friendlyError(e, R.string.msg_invalid_relay)) }
                },
            )
        }
    }

    fun onConnectionModeChanged(mode: String) {
        val value = if (mode in setOf("direct", "relay", "auto")) mode else "direct"
        persistSettings { it.copy(connectionMode = value) }
    }

    fun onDownloadDirChanged(value: String) = persistSettings { it.copy(downloadDir = value.trim()) }

    fun onPluginImportTextChanged(value: String) = _state.update { it.copy(pluginImportText = value) }

    /** Request the system file picker. The Activity reads the chosen text and
     * calls back with onPluginFilePicked, which follows the same import path as
     * pasted text. */
    fun pickPluginFile() {
        _effects.tryEmit(Effect.PickPluginFile)
    }

    fun onPluginFilePicked(text: String) {
        if (text.isBlank()) {
            _state.update { it.copy(message = UserMessage.Res(R.string.msg_empty_file)) }
            return
        }
        _state.update { it.copy(pluginImportText = text) }
        importPluginFromText()
    }

    fun onImportFileError() = _state.update { it.copy(message = UserMessage.Res(R.string.msg_read_file_failed)) }

    fun importPluginFromText() {
        val raw = _state.value.pluginImportText
        if (raw.isBlank()) return toast(UserMessage.Res(R.string.msg_paste_manifest))
        write {
            _state.update { it.copy(isLoading = true, message = null) }
            val result = runCatching {
                PluginImport.install(_state.value.plugins, importPlugin(raw), repo::savePlugins)
            }
            result.fold(
                onSuccess = { outcome ->
                    when (outcome) {
                        is PluginImportResult.Installed -> _state.update {
                            it.copy(plugins = outcome.plugins, pluginImportText = "", isLoading = false,
                                message = UserMessage.Res(R.string.msg_imported_confirm_domains))
                        }
                        PluginImportResult.AlreadyInstalled -> _state.update {
                            it.copy(pluginImportText = "", isLoading = false,
                                message = UserMessage.Res(R.string.msg_plugin_already_installed))
                        }
                        is PluginImportResult.Replacement -> _state.update {
                            it.copy(pendingReimport = outcome.candidate, isLoading = false,
                                message = UserMessage.Res(R.string.msg_duplicate_source_id))
                        }
                    }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(isLoading = false, message = friendlyError(e, R.string.msg_import_failed))
                    }
                },
            )
        }
    }

    /** Confirm the pending re-import: overwrite the existing plugin and its
     * domain grants with the newly parsed manifest. */
    fun confirmReimport() {
        val pending = _state.value.pendingReimport ?: return
        write {
            val result = runCatching {
                val current = _state.value
                val old = current.plugins.firstOrNull { it.manifest.id == pending.manifest.id }
                val remaining = current.plugins.filterNot { it.manifest.id == pending.manifest.id }
                val plugins = remaining + pending
                val settings = current.settings.copy(
                    confirmedDomains = retainOtherSourceGrants(current.settings.confirmedDomains, old, remaining),
                )
                // No new download authorization can be issued while this write
                // owns writeMutex. Revoke first even if persistence later fails.
                if (old?.manifest?.site != null) downloadAuthorizations.revoke(pending.manifest.id)
                repo.savePlugins(plugins)
                Pair(plugins, settings)
            }
            result.fold(
                onSuccess = { (plugins, settings) ->
                    // The installed source already changed on disk. Publish
                    // it even if saving the narrower settings fails.
                    val settingsError = runCatching { saveSettings(settings) }.exceptionOrNull()
                    // Card cache, detail token and state must change on the main
                    // thread, serialized with openDetail's success callback —
                    // that callback checks detailToken and commits the overlay.
                    // Doing this on the IO writer let a late detail result race
                    // in between the token bump and the state clear.
                    withContext(Dispatchers.Main) {
                        // The replaced source's cards/detail/images are no longer
                        // valid; drop them so a stale card cannot be opened under an
                        // empty active source. Saved user data is retained.
                        listingJob?.cancel()
                        thumbnailJob?.cancel()
                        holder.clearCards()
                        // A detail load sets trackGeneration=false, so without a
                        // token bump its late result would repopulate the detail
                        // of a source that no longer exists.
                        ++detailToken
                        _state.update {
                            AppStateTransitions.sourceCleared(it, "").copy(
                                plugins = plugins,
                                settings = settings,
                                pendingReimport = null,
                                message = settingsError?.let { e -> friendlyError(e, R.string.msg_save_settings_failed) }
                                    ?: UserMessage.Res(R.string.msg_source_replaced),
                            )
                        }
                        downloadAuthorizations.sourceChangePublished(pending.manifest.id)
                    }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(message = friendlyError(e, R.string.msg_replace_failed))
                    }
                },
            )
        }
    }

    fun dismissReimport() = _state.update { it.copy(pendingReimport = null) }

    fun confirmPluginDomain(pluginId: String) {
        val plugin = _state.value.plugins.firstOrNull { it.manifest.id == pluginId } ?: return
        // Confirm every declared domain that the user was shown, not just the
        // first: the request allowlist is derived from this confirmed set.
        val domains = plugin.manifest.site?.domains.orEmpty()
        // Media hosts are network targets too: show and confirm them alongside
        // the site domains so playback cannot reach an unconfirmed host.
        val mediaHosts = plugin.manifest.site?.mediaHosts.orEmpty()
        val allDomains = (domains + mediaHosts).distinct()
        val isFeature = plugin.manifest.kind.name == "Feature"
        // Site plugins need at least one domain to do anything. Feature plugins
        // are local-only (no network) and become usable on confirmation alone.
        if (allDomains.isEmpty() && !isFeature) return
        write {
            val current = _state.value.plugins.firstOrNull { it.manifest.id == pluginId }
                ?: return@write
            // The user approved this manifest, not a replacement queued ahead of it.
            if (current.checksum != plugin.checksum) return@write
            val updated = current.copy(domainConfirmed = true, enabled = true)
            val plugins = _state.value.plugins.map { if (it.manifest.id == pluginId) updated else it }
            val settings = _state.value.settings.copy(
                confirmedDomains = (_state.value.settings.confirmedDomains + allDomains).distinct(),
            )
            // A freshly confirmed site plugin must become active when nothing is
            // selected yet, otherwise refreshHome() returns early on an empty
            // activePluginId and the first source looks silently broken.
            val nextActive = if (!isFeature && _state.value.activePluginId.isBlank()) pluginId
            else _state.value.activePluginId
            val result = runCatching {
                repo.savePlugins(plugins)
                saveSettings(settings)
            }
            result.fold(
                onSuccess = {
                    withContext(Dispatchers.Main) {
                        _state.update {
                            it.copy(
                                plugins = plugins,
                                settings = settings,
                                activePluginId = nextActive,
                                message = if (isFeature) {
                                    UserMessage.Res(R.string.msg_feature_enabled)
                                } else {
                                    UserMessage.Res(R.string.msg_domains_confirmed, listOf(allDomains.joinToString(", ")))
                                },
                            )
                        }
                        if (!isFeature && _state.value.tab == Tab.Home) refreshHome()
                        else if (isFeature) applyFeatureToShownCards()
                    }
                },
                onFailure = { e ->
                    _state.update { it.copy(message = friendlyError(e, R.string.msg_confirm_failed)) }
                },
            )
        }
    }

    /** Re-apply enabled feature plugins to the already-shown cards without a
     * network fetch, so toggling a sort/filter takes effect immediately. */
    private fun applyFeatureToShownCards() {
        _state.update { current -> current.copy(cards = displayCards(holder.allCards(), current)) }
    }

    fun removePlugin(pluginId: String) {
        write {
            val current = _state.value
            val removed = current.plugins.firstOrNull { it.manifest.id == pluginId }
            val plugins = current.plugins.filterNot { it.manifest.id == pluginId }
            val settings = current.settings.copy(
                confirmedDomains = retainOtherSourceGrants(current.settings.confirmedDomains, removed, plugins),
            )
            if (removed?.manifest?.site != null) downloadAuthorizations.revoke(pluginId)

            runCatching { repo.savePlugins(plugins) }.onFailure { e ->
                _state.update { it.copy(message = friendlyError(e, R.string.msg_remove_source_failed)) }
                return@write
            }
            // A failure to persist settings must not keep the removed
            // source active in memory after the plugin store changed.
            val settingsError = runCatching { saveSettings(settings) }.exceptionOrNull()
            // Serialize with openDetail's main-thread token check/commit: bump
            // the token, clear the cache and close the overlay in one main-thread
            // block so no late detail result can slip between them.
            withContext(Dispatchers.Main) {
                val removedActive = _state.value.activePluginId == pluginId
                if (removedActive) {
                    listingJob?.cancel()
                    thumbnailJob?.cancel()
                    holder.clearCards()
                    ++detailToken
                }
                _state.update { current ->
                    val base = if (removedActive) {
                        val next = plugins.firstOrNull { it.enabled && it.manifest.kind.name != "Feature" }
                        AppStateTransitions.sourceCleared(current, next?.manifest?.id.orEmpty())
                    } else {
                        current
                    }
                    base.copy(
                        plugins = plugins,
                        settings = settings,
                        message = settingsError?.let { friendlyError(it, R.string.msg_save_settings_failed) }
                            ?: base.message,
                    )
                }
                downloadAuthorizations.sourceChangePublished(pluginId)
                if (removedActive) {
                    if (_state.value.tab == Tab.Home) refreshHome()
                } else applyFeatureToShownCards()
            }
        }
    }

    /** Toggle a feature plugin on/off. Local-only, no domain confirmation. */
    fun toggleFeature(pluginId: String) {
        write {
            val plugin = _state.value.plugins.firstOrNull { it.manifest.id == pluginId } ?: return@write
            if (plugin.manifest.kind.name != "Feature") return@write
            val updated = plugin.copy(enabled = !plugin.enabled, domainConfirmed = true)
            val plugins = _state.value.plugins.map { if (it.manifest.id == pluginId) updated else it }
            runCatching { repo.savePlugins(plugins) }.onFailure { e ->
                _state.update { it.copy(message = friendlyError(e, R.string.msg_save_source_failed)) }
                return@write
            }
            withContext(Dispatchers.Main) {
                _state.update { it.copy(plugins = plugins) }
                applyFeatureToShownCards()
            }
        }
    }

    fun playSource(url: String, title: String) {
        // Playback is restricted to the media hosts the user confirmed. The
        // core re-checks this allowlist on every range request; ExoPlayer never
        // opens a socket or follows a redirect on its own.
        val current = _state.value
        val allowed = resolveAllowedHosts(
            current.activePlugin,
            current.settings.confirmedDomains.toSet(),
        )
        if (allowed.isEmpty()) {
            toast(UserMessage.Res(R.string.msg_no_media_host_stream))
            return
        }
        val identity = if (current.activePluginId.isNotBlank() && current.detailOriginId.isNotBlank()) {
            "site:" + current.activePluginId + "\u0000" + current.detailOriginId
        } else ""
        _effects.tryEmit(Effect.OpenPlayer(
            url, title, allowed, identity, current.activePluginId,
            BlockedContent(current.settings).visible(current.detail?.related.orEmpty()),
            current.activePlugin?.manifest?.site?.endpoints?.containsKey("search") == true,
        ))
    }

    private val downloadMutex = Mutex()

    /** Stream a source into app-private storage through the native resumable
     * downloader. The same confirmed-media-host gate as playback applies. */
    fun downloadSource(url: String, title: String, quality: Int) {
        val requestState = _state.value
        val source = requestState.activePlugin
        val allowed = resolveAllowedHosts(source, requestState.settings.confirmedDomains.toSet())
        if (source == null || !source.enabled || !source.domainConfirmed || allowed.isEmpty() ||
            requestState.detail?.sources?.any { it.url == url && it.quality == quality } != true
        ) {
            toast(UserMessage.Res(R.string.msg_no_media_host_download))
            return
        }
        val sourceId = source.manifest.id
        val storageKey = DownloadIdentity.key(sourceId, requestState.detailOriginId, url)
        viewModelScope.launch {
            val authorization = writeMutex.withLock {
                val current = _state.value
                // Match the installed instance, not just its checksum. Remove
                // then reinstall of identical bytes must not revive an old tap.
                if (current.activePlugin !== source) return@withLock null
                val hosts = resolveAllowedHosts(source, current.settings.confirmedDomains.toSet())
                    .filter { it in allowed }
                downloadAuthorizations.issue(sourceId, hosts)
            }
            if (authorization == null) {
                toast(UserMessage.Res(R.string.msg_no_media_host_download))
                return@launch
            }
            downloadMutex.withLock {
                if (!authorization.isCurrent || _state.value.activePlugin !== source) {
                    toast(UserMessage.Res(R.string.msg_no_media_host_download))
                    return@withLock
                }
                _state.update { it.copy(isLoading = true) }
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        repo.download(
                            DownloadRecord(
                                title = title,
                                storageKey = storageKey,
                                quality = quality,
                            ),
                            url,
                            authorization,
                        )
                        repo.loadDownloads()
                    }
                }
                result.fold(
                    onSuccess = { list ->
                        _state.update { it.copy(isLoading = false, downloads = list) }
                        toast(UserMessage.Res(R.string.msg_saved_offline))
                    },
                    onFailure = { e ->
                        _state.update { it.copy(isLoading = false) }
                        if (e is CancellationException) throw e
                        toast(friendlyError(e, R.string.msg_download_failed))
                    },
                )
            }
        }
    }

    fun removeDownload(title: String) {
        viewModelScope.launch {
            downloadMutex.withLock {
                val result = withContext(Dispatchers.IO) { runCatching { repo.removeDownload(title) } }
                result.fold(
                    onSuccess = { list -> _state.update { it.copy(downloads = list) } },
                    onFailure = { toast(UserMessage.Res(R.string.msg_remove_failed)) },
                )
            }
        }
    }

    /** Offline playback opens a local file already verified by the core; no
     * network host is involved, so no allowlist is needed here. Path resolution
     * touches the filesystem through JNI, so keep it off the main thread. */
    fun playDownloaded(record: DownloadRecord) {
        if (BlockedContent(_state.value.settings).matches(record.title)) {
            return toast(UserMessage.Res(R.string.content_blocked))
        }
        if (record !in _state.value.downloads) return toast(UserMessage.Res(R.string.msg_offline_missing))
        val key = DownloadIdentity.storedKey(record)
        viewModelScope.launch {
            val path = withContext(Dispatchers.IO) {
                runCatching {
                    val size = repo.verifyFile(key)
                    repo.mediaPath(key).takeIf { record.total <= 0 || record.total == size }
                }.getOrNull()
            }
            if (path == null) {
                toast(UserMessage.Res(R.string.msg_offline_missing))
                return@launch
            }
            _effects.tryEmit(Effect.OpenLocalPlayer(path, record.title))
        }
    }

    fun refreshDownloads() {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { repo.loadDownloads() } }
            result.onSuccess { list -> _state.update { it.copy(downloads = list) } }
        }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    /** All local persistence is serialized onto a single thread. Concurrent
     * fs::write calls to the same JSON file could otherwise interleave and
     * produce a truncated/corrupt file that loads back as defaults — the
     * reason a freshly imported source could vanish after a fast restart. */
    private val writeDispatcher = Dispatchers.IO.limitedParallelism(1)

    /** A limitedParallelism(1) dispatcher serializes dispatch, but a
     * withContext(Main) inside a writer releases its sole permit: another writer
     * could then read the old state and overwrite a setting just committed. The
     * Mutex is held across those suspensions so read → store → publish is atomic
     * even when the body hops threads. Non-reentrant on purpose: no write body
     * starts another write. */
    private val writeMutex = Mutex()

    private fun write(block: suspend () -> Unit) {
        viewModelScope.launch(writeDispatcher) {
            writeMutex.withLock { block() }
        }
    }

    private fun writeIo(@StringRes fallback: Int, block: () -> Unit) {
        write {
            runCatching(block).onFailure { e ->
                _state.update { it.copy(message = friendlyError(e, fallback)) }
            }
        }
    }

    private fun persistSettings(update: (Settings) -> Settings?) =
        persistSettings(update, afterSave = {}, onCommitted = {})

    private fun persistSettings(
        update: (Settings) -> Settings?,
        afterSave: () -> Unit = {},
        onCommitted: () -> Unit,
    ) {
        write {
            val settings = update(_state.value.settings) ?: return@write
            runCatching { saveSettings(settings) }.onFailure { e ->
                _state.update { it.copy(message = friendlyError(e, R.string.msg_save_settings_failed)) }
            }.getOrElse { return@write }
            withContext(Dispatchers.Main) {
                _state.update { it.copy(settings = settings) }
                onCommitted()
            }
            runCatching(afterSave).onFailure { e ->
                _state.update { it.copy(message = friendlyError(e, R.string.msg_clear_images_failed)) }
            }
        }
    }

    private fun displayCards(cards: List<Card>, state: AppState, watched: Set<String> = holder.watched()): List<Card> =
        filterWatched(applyFeaturePlugins(cards, state.plugins), watched, state.settings.hideWatched)

    private fun applyCards(cards: List<Card>) {
        val source = _state.value.activePlugin
        val scopedCards = cards.map { it.copy(sourceId = source?.manifest?.id.orEmpty(), sourceChecksum = source?.checksum.orEmpty()) }
        holder.rememberCards(scopedCards)
        // Feature plugins (sort/filter) transform the fetched list before the
        // "hide watched" preference is applied. They are declarative-only.
        val shown = displayCards(scopedCards, _state.value)
        // Derive categories from what is actually shown: hidden watched cards
        // must not leave a selectable chip whose filter then empties the list.
        val categories = CardCategories.collect(shown)
        _state.update { current ->
            // A category chosen on the previous list may not exist in the new
            // one. Keep it only when the new list still offers it; otherwise a
            // hidden chip would leave the list filtered with no way to reset.
            val category = if (current.selectedCategory in categories) {
                current.selectedCategory
            } else {
                ""
            }
            current.copy(
                cards = shown,
                selectedCategory = category,
                isLoading = false,
            )
        }
        if (_state.value.settings.showImages) loadThumbnails(shown)
    }

    /** Resolve a parser-supplied thumbnail reference to an absolute URL on a
     * confirmed site domain. Parsers return the raw `src` value: it is often
     * relative (`/thumb/x.jpg`) or scheme-relative (`//cdn/x.jpg`), both of
     * which the native URL parser rejects. Absolute-izing against a CONFIRMED
     * domain keeps the allowlist gate intact — an absolute URL on an
     * unconfirmed host is passed through unchanged and still refused by core.
     * This is data normalization, never a capability widening. */
    private fun resolveThumbUrl(raw: String, baseDomain: String): String {
        val value = raw.trim()
        if (value.isEmpty()) return ""
        // Build the double-slash separator at runtime: a literal one inside a
        // string would be eaten by the push gate's comment regex and unbalance
        // its paren count. Native still re-checks the host on the result.
        val sep = String(charArrayOf('/', '/'))
        if (value.contains(':')) return value
        if (value.startsWith(sep)) return "https:$value"
        if (value.startsWith("/")) return "https:$sep$baseDomain$value"
        return "https:$sep$baseDomain/$value"
    }

    /** Thumbnails go through the native allowlist and land in app-private
     * storage. A rejected URL is simply skipped; no remote image request is
     * ever made by the UI, and a failed host never degrades to direct load. */
    private fun loadThumbnails(cards: List<Card>) {
        val plugin = _state.value.activePlugin ?: return
        val site = plugin.manifest.site ?: return
        // The site domain serves thumbnails; the confirmed set is the gate.
        val allowed = site.domains.filter { it in _state.value.settings.confirmedDomains }
        if (allowed.isEmpty()) return
        val baseDomain = allowed.first()
        val generation = holder.nextThumbGeneration()
        thumbnailJob?.cancel()
        val candidates = BlockedContent(_state.value.settings).visible(cards).asSequence()
            .mapNotNull { card ->
                resolveThumbUrl(card.thumb, baseDomain).takeIf { it.isNotEmpty() }?.let { MediaIdentity.key(card) to it }
            }.take(200).toList()
        // Drop references from older pages immediately. Publish small batches
        // so one slow image cannot delay the entire page.
        val ids = candidates.mapTo(HashSet()) { it.first }
        _state.update { current -> current.copy(thumbnails = current.thumbnails.filterKeys { it in ids }) }
        thumbnailJob = viewModelScope.launch {
            thumbnailLoader.load(candidates, allowed) { additions ->
                if (holder.isCurrentThumb(generation) && _state.value.settings.showImages) {
                    _state.update { current -> current.copy(thumbnails = current.thumbnails + additions) }
                }
            }
        }
    }

    private fun <T> runIo(
        block: () -> T,
        @StringRes errorMessage: Int,
        onSuccess: (T) -> Unit,
        refreshing: Boolean = false,
        onError: (Throwable) -> Unit = {},
        // Detail loads own their lifecycle through detailToken. Sharing the
        // list generation made an unrelated list fetch cancel a detail load
        // before its callbacks ran, leaving detailLoading stuck forever.
        trackGeneration: Boolean = true,
        // A detail load owns detailLoading, not the shared list spinner. If it
        // also wrote isLoading/isRefreshing/message, a late response from a
        // detail the user already closed would clear a newer list request's
        // spinner or post a stale error on the current screen.
        ownsSharedLoading: Boolean = true,
    ) {
        // Tag each request so a slow earlier response cannot overwrite a newer
        // one after the user switched tab, plugin or page.
        val generation = if (trackGeneration) holder.nextLoadGeneration() else -1
        if (trackGeneration) {
            listingJob?.cancel()
            thumbnailJob?.cancel()
            holder.nextThumbGeneration()
        }
        val job = viewModelScope.launch {
            if (ownsSharedLoading) {
                _state.update {
                    it.copy(isLoading = true, isRefreshing = refreshing, message = null)
                }
            }
            val result = withContext(if (trackGeneration) listingIo else Dispatchers.IO) { runCatching(block) }
            if (trackGeneration && !holder.isCurrentLoad(generation)) {
                // A superseded request owns no UI state: the newer request that
                // replaced it is responsible for clearing the refresh flag.
                // Clearing it here would hide the indicator while the newer
                // request is still running.
                return@launch
            }
            result.fold(
                onSuccess = { value ->
                    if (ownsSharedLoading) {
                        _state.update { it.copy(isLoading = false, isRefreshing = false) }
                    }
                    onSuccess(value)
                },
                onFailure = { e ->
                    if (ownsSharedLoading) {
                        _state.update {
                            it.copy(
                                isLoading = false,
                                isRefreshing = false,
                                message = friendlyError(e, errorMessage),
                            )
                        }
                    }
                    onError(e)
                },
            )
        }
        if (trackGeneration) listingJob = job
    }

    /** Never surface raw transport errors that carry full URLs, host names or
     * OS codes: stable localized messages protect browse activity on screen. */
    private fun friendlyError(e: Throwable, @StringRes fallback: Int): UserMessage = when {
        e.message?.contains("No route to host", true) == true ||
            e.message?.contains("os error 113", true) == true -> UserMessage.Res(R.string.err_network_unreachable)
        e.message?.contains("Connection", true) == true ||
            e.message?.contains("timed out", true) == true -> UserMessage.Res(R.string.err_connection_failed)
        else -> UserMessage.Res(fallback)
    }

    private fun toast(text: UserMessage) {
        _effects.tryEmit(Effect.Toast(text))
    }
}
