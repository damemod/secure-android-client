package com.ygsandbox.secureclient.presentation
import com.ygsandbox.secureclient.domain.model.FavoriteRecoveryPreview
import com.ygsandbox.secureclient.domain.model.FavoriteRecoveryScope
import com.ygsandbox.secureclient.domain.model.MarkChange
import com.ygsandbox.secureclient.domain.model.MarkKind


import androidx.annotation.StringRes
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.FetchOptions
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.model.HomeContent
import com.ygsandbox.secureclient.domain.model.DownloadIdentity
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind
import com.ygsandbox.secureclient.domain.model.FavoriteResolution
import com.ygsandbox.secureclient.domain.model.MediaIdentity
import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.domain.model.PackIdentity
import com.ygsandbox.secureclient.domain.repository.CachedListing
import com.ygsandbox.secureclient.domain.repository.ClientRepository
import com.ygsandbox.secureclient.domain.store.FavoriteStatusStore
import com.ygsandbox.secureclient.domain.store.LayoutPrefsStore
import com.ygsandbox.secureclient.domain.store.OnboardingStore
import com.ygsandbox.secureclient.domain.store.SearchHistoryStore
import com.ygsandbox.secureclient.domain.usecase.ApplyFeaturePlugins
import com.ygsandbox.secureclient.domain.usecase.BlockedContent
import com.ygsandbox.secureclient.domain.usecase.CardSource
import com.ygsandbox.secureclient.domain.usecase.DocumentAdmission
import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorization
import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorizations
import com.ygsandbox.secureclient.domain.usecase.SettingsStore
import com.ygsandbox.secureclient.domain.usecase.TransportConfirmationRequired
import com.ygsandbox.secureclient.domain.usecase.ReferenceKind
import com.ygsandbox.secureclient.domain.usecase.EpisodeSelection
import com.ygsandbox.secureclient.domain.usecase.FilterWatched
import com.ygsandbox.secureclient.domain.usecase.HomeShortcuts
import com.ygsandbox.secureclient.domain.usecase.ImportPlugin
import com.ygsandbox.secureclient.domain.usecase.PluginImport
import com.ygsandbox.secureclient.domain.usecase.PluginImportResult
import com.ygsandbox.secureclient.domain.usecase.LoadDetail
import com.ygsandbox.secureclient.domain.usecase.LoadHome
import com.ygsandbox.secureclient.domain.usecase.ResolveAllowedHosts
import com.ygsandbox.secureclient.domain.usecase.SourceRegistry
import com.ygsandbox.secureclient.domain.usecase.Subscriptions
import com.ygsandbox.secureclient.domain.model.Subscription
import com.ygsandbox.secureclient.domain.usecase.Search
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
    internal val sourceRegistry: SourceRegistry,
    private val settingsStore: SettingsStore,
    private val favoriteStatusStore: FavoriteStatusStore,
    private val onboardingStore: OnboardingStore,
    private val layoutPrefsStore: LayoutPrefsStore,
    private val searchHistoryStore: SearchHistoryStore,
) : ViewModel() {

    private companion object {
        const val TAG = "SecureClient"
    }

    /** Host-free: logs only the exception class and the stable native code/message.
     * [com.ygsandbox.secureclient.core.NativeBridge.CoreException.message] is a
     * bounded transport label produced by the Rust safe error path, never a URL. */
    private fun failureTag(e: Throwable): String {
        val code = (e as? com.ygsandbox.secureclient.core.NativeBridge.CoreException)?.code
        val detail = (e as? com.ygsandbox.secureclient.core.NativeBridge.CoreException)?.message
        return buildString {
            append(e::class.simpleName ?: "Throwable")
            if (code != null) append(':').append(code)
            if (detail != null) append(" (").append(detail).append(')')
        }
    }

    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val _effects = MutableSharedFlow<Effect>(extraBufferCapacity = 1)
    val effects: SharedFlow<Effect> = _effects.asSharedFlow()

    private val writeMutex = Mutex()
    private val holder = ListingStateHolder()
    private val thumbnailRequests = WindowRequest()
    private val listingRequests = WindowRequest()
    private val detailRequests = WindowRequest()
    private val thumbnailIo = Dispatchers.IO.limitedParallelism(4)
    private val resolveAllowedHosts = ResolveAllowedHosts()
    private fun thumbnailAuthorizations() = DownloadAuthorizations { sourceId ->
        _state.update { state ->
            if (state.activePluginId == sourceId && state.thumbnails.isNotEmpty())
                state.copy(thumbnails = emptyMap())
            else state
        }
    }

    @Volatile private var downloadAuthorizations = thumbnailAuthorizations()

    override fun onCleared() {
        // A synchronous native read can outlive cancellation of viewModelScope.
        // Close the old issuer so its in-flight or queued permits cannot survive.
        downloadAuthorizations.close()
        super.onCleared()
    }

    // Incremented on every relay edit (including clearing) so a late
    // validation callback cannot reinstate a URL the user already removed.
    @Volatile
    private var bridgeValidationGeneration = 0

    private var pendingFileImport: String? = null

    private val loadHome = LoadHome(repo)
    private val search = Search(repo)
    private val loadDetail = LoadDetail(repo)
    private val filterWatched = FilterWatched()
    private val applyFeaturePlugins = ApplyFeaturePlugins()
    private val importPlugin = ImportPlugin(repo)

    private data class BootData(
        val settings: Settings,
        val plugins: List<InstalledPlugin>,
        val pluginLoadFailed: Boolean,
        val onboardingDone: Boolean,
        val layoutDensity: String,
        val selectedSource: PackIdentity?,
        val documentCacheEnabled: Boolean,
        val relayCacheShared: Boolean,
        val searchHistory: List<String>,
    )

    init { startBoot() }

    fun retryStartup() {
        val current = _state.value
        if (current.startup == Startup.Failed &&
            _state.compareAndSet(current, current.copy(startup = Startup.Loading))) startBoot()
    }

    private fun startBoot() {
        viewModelScope.launch {
            val boot = withContext(Dispatchers.IO) {
                runCatching {
                    val installed = try {
                        sourceRegistry.load()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        null
                    }
                    for (store in LibraryStore.entries) loadLibrary(store)
                    BootData(
                        settings = settingsStore.load(),
                        plugins = installed.orEmpty(),
                        pluginLoadFailed = installed == null,
                        onboardingDone = onboardingStore.completed(),
                        layoutDensity = layoutPrefsStore.density(),
                        selectedSource = layoutPrefsStore.selectedSource(),
                        documentCacheEnabled = repo.isDocumentCacheEnabled(),
                        relayCacheShared = repo.isRelayCacheShared(),
                        searchHistory = searchHistoryStore.all(),
                    )
                }
            }
            boot.fold(
                onSuccess = { data ->
                    val library = LibrarySnapshots.process
                    val active = startupSource(data.plugins, data.selectedSource)?.manifest?.id.orEmpty()
                    _state.update {
                        it.withFavorites(library.favorites.value)
                            .withHistory(library.history.value)
                            .withDownloads(library.downloads.value)
                            .withMarks(MarkKind.Watched, MarkSnapshots.forKind(MarkKind.Watched).snapshots.value)
                            .withMarks(MarkKind.Status, MarkSnapshots.forKind(MarkKind.Status).snapshots.value)
                            .copy(
                                startup = Startup.Ready,
                                settings = data.settings,
                                message = when {
                                    sourceRegistry.identityWritePending.value != null -> UserMessage.Res(R.string.registry_identity_write_warning)
                                    data.pluginLoadFailed -> UserMessage.Res(R.string.msg_plugin_store_uncertain)
                                    else -> null
                                },
                                plugins = data.plugins,
                                activePluginId = active,
                                showOnboarding = !data.onboardingDone,
                                layoutDensity = data.layoutDensity,
                                documentCacheEnabled = data.documentCacheEnabled,
                                relayCacheShared = data.relayCacheShared,
                                searchHistory = data.searchHistory,
                            )
                    }
                    _state.value.let { holder.seed(it.watchedIds, it.favoriteIds, it.favorites + it.history) }
                    pendingFileImport?.let { pending ->
                        pendingFileImport = null
                        if (_state.value.pluginImportText == pending) importPluginFromText()
                    }
                    launch {
                        library.favorites.collect { saved ->
                            _state.update { it.withFavorites(saved) }
                            _state.value.let { holder.seed(holder.watched(), it.favoriteIds, it.favorites) }
                        }
                    }
                    for (kind in MarkKind.entries) launch {
                        MarkSnapshots.forKind(kind).snapshots.collect { marks ->
                            if (kind == MarkKind.Watched) holder.replaceWatched(marks.visible?.active?.keys.orEmpty())
                            _state.update {
                                val next = it.withMarks(kind, marks)
                                if (kind == MarkKind.Watched) next.copy(cards = displayCards(holder.allCards(), next))
                                else next
                            }
                        }
                    }
                    launch { library.downloads.collect { saved -> _state.update { it.withDownloads(saved) } } }
                    launch { library.history.collect { saved -> _state.update { it.withHistory(saved) } } }
                    launch {
                        settingsStore.snapshots.collect {
                            writeMutex.withLock {
                                settingsStore.snapshots.value?.let { latest ->
                                    _state.update { current ->
                                        AppStateTransitions.withPublishedSettings(current, latest) { next ->
                                            displayCards(holder.allCards(), next)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    launch {
                        repo.cachePolicy?.collect { policy ->
                            _state.update { it.copy(documentCacheEnabled = policy.enabled, relayCacheShared = policy.shareRelay) }
                        }
                    }
                    if (active.isNotEmpty()) readCachedHomeOnEntry()
                    sourceRegistry.snapshots.collect {
                        writeMutex.withLock {
                            sourceRegistry.snapshots.value?.let { applyPluginSnapshot(it.plugins) }
                        }
                    }
                },
                onFailure = { e ->
                    if (e is CancellationException) throw e
                    _state.update { it.copy(startup = Startup.Failed, message = null) }
                },
            )
        }
    }

    fun onTab(tab: Tab) {
        val visible = _state.value
        val previous = visible.tab
        if (previous != tab) invalidateListing()
        if (!isPlainHomeReselection(visible, tab)) detailRequests.invalidate()
        _state.update { AppStateTransitions.destinationChanged(it, tab) }
        if (tab == Tab.Home && previous != tab) readCachedHomeOnEntry()
    }

    fun openSearch() {
        if (_state.value.tab != Tab.Home) return
        clearSearch()
    }

    fun clearSearch() {
        invalidateListing()
        detailRequests.invalidate()
        _state.update(AppStateTransitions::searchReset)
    }

    private fun invalidateListing() {
        listingRequests.invalidate()
        thumbnailRequests.invalidate()
        holder.rememberCards(emptyList())
    }

    private val homeRefreshWindow = Any()

    internal fun homeRefreshIntent(displayed: AppState): HomeRefreshIntent? =
        HomeRefreshIntent.capture(homeRefreshWindow, displayed, detailRequests.generation)

    /** Refresh the displayed page and bypass the document cache. */
    internal fun refreshCurrent(displayedTab: Tab, home: HomeRefreshIntent?) {
        val current = _state.value
        if (displayedTab != current.tab || current.detail != null) return
        when (current.tab) {
            Tab.Search -> current.activePlugin?.let { loadPage(it, current.searchPage, bypassCache = true) }
            Tab.Home -> home?.let(::refreshHomeFromGesture)
            else -> Unit
        }
    }

    fun onPluginSelected(id: String) {
        val current = _state.value
        val plugin = current.plugins.firstOrNull { it.manifest.id == id && it.canOpenAsSource() } ?: return
        if (!current.temporary) plugin.bindingIdentity()?.let(layoutPrefsStore::setSelectedSource)
        if (current.activePluginId == id) return
        listingRequests.invalidate()
        thumbnailRequests.invalidate()
        detailRequests.invalidate()
        holder.clearCards()
        _state.update { AppStateTransitions.sourceCleared(it, id) }
        if (_state.value.tab == Tab.Home) readCachedHomeOnEntry()
    }

    /** Local category filter over already-loaded cards; never touches the network. */
    fun onCategorySelected(category: String) {
        _state.update { it.copy(selectedCategory = category) }
    }

    /** Local duration filter only — no refetch, no host check, no capability change. */
    fun onDurationSelected(filter: String) {
        _state.update { it.copy(selectedDuration = filter) }
    }

    fun onFavoriteStatusChanged(id: String, status: String) =
        editMark(MarkKind.Status, MarkChange("set",key = id, value = status))

    fun resolveMark(kind: MarkKind, key: String, action: FavoriteResolution) =
        editMark(kind,MarkChange(action.token,key = key))

    private fun editMark(kind: MarkKind, change: MarkChange) {
        if (_state.value.startup != Startup.Ready) return
        val fallback = if (kind == MarkKind.Watched) R.string.msg_save_watch_failed else R.string.msg_status_merge_failed
        val store = if (kind == MarkKind.Watched) LibraryStore.Watched else LibraryStore.Status
        if (store in _state.value.unavailableLibraries) return toast(UserMessage.Res(fallback))
        writeIo(fallback) { MarkSnapshots.forKind(kind).edit(change) { repo.localMarks(kind,it) } }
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

    /** Passive entry can show compatible content, but neither a miss nor a hit
     * can start document or thumbnail network traffic. */
    private fun readCachedHomeOnEntry() {
        val current = _state.value
        val target = homeRefreshIntent(current) ?: return
        fun stillVisible() = target.matches(homeRefreshWindow, _state.value, detailRequests.generation)
        val page = target.page
        runIo(
            plugin = target.source,
            block = { options -> repo.readCachedHome(target.source, page, options) },
            mayStart = ::stillVisible,
            mayPublish = ::stillVisible,
            errorMessage = R.string.msg_load_failed,
            onSuccess = { result, _ ->
                when (result) {
                    is CachedListing.Loaded -> applyListingPage(result.content, page, fromCacheOnly = true)
                    CachedListing.NotLoaded -> {
                        holder.rememberCards(emptyList())
                        _state.update(AppStateTransitions::listingNotLoaded)
                    }
                }
            },
        )
    }

    internal fun loadHomeContent(home: HomeRefreshIntent?) {
        val can = _state.value.canLoadHomeContent
        Log.d(TAG, "loadHomeContent home=${home != null} canLoadHomeContent=$can plugin=${home?.source?.manifest?.id} tab=${_state.value.tab} availability=${_state.value.listingAvailability} isLoading=${_state.value.isLoading}")
        if (can) home?.let(::refreshHomeFromGesture) else if (home != null) {
            // Host-free: report why the chip tap was ignored.
            val s = _state.value
            val reason = when {
                s.tab != Tab.Home -> "tab=${s.tab}"
                s.isLoading -> "isLoading"
                s.listingAvailability != ListingAvailability.NotLoaded -> "availability=${s.listingAvailability}"
                s.activePlugin?.takeIf { it.canOpenAsSource() } == null -> "no-active-site-source"
                else -> "no-home-endpoint"
            }
            Log.w(TAG, "loadHomeContent ignored ($reason)")
        }
    }

    private fun refreshHomeFromGesture(home: HomeRefreshIntent) {
        Log.d(TAG, "refreshHomeFromGesture source=${home.source.manifest.id} page=${home.page}")
        fun stillVisible() = home.matches(homeRefreshWindow, _state.value, detailRequests.generation)
        if (!stillVisible() || _state.value.isRefreshing) {
            Log.w(TAG, "refreshHomeFromGesture aborted visible=${stillVisible()} isRefreshing=${_state.value.isRefreshing}")
            return
        }
        val generation = listingRequests.generation
        fun stillPending(): Boolean = stillVisible() && listingRequests.isCurrent(generation)

        viewModelScope.launch {
            writeMutex.withLock {
                try {
                    recoverBeforeHomeRefresh(
                        isCurrent = ::stillPending,
                        readRegistry = { withContext(Dispatchers.IO) { sourceRegistry.load() } },
                        publishRegistry = { plugins, stillCurrent ->
                            if (!SourceRegistry.matches(_state.value.plugins, plugins)) {
                                // A replacement installation enters via the passive path.
                                applyPluginSnapshot(plugins)
                                if (stillCurrent) toast(UserMessage.Res(R.string.msg_plugin_store_recovered))
                            }
                        },
                        startRefresh = {
                            loadPage(home.source, home.page, bypassCache = true, mayStart = ::stillVisible, mayPublish = ::stillVisible)
                        },
                    )
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(TAG, "refreshHomeFromGesture recovery failed: ${failureTag(e)}")
                    if (stillPending()) {
                        _state.update { it.copy(message = UserMessage.Res(R.string.msg_plugin_store_uncertain)) }
                    }
                }
            }
        }
    }

    /** Only explicit entry of a query records history; refresh and pagination
     * reuse it without changing the saved order. */
    fun submitSearch(
        query: String,
        recordHistory: Boolean = false,
        expectedSource: InstalledPlugin? = null,
    ) {
        submitSearch(query, recordHistory, expectedSource, reset = false)
    }

    private fun submitSearch(
        query: String,
        recordHistory: Boolean,
        expectedSource: InstalledPlugin?,
        reset: Boolean,
        mayStart: () -> Boolean = { true },
    ): Boolean {
        val submitted = query.trim()
        if (submitted.isEmpty()) return false
        val plugin = _state.value.activePlugin
        if (plugin == null || (expectedSource != null && plugin !== expectedSource) ||
            !HomeShortcuts.canSearch(plugin) || !mayStart()
        ) {
            toast(UserMessage.Res(when {
                expectedSource != null -> R.string.subscription_source_unavailable
                plugin == null -> R.string.msg_no_enabled_plugin
                else -> R.string.home_shortcut_unavailable
            }))
            return false
        }
        if (reset) {
            invalidateListing()
            detailRequests.invalidate()
            _state.update(AppStateTransitions::searchReset)
        } else if (!AppStateTransitions.sameSearch(_state.value, submitted) || _state.value.searchPage != 1) {
            invalidateListing()
        }
        _state.update { AppStateTransitions.searchSubmitted(it, submitted, 1) }
        val epoch = _state.value.sessionEpoch
        if (recordHistory && !_state.value.temporary) {
            write {
                if (_state.value.temporary || _state.value.sessionEpoch != epoch) return@write
                runCatching { searchHistoryStore.record(submitted) }.fold(
                    onSuccess = { updated -> _state.update { it.copy(searchHistory = updated) } },
                    onFailure = { e -> _state.update { it.copy(message = friendlyError(e, R.string.msg_search_history_failed)) } },
                )
            }
        }
        loadPage(plugin, 1, mayStart = mayStart)
        return true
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

    fun nextPage() = turnListingPage(1)

    fun previousPage() = turnListingPage(-1)

    private fun turnListingPage(step: Int) {
        val current = _state.value
        val plugin = current.activePlugin ?: return
        val page = current.listingPageToLoad(step) ?: return
        loadPage(plugin, page)
    }

    private fun loadPage(
        plugin: InstalledPlugin,
        page: Int,
        bypassCache: Boolean = false,
        refreshing: Boolean = bypassCache,
        mayStart: () -> Boolean = { true },
        mayPublish: () -> Boolean = { true },
    ) {
        val current = _state.value
        if (current.tab != Tab.Home && current.tab != Tab.Search) return
        val searching = current.tab == Tab.Search
        if (searching && (current.query.isBlank() || !HomeShortcuts.canSearch(plugin))) return
        Log.d(TAG, "loadPage source=${plugin.manifest.id} searching=$searching page=$page bypassCache=$bypassCache enabled=${plugin.enabled} domainConfirmed=${plugin.domainConfirmed}")
        runIo(
            plugin = plugin,
            block = {
                if (searching) HomeContent(search(plugin, current.query, page, it, bypassCache))
                else loadHome(plugin, page, it, bypassCache)
            },
            errorMessage = if (searching) R.string.msg_search_failed else R.string.msg_load_failed,
            onSuccess = { content, _ -> applyListingPage(content, page) },
            onError = {
                // A failed page turn leaves the displayed page, cards and
                // search outcome intact. A same-page retry can show failure.
                if (searching && current.searchPage == page) {
                    _state.update { it.copy(searchOutcome = SearchOutcome.Failed) }
                }
            },
            refreshing = refreshing,
            mayStart = mayStart,
            mayPublish = mayPublish,
        )
    }

    internal fun openCatalogCard(rendered: AppState, card: Card) {
        if (rendered.activePlugin?.manifest?.site?.catalogDetailV1 == null) {
            openCard(card)
            return
        }
        val target = catalogDetailTarget(rendered, _state.value, card) ?: return
        if (sourceRegistry.snapshots.value?.plugins?.none { it === target.source } != false) return
        loadCardDetail(target, bypassCache = false)
    }

    internal fun playCatalogCard(rendered: AppState, card: Card) {
        val target = catalogPlaybackTarget(rendered, _state.value, card) ?: return
        val source = target.source
        val generation = detailRequests.invalidate()
        fun current(): Boolean {
            val now = _state.value
            return detailRequests.isCurrent(generation) &&
                catalogPlaybackTarget(rendered, now, card)?.source === source &&
                sourceRegistry.snapshots.value?.plugins?.any { it === source } == true &&
                !BlockedContent(now.settings).matches(card.title, card.badges, card.author)
        }
        if (!current()) return
        runIo(
            plugin = source,
            lane = DocumentLane.Detail,
            block = { loadDetail(source, card.id, it) },
            prepareMedia = { playbackAuthorization(source) },
            mayStart = ::current,
            mayPublish = ::current,
            errorMessage = R.string.msg_detail_failed,
            onSuccess = { detail, media ->
                if (!current()) return@runIo
                val settings = _state.value.settings
                if (BlockedContent(settings).matches(detail.title, detail.tags, detail.author)) {
                    toast(UserMessage.Res(R.string.content_blocked))
                    return@runIo
                }
                val chosen = detail.sources.minByOrNull { kotlin.math.abs(it.quality.toLong() - settings.quality) }
                if (media == null || chosen == null ||
                    !publishPlayback(source, detail, card.id, chosen.url, detail.title, media) {
                        AppStateTransitions.detailResolved(
                            AppStateTransitions.detailOpened(it, detail, card.id)
                                .copy(catalogPlayback = true),
                            detail,
                        )
                    }
                ) {
                    toast(UserMessage.Res(R.string.msg_no_media_host_stream))
                } else {
                    holder.rememberCard(card)
                    persistHistory(card)
                }
            },
            onError = { if (current()) toast(friendlyError(it, R.string.msg_detail_failed)) },
        )
    }

    fun openCard(card: Card) {
        val current = _state.value
        val source = CardSource.resolve(card, current.plugins)
            ?: return toast(UserMessage.Res(R.string.saved_source_unavailable))
        if (current.activePluginId != source.manifest.id) {
            listingRequests.invalidate()
            thumbnailRequests.invalidate()
            detailRequests.invalidate()
            holder.clearCards()
            holder.seed(holder.watched(), holder.favorites(), current.favorites + current.history)
            _state.update { AppStateTransitions.sourceCleared(it, source.manifest.id) }
        }
        loadCardDetail(DetailLoadTarget(source, card), bypassCache = false)
    }

    fun retryDetail(failure: DetailLoadFailure) {
        val current = _state.value
        val target = failure.retryTarget ?: return
        if (current.detailFailure !== failure || current.detailLoading ||
            current.activePlugin !== target.source || current.detailOriginId != target.card.id
        ) return
        loadCardDetail(target, bypassCache = true, parents = current.previousDetails)
    }

    private fun loadCardDetail(target: DetailLoadTarget, bypassCache: Boolean, parents: List<DetailLoadTarget> = emptyList()) {
        val (plugin, card) = target
        val current = _state.value
        if (current.detailLoading && current.activePlugin === plugin && current.detailOriginId == card.id) return
        fun blocked(settings: Settings) =
            BlockedContent(settings).matches(card.title, card.badges, card.author)
        if (blocked(_state.value.settings)) {
            if (bypassCache) _state.update {
                AppStateTransitions.detailFailed(it, DetailLoadFailure(UserMessage.Res(R.string.content_blocked)))
            } else toast(UserMessage.Res(R.string.content_blocked))
            return
        }
        val id = card.id
        val token = detailRequests.invalidate()
        val placeholder = Detail(id = id, title = card.title, poster = card.thumb)
        _state.update { AppStateTransitions.detailOpened(it, placeholder, id).copy(previousDetails = parents, catalogDetailPage = target.catalogPage) }
        if (plugin.manifest.site?.endpoints?.containsKey("detail") != true) {
            _state.update {
                AppStateTransitions.detailFailed(it, DetailLoadFailure(UserMessage.Res(R.string.detail_endpoint_unavailable)))
            }
            return
        }
        fun isCurrent() = detailRequests.isCurrent(token) && _state.value.activePlugin === plugin &&
            _state.value.detail === placeholder && _state.value.detailLoading
        runIo(
            plugin = plugin,
            block = { loadDetail(plugin, id, it, bypassCache) },
            mayStart = { isCurrent() && !blocked(_state.value.settings) },
            errorMessage = R.string.msg_detail_failed,
            onSuccess = { detail, _ ->
                if (!isCurrent()) return@runIo
                val settings = _state.value.settings
                if (blocked(settings) || BlockedContent(settings).matches(detail.title, detail.tags, detail.author)) {
                    closeDetail()
                    toast(UserMessage.Res(R.string.content_blocked))
                    return@runIo
                }
                holder.rememberCard(card)
                _state.update { AppStateTransitions.detailResolved(it, detail) }
                persistHistory(card)
            },
            onError = { e ->
                if (!isCurrent()) return@runIo
                val failure = when {
                    blocked(_state.value.settings) -> DetailLoadFailure(UserMessage.Res(R.string.content_blocked))
                    e is DocumentRequestDenied -> DetailLoadFailure(UserMessage.Res(R.string.saved_source_unavailable))
                    else -> DetailLoadFailure(friendlyError(e, R.string.msg_detail_failed), target)
                }
                _state.update { AppStateTransitions.detailFailed(it, failure) }
            },
            lane = DocumentLane.Detail,
        )
    }

    fun selectEpisode(expectedDetail: Detail, episodeId: String, fromPlayer: Boolean, kind: ReferenceKind = ReferenceKind.Episode, onFinished: (Boolean) -> Unit = {}) =
        selectEpisode(expectedDetail, episodeId, fromPlayer, kind, null, {}, onFinished)

    internal fun selectPlayerReference(
        expectedDetail: Detail,
        episodeId: String,
        kind: ReferenceKind,
        action: PlayerPlaybackAction,
        onAccepted: () -> Unit,
        onFinished: (Boolean) -> Unit = {},
    ) {
        selectEpisode(expectedDetail, episodeId, true, kind, action, onAccepted, onFinished)
    }

    internal fun playRelatedWork(
        source: InstalledPlugin,
        parent: Detail,
        card: Card,
        action: PlayerPlaybackAction,
        eligible: () -> Boolean,
        onAccepted: () -> Unit,
    ) {
        selectEpisode(parent, card.id, true, ReferenceKind.Recommendation, action, onAccepted, {}, related = {
            val now = _state.value
            com.ygsandbox.secureclient.domain.model.ContentReference(card.id, card.title).takeIf {
                eligible() && now.activePlugin === source &&
                    !BlockedContent(now.settings).matches(card.title, card.badges, card.author)
            }
        })
    }

    internal fun <T> loadRelatedProfile(
        source: InstalledPlugin,
        parent: Detail,
        action: PlayerPlaybackAction,
        requests: WindowRequest,
        load: (FetchOptions) -> T,
        onResult: (T?) -> Unit,
    ): Boolean {
        val epoch = _state.value.sessionEpoch
        val generation = requests.invalidate()
        fun current(): Boolean {
            val now = _state.value
            return requests.isCurrent(generation) && now.sessionEpoch == epoch &&
                now.activePlugin === source && action.isCurrent(now, parent) && !now.detailLoading &&
                !BlockedContent(now.settings).matches(parent.title, parent.tags, parent.author)
        }
        if (!current()) return false
        val job = runIo(
            plugin = source,
            lane = DocumentLane.Detail,
            independentRequest = requests,
            // The pilot never writes documents from the transient panel to disk.
            block = { load(it.copy(temporary = true)) },
            errorMessage = R.string.msg_detail_failed,
            mayStart = ::current,
            mayPublish = ::current,
            onSuccess = { value, _ -> onResult(value) },
            onError = { onResult(null) },
            onDiscard = { if (requests.isCurrent(generation)) onResult(null) },
        )
        requests.track(generation, job)
        return true
    }

    internal fun relatedListing(source: InstalledPlugin, id: String, options: FetchOptions): List<Card> =
        repo.fetchListing(source, "related", id, 1, options, false)

    internal fun relatedDetail(source: InstalledPlugin, id: String, options: FetchOptions): Detail =
        loadDetail(source, id, options)

    private fun selectEpisode(
        expectedDetail: Detail,
        episodeId: String,
        fromPlayer: Boolean,
        kind: ReferenceKind,
        playerAction: PlayerPlaybackAction?,
        onAccepted: () -> Unit,
        onFinished: (Boolean) -> Unit,
        related: (() -> com.ygsandbox.secureclient.domain.model.ContentReference?)? = null,
    ) {
        val current = _state.value
        val plugin = current.activePlugin ?: return onFinished(false)
        if (playerAction != null && (current.pendingPlayer != null || !playerAction.isCurrent(current, expectedDetail))) {
            return onFinished(false)
        }
        if (current.detail !== expectedDetail || current.detailLoading || current.episodeLoading ||
            current.detailOriginId.isBlank() || current.detailOriginId == episodeId
        ) return onFinished(false)
        fun resolve(settings: Settings) = if (related != null) related()
            else EpisodeSelection.resolve(plugin, expectedDetail, settings, episodeId, kind, current.detailOriginId)
        val episode = resolve(current.settings) ?: return onFinished(false)
        if (playerAction != null) {
            // Linearize queue mutation against revocation. Release the grant
            // monitor before dispatching work that can acquire registry locks.
            if (!playerAction.authorization.publishIfCurrent(onAccepted)) return onFinished(false)
        }
        val token = detailRequests.invalidate()
        _state.update { it.copy(episodeLoading = true) }
        fun ownsSelection(state: AppState): Boolean = detailRequests.isCurrent(token) && state.detail === expectedDetail &&
            state.activePlugin === plugin && state.episodeLoading
        fun isCurrent() = _state.value.let { state ->
            ownsSelection(state) && playerAction?.isCurrent(state, expectedDetail) != false
        }
        // A stale window target can lose permission without navigating this
        // detail. Clear only its own loading indicator if it still owns it.
        fun clearStaleLoading() =
            _state.update { if (ownsSelection(it)) it.copy(episodeLoading = false) else it }
        runIo(
            plugin = plugin,
            mayStart = {
                isCurrent() && resolve(_state.value.settings) == episode
            },
            block = { loadDetail(plugin, episode.id, if (related == null) it else it.copy(temporary = true)) },
            errorMessage = R.string.msg_detail_failed,
            prepareMedia = if (fromPlayer) {
                { if (isCurrent()) playbackAuthorization(plugin) else null }
            } else null,
            onSuccess = { detail, mediaAuthorization ->
                if (!isCurrent()) {
                    clearStaleLoading()
                    return@runIo
                }
                val settings = _state.value.settings
                if (resolve(settings) != episode ||
                    BlockedContent(settings).matches(detail.title, detail.tags, detail.author)
                ) {
                    _state.update { it.copy(episodeLoading = false) }
                    onFinished(false)
                    toast(UserMessage.Res(R.string.content_blocked))
                    return@runIo
                }
                // A per-episode response may omit the series list. Keep the
                // same validated list for this explicit navigation chain.
                val resolved = EpisodeSelection.carryEpisodes(plugin, _state.value.activePlugin, expectedDetail, detail, kind)
                if (fromPlayer) {
                    val media = EpisodeSelection.preferredSource(resolved, settings.quality)
                    val opened = media != null && mediaAuthorization != null &&
                        publishPlayback(plugin, resolved, episode.id, media.url, resolved.title, mediaAuthorization)
                    if (!isCurrent()) {
                        clearStaleLoading()
                        return@runIo
                    }
                    if (!opened) {
                        _state.update { it.copy(episodeLoading = false) }
                        onFinished(false)
                        toast(UserMessage.Res(R.string.episode_play_unavailable))
                        return@runIo
                    }
                }
                val card = Card(
                    id = episode.id,
                    title = resolved.title,
                    thumb = resolved.poster,
                    badges = resolved.tags,
                    author = resolved.author,
                    sourceId = plugin.manifest.id,
                    sourceChecksum = plugin.checksum,
                )
                holder.rememberCard(card)
                _state.update {
                    val previous = if (kind == ReferenceKind.Recommendation && !fromPlayer)
                        (it.previousDetails + DetailLoadTarget(plugin, Card(id = current.detailOriginId, title = expectedDetail.title,
                            thumb = expectedDetail.poster, badges = expectedDetail.tags, author = expectedDetail.author,
                            sourceId = plugin.manifest.id, sourceChecksum = plugin.checksum),
                            catalogPage = current.catalogDetailPage)).takeLast(16)
                    else it.previousDetails
                    AppStateTransitions.detailResolved(it.copy(detailOriginId = episode.id, previousDetails = previous), resolved)
                }
                onFinished(true)
                persistHistory(card)
            },
            onError = { error ->
                if (isCurrent()) {
                    _state.update { it.copy(episodeLoading = false) }
                    onFinished(false)
                    toast(friendlyError(error, R.string.msg_detail_failed))
                } else {
                    clearStaleLoading()
                }
            },
            lane = DocumentLane.Detail,
        )
    }

    private fun persistHistory(card: Card) {
        val captured = _state.value
        if (captured.temporary) return
        writeIo(R.string.msg_save_history_failed) {
            LibrarySnapshots.process.appendHistory(
                card, { repo.loadCards("history") },
                mayWrite = {
                    val now = _state.value
                    now.sessionEpoch == captured.sessionEpoch && !now.temporary
                },
            ) { repo.saveCards("history", it) }
        }
    }

    fun cancelEpisodeSelection() {
        if (_state.value.episodeLoading) detailRequests.invalidate()
        _state.update { it.copy(episodeLoading = false, pendingPlayer = null) }
    }

    fun backFromDetail() {
        val state = _state.value
        val target = state.previousDetails.lastOrNull()
        closeDetail()
        if (target != null && _state.value.activePlugin === target.source) loadCardDetail(target, false, state.previousDetails.dropLast(1))
    }

    suspend fun recommendationImage(
        detail: Detail, id: String, mayContinue: () -> Boolean = { true },
    ): String? {
        val plugin = _state.value.activePlugin ?: return null
        fun row() = _state.value.let { state ->
            val effective = settingsStore.snapshots.value ?: return@let null
            if (!mayContinue() || state.detail !== detail || state.activePlugin !== plugin || state.temporary || !effective.showImages || state.detailOriginId == id) null
            else EpisodeSelection.resolve(plugin, detail, effective, id, ReferenceKind.Recommendation, state.detailOriginId)
        }
        val reference = row() ?: return null
        return fetchDetailImage(plugin, reference.thumb) { row() == reference }
    }

    suspend fun detailPoster(detail: Detail): String? {
        val plugin = _state.value.activePlugin ?: return null
        return fetchDetailImage(plugin, detail.poster) {
            val settings = settingsStore.snapshots.value
            _state.value.detail === detail && settings != null &&
                !BlockedContent(settings).matches(detail.title, detail.tags, detail.author)
        }
    }

    private suspend fun fetchDetailImage(plugin: InstalledPlugin, url: String, mayStart: () -> Boolean): String? {
        if (url.isBlank()) return null
        fun current(): Boolean {
            val state = _state.value
            return state.activePlugin === plugin && !state.temporary && settingsStore.snapshots.value?.showImages == true && mayStart()
        }
        val authorization = issueThumbnailAuthorization(plugin, ::current) ?: return null
        val path = withContext(thumbnailIo) {
            try { if (current() && authorization.isCurrent) repo.fetchThumbnail(url, authorization) else null }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
        }
        return path.takeIf { authorization.isCurrent && current() }
    }

    fun closeDetail() {
        detailRequests.invalidate()
        _state.update { AppStateTransitions.detailClosed(it) }
    }

    fun onFavoriteCard(card: Card) {
        if (_state.value.startup != Startup.Ready) return
        holder.rememberCard(card)
        persistFavorite(card)
    }

    fun onFavorite(sourceId: String, cardId: String) {
        if (_state.value.startup != Startup.Ready) return
        val id = MediaIdentity.favoriteKey(sourceId, cardId)
        val state = _state.value
        val card = holder.card(id)?.takeIf { it.sourceId == sourceId && it.id == cardId } ?: state.favorites.firstOrNull { it.sourceId == sourceId && it.id == cardId } ?: return
        persistFavorite(card)
    }

    fun resolveFavorite(key: String, action: FavoriteResolution) {
        if (_state.value.startup != Startup.Ready) return
        if (LibraryStore.Favorites in _state.value.unavailableLibraries) return toast(UserMessage.Res(R.string.msg_save_favorites_failed))
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                LibrarySnapshots.process.resolve(key, action, repo::favorites, repo::resolveFavorite)
            }
            if (result != null && !result.confirmed) toast(UserMessage.Res(R.string.msg_save_favorites_failed))
        }
    }

    fun removeUnavailableFavorites(missing: List<String>, unresolved: List<String>) {
        if (_state.value.startup != Startup.Ready) return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                LibrarySnapshots.process.removeUnavailableFavorites(repo::favorites) {
                    repo.removeUnavailableFavorites(missing, unresolved)
                }
            }
            if (!result.confirmed) toast(UserMessage.Res(R.string.msg_save_favorites_failed))
        }
    }

    internal suspend fun previewFavoriteBulkRecovery(scope: FavoriteRecoveryScope): FavoriteRecoveryPreview? {
        if (_state.value.startup != Startup.Ready || LibraryStore.Favorites in _state.value.unavailableLibraries) return null
        return withContext(Dispatchers.IO) {
            try {
                repo.previewFavoriteBulkRecovery(scope)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    internal fun applyFavoriteBulkRecovery(scope: FavoriteRecoveryScope, snapshot: String) {
        if (_state.value.startup != Startup.Ready || LibraryStore.Favorites in _state.value.unavailableLibraries) return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                LibrarySnapshots.process.removeUnavailableFavorites(repo::favorites) {
                    repo.applyFavoriteBulkRecovery(scope, snapshot)
                }
            }
            if (!result.confirmed) toast(UserMessage.Res(R.string.favorite_bulk_changed))
        }
    }

    private fun persistFavorite(card: Card) {
        val id = MediaIdentity.favoriteKey(card)
        viewModelScope.launch {
            writeMutex.withLock {
                val current = _state.value
                if (current.startup != Startup.Ready) return@withLock
                val result = withContext(Dispatchers.IO) {
                    LibrarySnapshots.process.toggleFavorite(card, repo::favorites, repo::setFavorite)
                }
                toast(UserMessage.Res(when {
                    !result.confirmed -> R.string.msg_save_favorites_failed
                    result.visible?.ids?.contains(id) == true -> R.string.msg_saved_favorites
                    else -> R.string.msg_removed_favorites
                }))
            }
        }
    }

    fun onWatched(sourceId: String, cardId: String, watchedFlag: Boolean) =
        editMark(MarkKind.Watched, MarkChange("set", key = MediaIdentity.favoriteKey(sourceId,cardId),
            value = if (watchedFlag) "1" else ""))


    fun onThemeModeChanged(mode: String) = persistSettings { it.copy(themeMode = mode) }

    fun onPaletteChanged(palette: String) = persistSettings { it.copy(palette = palette) }

    fun onEyeComfortChanged(value: Boolean) = persistSettings { it.copy(eyeComfort = value) }

    fun onShowImagesChanged(value: Boolean) {
        persistSettings(
            update = { it.copy(showImages = value) },
            afterSave = { if (!value) repo.clearThumbnails() },
        ) {
            if (!value) {
                thumbnailRequests.invalidate()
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
    fun setTemporarySession(value: Boolean) {
        write {
            val before = _state.value
            if (before.tab != Tab.Settings || before.temporary == value) return@write
            // Closing the old issuer waits for writes that already held a native
            // permit. This window's new requests receive a different signal.
            downloadAuthorizations.close()
            withContext(Dispatchers.Main) {
                downloadAuthorizations = thumbnailAuthorizations()
                invalidateListing()
                holder.clearCards()
                detailRequests.invalidate()
                _state.update { state ->
                    AppStateTransitions.sourceCleared(state,state.activePluginId).copy(
                        temporary=value, sessionEpoch=state.sessionEpoch+1)
                }
                if (_state.value.tab == Tab.Home && _state.value.activePlugin != null) readCachedHomeOnEntry()
            }
        }
    }

    fun onDocumentCacheChanged(value: Boolean) {
        write {
            runCatching { repo.setDocumentCacheEnabled(value) }.fold(
                onSuccess = {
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
            thumbnailRequests.invalidate()
        }
    }

    fun subscribe(kind: String, name: String) {
        val source = _state.value.activePlugin
        persistSettings { settings ->
            if (source == null || _state.value.activePlugin !== source || _state.value.plugins.none { it === source }) return@persistSettings null
            val updated = Subscriptions.add(settings.subscriptions, source, kind, name)
            if (updated == settings.subscriptions) null else settings.copy(subscriptions = updated)
        }
    }

    /** The confirmation displays this exact installation and its network hosts. */
    fun rebindSubscription(subscription: Subscription, confirmed: InstalledPlugin) = persistSettings { settings ->
        if (_state.value.plugins.none { it === confirmed } ||
            Subscriptions.candidate(subscription, _state.value.plugins) !== confirmed) return@persistSettings null
        val updated = Subscriptions.rebind(settings.subscriptions, subscription, confirmed)
        if (updated == settings.subscriptions) null else settings.copy(subscriptions = updated)
    }

    fun removeSubscription(subscription: Subscription) = persistSettings { settings ->
        settings.copy(subscriptions = settings.subscriptions.filterNot { it == subscription })
    }

    /** A subscription does not select a new host or start a background task. */
    fun openSubscription(subscription: Subscription) {
        if (subscription !in _state.value.settings.subscriptions) return
        val plugin = Subscriptions.source(subscription, _state.value.plugins)
            ?: return toast(UserMessage.Res(R.string.subscription_source_unavailable))
        invalidateListing()
        detailRequests.invalidate()
        _state.update { current ->
            val selected = if (current.activePluginId == plugin.manifest.id) current
                else AppStateTransitions.sourceCleared(current, plugin.manifest.id)
            AppStateTransitions.searchReset(selected)
        }
        submitSearch(subscription.name, expectedSource = plugin)
    }

    /** A shortcut is revalidated against both current manifests on every tap. */
    fun openHomeShortcut(id: String, checksum: String, sourceId: String, sourceChecksum: String) {
        val current = _state.value
        val source = current.activePlugin
        val shortcut = HomeShortcuts.resolve(current.plugins, id, checksum, source, sourceId, sourceChecksum)
        if (shortcut == null) {
            return toast(UserMessage.Res(R.string.home_shortcut_unavailable))
        }
        searchMetadata(shortcut.query, source)
    }

    fun searchPlaybackRelated(
        source: InstalledPlugin,
        authorization: DownloadAuthorization,
        detailOriginId: String,
        title: String,
    ): Boolean {
        val state = _state.value
        val plugin = state.activePlugin
        if (plugin == null || state.detail == null || state.detailOriginId != detailOriginId ||
            !PlaybackRelatedSearch.isAllowed(plugin, source, authorization)
        ) {
            toast(UserMessage.Res(R.string.subscription_source_unavailable))
            return false
        }

        // Recheck the original lease while queued and immediately before I/O.
        // The normal search path also acquires a current document permit for
        // this exact registry object, never the next source with the same ID.
        return submitSearch(title, recordHistory = false, expectedSource = plugin, reset = true,
            mayStart = { authorization.isCurrent })
    }

    internal fun loadMetadataWorks(
        source: InstalledPlugin,
        detail: Detail,
        lookup: com.ygsandbox.secureclient.domain.model.MetadataLookup,
        requests: WindowRequest,
        onResult: (List<Card>?) -> Unit,
    ): kotlinx.coroutines.Job? {
        val endpoint = lookup.resolve(source.manifest.site, detail) ?: return null
        val epoch = _state.value.sessionEpoch
        val generation = requests.invalidate()
        fun current(): Boolean {
            val now = _state.value
            return requests.isCurrent(generation) && now.activePlugin === source && now.detail === detail &&
                now.sessionEpoch == epoch && !now.detailLoading &&
                !BlockedContent(now.settings).matches(detail.title, detail.tags, detail.author)
        }
        if (!current()) return null
        return runIo(
            plugin = source,
            lane = DocumentLane.Detail,
            independentRequest = requests,
            block = { repo.fetchListing(source, endpoint, lookup.value, 1, it, false) },
            errorMessage = R.string.msg_search_failed,
            mayStart = ::current,
            mayPublish = ::current,
            onSuccess = { cards, _ -> onResult(cards.map {
                it.copy(sourceId = source.manifest.id, sourceChecksum = source.checksum)
            }) },
            onError = { onResult(null) },
            onDiscard = { if (requests.isCurrent(generation)) onResult(null) },
        )
    }

    internal fun openMetadataWork(source: InstalledPlugin, parent: Detail, card: Card, beforeOpen: () -> Unit = {}) {
        val now = _state.value
        if (now.activePlugin !== source || now.detail !== parent || now.detailLoading ||
            source.manifest.site?.endpoints?.containsKey("detail") != true ||
            card.sourceId != source.manifest.id || card.sourceChecksum != source.checksum ||
            now.detailOriginId.isBlank() || card.id == now.detailOriginId ||
            BlockedContent(now.settings).matches(parent.title, parent.tags, parent.author) ||
            BlockedContent(now.settings).matches(card.title, card.badges, card.author)
        ) return
        val origin = Card(id = now.detailOriginId, title = parent.title, thumb = parent.poster,
            badges = parent.tags, author = parent.author,
            sourceId = source.manifest.id, sourceChecksum = source.checksum)
        beforeOpen()
        loadCardDetail(DetailLoadTarget(source, card), false,
            (now.previousDetails + DetailLoadTarget(source, origin,
                catalogPage = now.catalogDetailPage)).takeLast(16))
    }

    fun searchMetadata(name: String) = searchMetadata(name, _state.value.activePlugin)

    private fun searchMetadata(name: String, plugin: InstalledPlugin?) {
        if (plugin == null) return toast(UserMessage.Res(R.string.subscription_source_unavailable))
        submitSearch(name, recordHistory = false, expectedSource = plugin, reset = true)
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
            thumbnailRequests.invalidate()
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

    fun onRelayHttpsOnlyChanged(value: Boolean) = persistSettings(
        update = { it.copy(relayHttpsOnly = value) },
        confirmTransport = true,
    )

    fun onBridgeUrlChanged(value: String) {
        val relay = value.trim()
        // Every edit (including clearing) invalidates earlier validations. A
        // slow callback from a relay the user already replaced or cleared must
        // not repopulate the saved URL and re-enable a network path.
        val generation = ++bridgeValidationGeneration
        persistSettings(
            update = { settings ->
                if (generation != bridgeValidationGeneration) null
                else {
                    val url = if (relay.isEmpty()) "" else repo.validateBridgeUrl(relay, settings.relayHttpsOnly)
                    if (generation == bridgeValidationGeneration) settings.copy(bridgeUrl = url) else null
                }
            },
            fallback = R.string.msg_invalid_relay,
            confirmTransport = true,
            shouldReportError = { generation == bridgeValidationGeneration },
        )
    }

    fun onConnectionModeChanged(mode: String) {
        val value = if (mode in setOf("direct", "relay", "auto")) mode else "direct"
        persistSettings(update = { it.copy(connectionMode = value) }, confirmTransport = true)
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
        if (_state.value.startup == Startup.Ready) importPluginFromText() else pendingFileImport = text
    }

    fun onImportFileError() = _state.update { it.copy(message = UserMessage.Res(R.string.msg_read_file_failed)) }

    fun importPluginFromText() {
        val raw = _state.value.pluginImportText
        if (raw.isBlank()) return toast(UserMessage.Res(R.string.msg_paste_manifest))
        writePluginStore {
            _state.update { it.copy(isLoading = true, message = null) }
            val result = runCatching {
                val previous = _state.value.plugins
                val outcome = PluginImport.install(previous, importPlugin(raw))
                if (outcome is PluginImportResult.Installed &&
                    !commitPlugins(previous, outcome.plugins, R.string.msg_import_failed)) {
                    _state.update { it.copy(isLoading = false) }
                    return@writePluginStore
                }
                outcome
            }
            result.fold(
                onSuccess = { outcome ->
                    when (outcome) {
                        is PluginImportResult.Installed -> _state.update {
                            it.copy(plugins = outcome.plugins, pluginRevision = it.pluginRevision + 1, pluginImportText = "", isLoading = false,
                                message = UserMessage.Res(R.string.msg_imported_confirm_domains))
                        }
                        PluginImportResult.AlreadyInstalled -> _state.update {
                            it.copy(pluginImportText = "", isLoading = false,
                                message = UserMessage.Res(R.string.msg_plugin_already_installed))
                        }
                        is PluginImportResult.Replacement -> _state.update {
                            it.copy(pendingReimport = outcome, isLoading = false,
                                message = UserMessage.Res(R.string.msg_duplicate_source_id))
                        }
                    }
                },
                onFailure = { e ->
                    _state.update {
                        if (e is CancellationException) throw e
                        val diagnostic = (e as? com.ygsandbox.secureclient.core.NativeBridge.CoreException)?.manifestPath
                        val message = if (diagnostic != null) UserMessage.Res(R.string.msg_manifest_rejected,
                            listOf((e as com.ygsandbox.secureclient.core.NativeBridge.CoreException).code ?: "invalid_manifest", diagnostic)) else friendlyError(e, R.string.msg_import_failed)
                        it.copy(isLoading = false, message = message)
                    }
                },
            )
        }
    }

    fun confirmReimport(pending: PluginImportResult.Replacement) {
        writePluginStore {
            val current = _state.value
            if (current.pendingReimport !== pending) return@writePluginStore
            val plugins = pending.confirmedPlugins(current.plugins) ?: run {
                _state.update { it.copy(pendingReimport = null) }
                toast(UserMessage.Res(R.string.msg_plugin_instance_changed))
                return@writePluginStore
            }
            if (!commitPlugins(current.plugins, plugins, R.string.msg_replace_failed)) return@writePluginStore
            withContext(Dispatchers.Main) {
                applyPluginSnapshot(plugins)
                _state.update { it.copy(pendingReimport = null, message = UserMessage.Res(R.string.msg_source_replaced)) }
            }
        }
    }

    fun dismissReimport() = _state.update { it.copy(pendingReimport = null) }

    fun confirmPluginDomain(plugin: InstalledPlugin) {
        val domains = (plugin.manifest.site?.domains.orEmpty() + plugin.manifest.site?.mediaHosts.orEmpty()).distinct()
        val isFeature = plugin.manifest.kind.name == "Feature"
        if (domains.isEmpty() && !isFeature) return
        writePluginStore {
            val previous = _state.value.plugins
            if (previous.none { it === plugin }) {
                toast(UserMessage.Res(R.string.msg_plugin_instance_changed))
                return@writePluginStore
            }
            if (plugin.enabled && plugin.domainConfirmed) return@writePluginStore
            val plugins = previous.map { if (it === plugin) it.copy(domainConfirmed = true, enabled = true) else it }
            if (!commitPlugins(previous, plugins, R.string.msg_confirm_failed)) return@writePluginStore
            withContext(Dispatchers.Main) {
                applyPluginSnapshot(plugins)
                _state.update {
                    it.copy(message = if (isFeature) UserMessage.Res(R.string.msg_feature_enabled)
                        else UserMessage.Res(R.string.msg_domains_confirmed, listOf(domains.joinToString(", "))))
                }
            }
        }
    }

    private fun writePluginStore(block: suspend () -> Unit) = write {
        val plugins = try {
            sourceRegistry.load()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            toast(UserMessage.Res(R.string.msg_plugin_store_uncertain))
            return@write
        }
        if (!SourceRegistry.matches(_state.value.plugins, plugins)) {
            withContext(Dispatchers.Main) { applyPluginSnapshot(plugins) }
            toast(UserMessage.Res(R.string.msg_plugin_store_recovered))
            return@write
        }
        block()
    }

    private suspend fun commitPlugins(previous: List<InstalledPlugin>, next: List<InstalledPlugin>, @StringRes error: Int): Boolean =
        try {
            sourceRegistry.commit(previous, next)
            true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val actual = try {
                sourceRegistry.load()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null // Keep the registry uncertain and its authorizations revoked.
            }
            withContext(Dispatchers.Main) {
                actual?.let { applyPluginSnapshot(it) }
                _state.update { it.copy(pendingReimport = null, message = friendlyError(e, error)) }
            }
            false
        }

    /** Use the same publication path on commit, recovery and changes from another Activity. */
    private fun applyPluginSnapshot(plugins: List<InstalledPlugin>, reloadHome: Boolean = true) {
        val previous = _state.value
        if (SourceRegistry.matches(previous.plugins, plugins)) return
        val active = previous.activePlugin
        val next = plugins.firstOrNull { it === active }
            ?: plugins.firstOrNull { it.enabled && it.domainConfirmed && it.manifest.kind.name == "Site" }
        val activeChanged = active !== next || (active == null && previous.activePluginId.isNotEmpty())
        if (activeChanged) {
            listingRequests.invalidate()
            thumbnailRequests.invalidate()
            holder.clearCards()
            detailRequests.invalidate()
        }
        _state.update {
            val base = if (activeChanged) AppStateTransitions.sourceCleared(it, next?.manifest?.id.orEmpty()) else it
            base.copy(plugins = plugins, pluginRevision = it.pluginRevision + 1)
        }
        if (activeChanged && reloadHome && next != null && _state.value.tab == Tab.Home) readCachedHomeOnEntry()
        else if (!activeChanged) applyFeatureToShownCards()
    }

    fun pauseVisualPack(pack: InstalledPlugin, pause: Boolean) =
        persistSettings { settings -> _state.value.pauseVisual(settings, pack, pause) }

    fun configurePack(pack: InstalledPlugin, source: InstalledPlugin?, option: String, remove: Boolean) {
        persistSettings(update = { settings -> _state.value.updatedPackBindings(settings, pack, source, option, remove) },
            onCommitted = { if (pack.manifest.kind == PluginKind.Feature) applyFeatureToShownCards() })
    }

    private fun applyFeatureToShownCards() {
        _state.update { current -> current.copy(cards = displayCards(holder.allCards(), current)) }
    }

    fun removePlugin(candidate: InstalledPlugin) {
        writePluginStore {
            val previous = _state.value.plugins
            if (previous.none { it === candidate }) {
                toast(UserMessage.Res(R.string.msg_plugin_instance_changed))
                return@writePluginStore
            }
            val plugins = previous.filterNot { it === candidate }
            if (!commitPlugins(previous, plugins, R.string.msg_remove_source_failed)) return@writePluginStore
            withContext(Dispatchers.Main) {
                applyPluginSnapshot(plugins)
                _state.update { it.copy(message = UserMessage.Res(R.string.msg_plugin_removed)) }
            }
        }
    }

    /** Toggle a feature plugin on/off. Local-only, no domain confirmation. */
    fun toggleFeature(plugin: InstalledPlugin) {
        writePluginStore {
            val previous = _state.value.plugins
            if (previous.none { it === plugin }) {
                toast(UserMessage.Res(R.string.msg_plugin_instance_changed))
                return@writePluginStore
            }
            if (plugin.manifest.kind.name != "Feature") return@writePluginStore
            val plugins = previous.map { if (it === plugin) it.copy(enabled = !it.enabled, domainConfirmed = true) else it }
            if (!commitPlugins(previous, plugins, R.string.msg_save_source_failed)) return@writePluginStore
            withContext(Dispatchers.Main) { applyPluginSnapshot(plugins) }
        }
    }

    fun playSource(url: String, title: String) {
        // Playback is restricted to the media hosts the user confirmed. The
        // core re-checks this allowlist on every range request; ExoPlayer never
        // opens a socket or follows a redirect on its own.
        val current = _state.value
        if (current.episodeLoading) return
        val allowed = resolveAllowedHosts(current.activePlugin)
        if (allowed.isEmpty()) {
            toast(UserMessage.Res(R.string.msg_no_media_host_stream))
            return
        }
        val source = current.activePlugin ?: return
        if (!source.enabled || !source.domainConfirmed || current.detail?.sources?.none { it.url == url } != false) {
            toast(UserMessage.Res(R.string.msg_no_media_host_stream))
            return
        }
        viewModelScope.launch {
            writeMutex.withLock {
                val latest = _state.value
                if (latest.activePlugin !== source || latest.detail !== current.detail || latest.episodeLoading) return@withLock
                val detail = latest.detail ?: return@withLock
                fun isCurrent() = _state.value.let {
                    it.activePlugin === source && it.detail === detail && !it.episodeLoading
                }
                val opened = emitPlayback(source, detail, latest.detailOriginId, url, title, ::isCurrent)
                if (!opened && isCurrent()) toast(UserMessage.Res(R.string.saved_source_unavailable))
            }
        }
    }

    // Caller holds writeMutex: the native grant and the navigation snapshot
    // must refer to the same installation.
    private suspend fun emitPlayback(
        source: InstalledPlugin,
        detail: Detail,
        id: String,
        url: String,
        title: String,
        isCurrent: () -> Boolean,
    ): Boolean {
        val authorization = playbackAuthorization(source) ?: return false
        if (!isCurrent()) return false
        return publishPlayback(source, detail, id, url, title, authorization)
    }

    private suspend fun playbackAuthorization(source: InstalledPlugin): DownloadAuthorization? {
        val hosts = resolveAllowedHosts(source)
        if (hosts.isEmpty()) return null
        return sourceRegistry.issue(downloadAuthorizations, source, hosts, media = true)
    }

    private fun publishPlayback(
        source: InstalledPlugin,
        detail: Detail,
        id: String,
        url: String,
        title: String,
        authorization: DownloadAuthorization,
        stateForPlayback: (AppState) -> AppState = { it },
    ): Boolean {
        if (detail.sources.none { it.url == url }) return false
        val identity = if (id.isNotBlank()) "site:" + source.manifest.id + "\u0000" + id else ""
        val request = PlayerRequest(source, detail,
            url, title, authorization, identity, source.manifest.id,
            BlockedContent(_state.value.settings).visible(detail.related),
            id,
        )
        return authorization.publishIfCurrent { _state.update { stateForPlayback(it).copy(pendingPlayer = request) } }
    }

    fun consumePlayer(request: PlayerRequest): Boolean {
        val state = _state.value
        if (state.pendingPlayer !== request) return false
        val accepted = state.activePlugin === request.source && state.detail === request.detail &&
            state.detailOriginId == request.detailOriginId && request.authorization.isCurrent &&
            !BlockedContent(state.settings).matches(request.detail.title, request.detail.tags, request.detail.author)
        if (!accepted && state.catalogPlayback) closeDetail()
        else _state.update { it.copy(pendingPlayer = null) }
        return accepted
    }

    private val downloadQueue = com.ygsandbox.secureclient.domain.usecase.DownloadQueue.process

    /** Stream a source into app-private storage through the native resumable
     * downloader. The same confirmed-media-host gate as playback applies. */
    fun downloadSource(url: String, title: String, quality: Int) {
        val requestState = _state.value
        if (!downloadsReady(requestState)) return toast(UserMessage.Res(R.string.msg_download_failed))
        val source = requestState.activePlugin
        val allowed = resolveAllowedHosts(source)
        if (source == null || !source.enabled || !source.domainConfirmed || allowed.isEmpty() ||
            requestState.detail?.sources?.any { it.url == url && it.quality == quality } != true
        ) {
            toast(UserMessage.Res(R.string.msg_no_media_host_download))
            return
        }
        val sourceId = source.manifest.id
        val storageKey = DownloadIdentity.key(sourceId, requestState.detailOriginId, url)
        if (!downloadQueue.reserve(storageKey)) return toast(UserMessage.Res(R.string.download_queue_busy))
        viewModelScope.launch {
            val authorization = writeMutex.withLock {
                val current = _state.value
                // Match the installed instance, not just its checksum. Remove
                // then reinstall of identical bytes must not revive an old tap.
                if (current.activePlugin !== source || current.sessionEpoch != requestState.sessionEpoch) return@withLock null
                val hosts = resolveAllowedHosts(source)
                sourceRegistry.issue(downloadAuthorizations, source, hosts, media = true)
            }
            if (authorization == null) {
                toast(UserMessage.Res(R.string.msg_no_media_host_download))
                return@launch
            }
            downloadQueue.writer.withLock {
                if (!authorization.isCurrent || _state.value.activePlugin !== source) {
                    toast(UserMessage.Res(R.string.msg_no_media_host_download))
                    return@withLock
                }
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        LibrarySnapshots.process.editDownloadsWhileLocked(repo::loadDownloads) {
                            repo.download(
                                DownloadRecord(
                                    title = title,
                                    storageKey = storageKey,
                                    sourceId = sourceId,
                                    quality = quality,
                                ),
                                url,
                                authorization,
                            )
                            repo.loadDownloads()
                        }
                    }
                }
                result.fold(
                    onSuccess = { toast(UserMessage.Res(R.string.msg_saved_offline)) },
                    onFailure = { e ->
                        if (e is CancellationException) throw e
                        toast(friendlyError(e, R.string.msg_download_failed))
                    },
                )
            }
        }.invokeOnCompletion { downloadQueue.release(storageKey) }
    }

    fun discardUnfinishedDownloads() {
        val current = _state.value
        if (current.tab != Tab.Downloads || current.temporary || !downloadsReady(current)) return
        viewModelScope.launch {
            val result = try {
                downloadQueue.tryCleanup {
                    downloadQueue.writer.withLock {
                        withContext(Dispatchers.IO) { repo.discardUnindexedStaging() }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return@launch toast(UserMessage.Res(R.string.msg_staging_cleanup_uncertain))
            }
            when {
                result == null -> toast(UserMessage.Res(R.string.msg_staging_cleanup_busy))
                result.scanIncomplete || result.keysNotCleared > 0 ->
                    toast(UserMessage.Res(R.string.msg_staging_cleanup_partial, listOf(result.keysCleared)))
                result.keysCleared == 0 -> toast(UserMessage.Res(R.string.msg_staging_cleanup_empty))
                else -> toast(UserMessage.Res(R.string.msg_staging_cleanup_done, listOf(result.keysCleared)))
            }
        }
    }

    fun removeDownload(record: DownloadRecord) {
        if (!downloadsReady(_state.value)) return toast(UserMessage.Res(R.string.msg_remove_failed))
        val started = DownloadRemovals.process.start(DownloadIdentity.storedKey(record), viewModelScope) {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    LibrarySnapshots.process.editDownloadsWhileLocked(repo::loadDownloads) { repo.removeDownload(record) }
                }
            }
            result.onFailure { error ->
                if (error is CancellationException) throw error
                // The slot reads back the index after a failed write while
                // this removal still holds the download writer.
                val confirmed = LibrarySnapshots.process.downloads.value as? LibrarySnapshot.Ready
                val absent = confirmed?.visible?.none { it == record } == true
                toast(UserMessage.Res(if (absent) R.string.msg_remove_cleanup_uncertain else R.string.msg_remove_failed))
            }
        }
        if (!started) toast(UserMessage.Res(R.string.download_remove_busy))
    }

    private fun downloadsReady(state: AppState): Boolean =
        LibraryStore.Downloads !in state.unavailableLibraries &&
            LibrarySnapshots.process.downloads.value is LibrarySnapshot.Ready

    /** Offline playback opens a local file already verified by the core; no
     * network host is involved, so no allowlist is needed here. Path resolution
     * touches the filesystem through JNI, so keep it off the main thread. */
    private fun downloadUnavailable(record: DownloadRecord): UserMessage? {
        val current = _state.value
        return when {
            BlockedContent(current.settings).matches(record.title) -> UserMessage.Res(R.string.content_blocked)
            !downloadsReady(current) || record !in current.downloads -> UserMessage.Res(R.string.msg_offline_missing)
            else -> null
        }
    }

    fun playDownloaded(record: DownloadRecord) {
        downloadUnavailable(record)?.let { return toast(it) }
        _effects.tryEmit(Effect.OpenLocalPlayer(record))
    }

    /** Composition owns this read-only session, including cancellation during acquisition. */
    suspend fun useDownload(record: DownloadRecord, playing: suspend (com.ygsandbox.secureclient.domain.model.LocalMediaSession) -> Unit) {
        var session: com.ygsandbox.secureclient.domain.model.LocalMediaSession? = null
        try {
            downloadUnavailable(record)?.let { return toast(it) }
            withContext(Dispatchers.IO) { session = repo.openDownload(record) }
            downloadUnavailable(record)?.let { return toast(it) }
            playing(requireNotNull(session))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            toast(UserMessage.Res(R.string.msg_offline_missing))
        } finally {
            session?.let { held -> withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                runCatching { held.close() }
            } }
        }
    }

    private suspend fun loadLibrary(store: LibraryStore, refresh: Boolean = false) {
        val library = LibrarySnapshots.process
        when (store) {
            LibraryStore.Favorites -> library.loadFavorites(refresh, repo::favorites)
            LibraryStore.History -> library.loadHistory(refresh) { repo.loadCards("history") }
            LibraryStore.Downloads -> library.loadDownloads(repo::loadDownloads, refresh)
            LibraryStore.Watched -> MarkSnapshots.forKind(MarkKind.Watched).load(
                { repo.localMarks(MarkKind.Watched, it) }, { error("watched data unavailable") }, refresh,
            )
            LibraryStore.Status -> MarkSnapshots.forKind(MarkKind.Status).load(
                { repo.localMarks(MarkKind.Status, it) }, favoriteStatusStore::all, refresh,
            )
        }
    }

    fun retryLibrary(store: LibraryStore) {
        viewModelScope.launch(Dispatchers.IO) { loadLibrary(store, refresh = true) }
    }

    fun refreshDownloads() = retryLibrary(LibraryStore.Downloads)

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
    private fun write(block: suspend () -> Unit) {
        viewModelScope.launch(writeDispatcher) {
            if (_state.value.startup != Startup.Ready) return@launch
            writeMutex.withLock { block() }
        }
    }

    private fun writeIo(@StringRes fallback: Int, block: suspend () -> Unit) {
        write {
            runCatching { block() }.onFailure { e ->
                if (e is CancellationException) throw e
                _state.update { it.copy(message = friendlyError(e, fallback)) }
            }
        }
    }

    private fun persistSettings(update: (Settings) -> Settings?) =
        persistSettings(update, afterSave = {}, onCommitted = {})

    private fun persistSettings(
        update: (Settings) -> Settings?,
        afterSave: () -> Unit = {},
        fallback: Int = R.string.msg_save_settings_failed,
        confirmTransport: Boolean = false,
        shouldReportError: () -> Boolean = { true },
        onCommitted: () -> Unit = {},
    ) {
        write {
            runCatching { settingsStore.update(confirmTransport, update) }.getOrElse { e ->
                if (e is CancellationException) throw e
                withContext(Dispatchers.Main) {
                    if (shouldReportError()) {
                        _state.update { current ->
                            val message = if (e is TransportConfirmationRequired)
                                UserMessage.Res(R.string.msg_transport_confirmation_required)
                            else friendlyError(e, fallback)
                            current.copy(message = message)
                        }
                    }
                }
                return@write
            } ?: return@write
            withContext(Dispatchers.Main) {
                settingsStore.publishDocument { snapshot ->
                    if (snapshot != null) {
                        _state.update { current ->
                            AppStateTransitions.withPublishedSettings(current, snapshot) { next ->
                                displayCards(holder.allCards(), next)
                            }
                        }
                        onCommitted()
                    }
                }
            }
            runCatching(afterSave).onFailure { e ->
                _state.update { it.copy(message = friendlyError(e, R.string.msg_clear_images_failed)) }
            }
        }
    }

    private fun displayCards(cards: List<Card>, state: AppState, watched: Set<String> = holder.watched()): List<Card> =
        filterWatched(applyFeaturePlugins(cards, state.listingPlugins()) { state.featureOption(it) }, watched, state.settings.hideWatched)

    private fun applyListingPage(content: HomeContent, page: Int, fromCacheOnly: Boolean = false) {
        val cards = content.cards
        Log.d(TAG, "applyListingPage cards=${cards.size} page=$page fromCacheOnly=$fromCacheOnly categories=${content.categoryLabels.size} announcements=${content.announcements.size}")
        val source = _state.value.activePlugin
        val scopedCards = cards.map { it.copy(sourceId = source?.manifest?.id.orEmpty(), sourceChecksum = source?.checksum.orEmpty()) }
        holder.rememberCards(scopedCards)
        // Feature plugins (sort/filter) transform the fetched list before the
        // "hide watched" preference is applied. They are declarative-only.
        val shown = displayCards(scopedCards, _state.value)
        _state.update { current ->
            AppStateTransitions.listingLoaded(
                current, page, shown, rawHadRows = cards.isNotEmpty(), fromCacheOnly = fromCacheOnly,
                homeCategoryLabels = content.categoryLabels, homeAnnouncements = content.announcements,
            )
        }
        if (_state.value.settings.showImages) loadThumbnails(shown)
    }

    /** Thumbnails go through the native allowlist and land in app-private
     * storage. A rejected URL is simply skipped; no remote image request is
     * ever made by the UI, and a failed host never degrades to direct load. */
    private fun loadThumbnails(cards: List<Card>) {
        val current = _state.value
        if (current.temporary || !current.canFetchListingThumbnails) return
        val plugin = current.activePlugin ?: return
        val site = plugin.manifest.site ?: return
        if (site.domains.isEmpty()) return
        val generation = thumbnailRequests.invalidate()
        val candidates = BlockedContent(_state.value.settings).visible(cards).asSequence()
            .mapNotNull { card ->
                card.thumb.takeIf { it.isNotEmpty() }?.let { MediaIdentity.key(card) to it }
            }.take(200).toList()
        // Drop references from older pages immediately. Publish small batches
        // so one slow image cannot delay the entire page.
        val ids = candidates.mapTo(HashSet()) { it.first }
        _state.update { current -> current.copy(thumbnails = current.thumbnails.filterKeys { it in ids }) }
        val thumbnails = viewModelScope.launch {
            val authorization = issueThumbnailAuthorization(plugin) {
                thumbnailRequests.isCurrent(generation) && !_state.value.temporary && _state.value.canFetchListingThumbnails
            } ?: return@launch
            val loader = ThumbnailLoader(
                fetch = { url, _ -> repo.fetchThumbnail(url, authorization) },
                io = thumbnailIo,
            )
            loader.load(candidates, authorization.allowedHosts) { additions ->
                writeMutex.withLock {
                    authorization.publishIfCurrent {
                        if (thumbnailRequests.isCurrent(generation) && !_state.value.temporary && _state.value.canFetchListingThumbnails && _state.value.settings.showImages) {
                            _state.update { current -> current.copy(thumbnails = current.thumbnails + additions) }
                        }
                    }
                }
            }
        }
        thumbnailRequests.track(generation, thumbnails)
    }

    // Images always use direct HTTPS. A thumbnail borrows only the source
    // grant, never a relay or a settings readback on the main thread.
    private suspend fun issueThumbnailAuthorization(plugin: InstalledPlugin, mayStart: () -> Boolean): DownloadAuthorization? =
        writeMutex.withLock {
            fun current() = _state.value.activePlugin === plugin && !_state.value.temporary &&
                settingsStore.snapshots.value?.showImages == true && mayStart()
            if (!current()) return@withLock null
            sourceRegistry.issue(downloadAuthorizations, plugin, plugin.manifest.site?.domains.orEmpty(), media = false)
                ?.takeIf { current() }
        }

    private suspend fun issueDocumentOptions(
        plugin: InstalledPlugin,
        mayStart: () -> Boolean = { true },
    ): FetchOptions? =
        writeMutex.withLock {
            val current = _state.value
            if (current.activePlugin !== plugin || !plugin.enabled || !plugin.domainConfirmed || !mayStart()) {
                Log.w(TAG, "issueDocumentOptions null: active=${current.activePlugin === plugin} enabled=${plugin.enabled} confirmed=${plugin.domainConfirmed} mayStart=${mayStart()}")
                return@withLock null
            }
            val hosts = plugin.manifest.site?.domains.orEmpty()
            val authorization = sourceRegistry.issue(downloadAuthorizations, plugin, hosts, media = false) ?: run {
                Log.w(TAG, "issueDocumentOptions null: registry.issue rejected source=${plugin.manifest.id} hosts=${hosts.size}")
                return@withLock null
            }
            if (!mayStart()) {
                Log.w(TAG, "issueDocumentOptions null: mayStart false after grant source=${plugin.manifest.id}")
                return@withLock null
            }
            // Transport and capability must come from the same published state,
            // after waiting for any in-progress settings write.
            withContext(Dispatchers.IO) { settingsStore.documentOptions(authorization, current.temporary) }
        }

    private class DocumentRequestDenied : IllegalStateException("source authorization ended")
    private class DocumentTransportChanged : IllegalStateException("document transport changed")

    private enum class DocumentLane { Listing, Detail }

    private fun <T> runIo(
        plugin: InstalledPlugin,
        block: (FetchOptions) -> T,
        @StringRes errorMessage: Int,
        onSuccess: (T, DownloadAuthorization?) -> Unit,
        prepareMedia: (suspend () -> DownloadAuthorization?)? = null,
        refreshing: Boolean = false,
        onError: (Throwable) -> Unit = {},
        lane: DocumentLane = DocumentLane.Listing,
        independentRequest: WindowRequest? = null,
        mayStart: () -> Boolean = { true },
        mayPublish: () -> Boolean = { true },
        onDiscard: () -> Unit = {},
    ): kotlinx.coroutines.Job {
        // Tag each request so a slow earlier response cannot overwrite a newer
        // one after the user switched tab, plugin or page.
        val listing = lane == DocumentLane.Listing
        val detailGeneration = if (listing) null else (independentRequest ?: detailRequests).generation
        val generation = if (listing) listingRequests.invalidate() else -1
        if (listing) thumbnailRequests.invalidate()
        val requestDeadline = System.nanoTime() + 20_000_000_000L
        val job = viewModelScope.launch {
            if (listing) {
                _state.update {
                    it.copy(isLoading = true, isRefreshing = refreshing, message = null)
                }
            }
            var issuedOptions: FetchOptions? = null
            val result = try {
                if (!mayStart()) throw DocumentRequestDenied()
                DocumentAdmission.process.run(plugin) {
                    val request = issueDocumentOptions(plugin, mayStart)?.copy(
                        deadlineNanos = requestDeadline, installationId = plugin.installationId
                    ) ?: throw DocumentRequestDenied()
                    issuedOptions = request
                    Log.d(TAG, "runIo issued source=${plugin.manifest.id} connectionMode=${request.connectionMode} relaySet=${request.relayUrl.isNotEmpty()} temporary=${request.temporary}")
                    withContext(Dispatchers.IO) {
                        if (!mayStart() || request.authorization?.isCurrent != true) throw DocumentRequestDenied()
                        if (request.transportRevoked.get()) throw DocumentTransportChanged()
                        if (request.remainingMillis() == 0L) throw java.net.SocketTimeoutException()
                        block(request)
                    }
                }.let { Result.success(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            val options = issuedOptions
            writeMutex.withLock {
                fun ownsRequest(): Boolean = if (detailGeneration == null) listingRequests.isCurrent(generation)
                    else (independentRequest ?: detailRequests).isCurrent(detailGeneration)
                settleDocument(
                    settingsStore,
                    ownsRequest = ::ownsRequest,
                    prepareMedia = {
                        // Grant issuance can suspend and take the registry lock.
                        if (result.isSuccess && options?.isCurrent == true && mayStart()) {
                            optionalMediaGrant { prepareMedia?.invoke() }
                        } else null
                    },
                    syncSettings = { latest ->
                        // Other windows may not yet have collected the committed settings.
                        if (_state.value.settings != latest) {
                            _state.update { current ->
                                AppStateTransitions.withPublishedSettings(current, latest) { next ->
                                    displayCards(holder.allCards(), next)
                                }
                            }
                        }
                    },
                ) { latest, media ->
                    if (!mayPublish()) {
                        Log.w(TAG, "settleDocument discard: mayPublish=false source=${plugin.manifest.id} listing=$listing")
                        if (listing) _state.update { it.copy(isLoading = false, isRefreshing = false) }
                        onDiscard()
                        return@settleDocument
                    }
                    fun fail(e: Throwable) {
                        Log.w(TAG, "runIo fail(${if (listing) "listing" else "detail"}): ${failureTag(e)} source=${plugin.manifest.id}")
                        if (listing) {
                            _state.update {
                                it.copy(
                                    isLoading = false,
                                    isRefreshing = false,
                                    message = friendlyError(e, errorMessage),
                                )
                            }
                        }
                        onError(e)
                    }
                    when {
                        latest == null -> fail(DocumentRequestDenied())
                        options?.transportRevoked?.get() == true -> fail(DocumentTransportChanged())
                        options != null && options.authorization?.isCurrent != true -> fail(DocumentRequestDenied())
                        options?.remainingMillis() == 0L -> fail(java.net.SocketTimeoutException())
                        else -> result.fold(
                            onSuccess = { value ->
                                val published = options?.authorization?.publishIfCurrent {
                                    if (listing) {
                                        _state.update { it.copy(isLoading = false, isRefreshing = false) }
                                    }
                                    onSuccess(value, media)
                                } == true
                                if (!published) {
                                    Log.w(TAG, "settleDocument publish rejected source=${plugin.manifest.id} listing=$listing")
                                    fail(DocumentRequestDenied())
                                }
                            },
                            onFailure = ::fail,
                        )
                    }
                }
            }
        }
        if (detailGeneration == null) listingRequests.track(generation, job) else (independentRequest ?: detailRequests).track(detailGeneration, job)
        return job
    }

    /** Never surface raw transport errors that carry full URLs, host names or
     * OS codes: stable localized messages protect browse activity on screen. */
    private fun friendlyError(e: Throwable, @StringRes fallback: Int): UserMessage = when {
        e is DocumentTransportChanged -> UserMessage.Res(R.string.msg_relay_mode_changed)
        e is DocumentAdmission.Busy -> UserMessage.Res(R.string.msg_document_busy)
        e is com.ygsandbox.secureclient.core.NativeBridge.CoreException && e.code == "html_work_limit" ->
            UserMessage.Res(R.string.msg_html_work_limit)
        e is com.ygsandbox.secureclient.core.NativeBridge.CoreException && e.code == "download_storage_limit" ->
            UserMessage.Res(R.string.msg_download_storage_limit)
        e is com.ygsandbox.secureclient.core.NativeBridge.CoreException && e.code == "relay_https_required" ->
            UserMessage.Res(R.string.msg_relay_requires_https)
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
