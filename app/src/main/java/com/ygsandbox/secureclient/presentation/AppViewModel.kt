package com.ygsandbox.secureclient.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.model.FetchOptions
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.domain.repository.ClientRepository
import com.ygsandbox.secureclient.domain.usecase.FilterWatched
import com.ygsandbox.secureclient.domain.usecase.ImportPlugin
import com.ygsandbox.secureclient.domain.usecase.LoadDetail
import com.ygsandbox.secureclient.domain.usecase.LoadHome
import com.ygsandbox.secureclient.domain.usecase.LoadSettings
import com.ygsandbox.secureclient.domain.usecase.MarkWatched
import com.ygsandbox.secureclient.domain.usecase.SaveSettings
import com.ygsandbox.secureclient.domain.usecase.Search
import com.ygsandbox.secureclient.domain.usecase.ToggleFavorite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppViewModel(
    private val repo: ClientRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val _effects = MutableSharedFlow<Effect>(extraBufferCapacity = 1)
    val effects: SharedFlow<Effect> = _effects.asSharedFlow()

    /** Display payloads only. The core stores id sets as the authority; these
     * snapshots keep favorites/history usable after a process restart and are
     * bounded so a long-lived install cannot grow without limit. */
    private val cardCache = object : LinkedHashMap<String, Card>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Card>?): Boolean =
            size > 500
    }
    private var watched: Set<String> = emptySet()
    private var favorites: Set<String> = emptySet()
    /** Unfiltered listing kept so watched/hide toggles are pure local filters
     * and never re-fetch or blank out a search result. */
    private var allCards: List<Card> = emptyList()
    private var loadGeneration = 0
    private var thumbGeneration = 0

    private val loadHome = LoadHome(repo)
    private val search = Search(repo)
    private val loadDetail = LoadDetail(repo)
    private val filterWatched = FilterWatched()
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
                    )
                }
            }
            boot.fold(
                onSuccess = { data ->
                    watched = data.watched
                    favorites = data.favorites
                    (data.favoriteCards + data.historyCards).forEach { cardCache[it.id] = it }
                    val active = data.plugins.firstOrNull { it.enabled }?.manifest?.id ?: ""
                    _state.update {
                        it.copy(
                            settings = data.settings,
                            plugins = data.plugins,
                            activePluginId = active,
                            watchedIds = data.watched,
                            favoriteIds = data.favorites,
                            favorites = data.favoriteCards.filter { it.id in data.favorites },
                            history = data.historyCards.filter { it.id in data.watched },
                            downloads = data.downloads,
                        )
                    }
                },
                onFailure = { e -> _effects.tryEmit(Effect.Toast(friendlyError(e, "Load failed"))) },
            )
        }
    }

    fun onTab(tab: Tab) {
        _state.update { it.copy(tab = tab, message = null, page = 1) }
        when (tab) {
            Tab.Home -> refreshHome()
            else -> Unit
        }
    }

    fun onPluginSelected(id: String) {
        _state.update { it.copy(activePluginId = id, page = 1) }
        when (_state.value.tab) {
            Tab.Home -> refreshHome()
            Tab.Search -> submitSearch(_state.value.query)
            else -> Unit
        }
    }

    /** One place builds the request policy so every fetch shares the same
     * allowlist and transport rules. */
    private fun fetchOptions(): FetchOptions {
        val settings = _state.value.settings
        return FetchOptions(
            confirmedDomains = settings.confirmedDomains.toSet(),
            connectionMode = settings.connectionMode,
            relayUrl = settings.bridgeUrl,
        )
    }

    fun refreshHome() {
        val plugin = _state.value.activePlugin ?: return toast("No enabled plugin")
        val options = fetchOptions()
        runIo(
            block = { loadHome(plugin, _state.value.page, options) },
            errorMessage = "Load failed",
            onSuccess = ::applyCards,
        )
    }

    fun submitSearch(query: String) {
        val plugin = _state.value.activePlugin ?: return toast("No enabled plugin")
        _state.update { it.copy(query = query, page = 1, tab = Tab.Search) }
        val options = fetchOptions()
        runIo(
            block = { search(plugin, query, 1, options) },
            errorMessage = "Search failed",
            onSuccess = ::applyCards,
        )
    }

    fun nextPage() {
        val plugin = _state.value.activePlugin ?: return
        val next = _state.value.page + 1
        _state.update { it.copy(page = next) }
        loadPage(plugin, next)
    }

    fun previousPage() {
        val current = _state.value.page
        if (current <= 1) return
        val plugin = _state.value.activePlugin ?: return
        val next = current - 1
        _state.update { it.copy(page = next) }
        loadPage(plugin, next)
    }

    private fun loadPage(plugin: InstalledPlugin, page: Int) {
        val options = fetchOptions()
        if (_state.value.tab == Tab.Search) {
            runIo(
                block = { search(plugin, _state.value.query, page, options) },
                errorMessage = "Search failed",
                onSuccess = ::applyCards,
            )
        } else {
            runIo(
                block = { loadHome(plugin, page, options) },
                errorMessage = "Load failed",
                onSuccess = ::applyCards,
            )
        }
    }

    fun openDetail(id: String) {
        val plugin = _state.value.activePlugin ?: return toast("No enabled plugin")
        val options = fetchOptions()
        runIo(
            block = { loadDetail(plugin, id, options) },
            errorMessage = "Detail failed",
            onSuccess = { detail ->
                cardCache[id]?.let { card ->
                    val updated = (_state.value.history.filterNot { it.id == id } + card).takeLast(50)
                    _state.update { it.copy(history = updated) }
                    writeIo("Save history") { repo.saveCards("history", updated) }
                }
                _state.update { it.copy(detail = detail) }
            },
        )
    }

    fun closeDetail() = _state.update { it.copy(detail = null) }

    fun onFavorite(id: String) {
        val nowFav = if (id in favorites) false else true
        favorites = if (nowFav) favorites + id else favorites - id
        val list = cardCache[id]?.let { card ->
            if (nowFav) _state.value.favorites.filterNot { it.id == id } + card
            else _state.value.favorites.filterNot { it.id == id }
        } ?: _state.value.favorites.filterNot { it.id == id }
        _state.update { it.copy(favoriteIds = favorites, favorites = list) }
        writeIo("Save favorites") {
            toggleFavorite(id)
            repo.saveCards("favorites", list)
        }
        toast(if (nowFav) "Saved to favorites" else "Removed from favorites")
    }

    fun onWatched(id: String, watchedFlag: Boolean) {
        watched = if (watchedFlag) watched + id else watched - id
        val shown = filterWatched(allCards, watched, _state.value.settings.hideWatched)
        _state.update { it.copy(watchedIds = watched, cards = shown) }
        writeIo("Save watch state") { markWatched(id, watchedFlag) }
    }

    fun onThemeModeChanged(mode: String) = persistSettings(_state.value.settings.copy(themeMode = mode))

    fun onPaletteChanged(palette: String) = persistSettings(_state.value.settings.copy(palette = palette))

    fun onEyeComfortChanged(value: Boolean) = persistSettings(_state.value.settings.copy(eyeComfort = value))

    fun onShowImagesChanged(value: Boolean) {
        persistSettings(_state.value.settings.copy(showImages = value))
        if (!value) {
            _state.update { it.copy(thumbnails = emptyMap()) }
            writeIo("Clear images") { repo.clearThumbnails() }
        } else {
            loadThumbnails(_state.value.cards)
        }
    }

    fun onQualityChanged(quality: Int) = persistSettings(_state.value.settings.copy(quality = quality))

    fun onAutoplayChanged(value: Boolean) = persistSettings(_state.value.settings.copy(autoplay = value))

    fun onHideWatchedChanged(value: Boolean) {
        persistSettings(_state.value.settings.copy(hideWatched = value))
        val shown = filterWatched(allCards, watched, value)
        _state.update { it.copy(cards = shown) }
    }

    fun onBridgeUrlChanged(value: String) {
        val relay = value.trim()
        if (relay.isEmpty()) {
            persistSettings(_state.value.settings.copy(bridgeUrl = ""))
            return
        }
        runIo(
            block = { repo.validateBridgeUrl(relay) },
            errorMessage = "Invalid relay URL",
            onSuccess = { persistSettings(_state.value.settings.copy(bridgeUrl = it)) },
        )
    }

    fun onConnectionModeChanged(mode: String) {
        val value = if (mode in setOf("direct", "relay", "auto")) mode else "direct"
        persistSettings(_state.value.settings.copy(connectionMode = value))
    }

    fun onDownloadDirChanged(value: String) = persistSettings(_state.value.settings.copy(downloadDir = value.trim()))

    fun onPluginImportTextChanged(value: String) = _state.update { it.copy(pluginImportText = value) }

    fun importPluginFromText() {
        val raw = _state.value.pluginImportText
        if (raw.isBlank()) return toast("Paste a plugin manifest first")
        runIo(
            block = { importPlugin(raw) },
            errorMessage = "Import failed",
            onSuccess = { installed ->
                val plugins = _state.value.plugins.filterNot { it.manifest.id == installed.manifest.id } + installed
                persistPlugins(plugins)
                val active = if (installed.enabled) installed.manifest.id else _state.value.activePluginId
                _state.update {
                    it.copy(
                        plugins = plugins,
                        activePluginId = active,
                        pluginImportText = "",
                        message = "Plugin imported; confirm its domains before use",
                    )
                }
            },
        )
    }

    fun confirmPluginDomain(pluginId: String) {
        val plugin = _state.value.plugins.firstOrNull { it.manifest.id == pluginId } ?: return
        // Confirm every declared domain that the user was shown, not just the
        // first: the request allowlist is derived from this confirmed set.
        val domains = plugin.manifest.site?.domains.orEmpty()
        // Media hosts are network targets too: show and confirm them alongside
        // the site domains so playback cannot reach an unconfirmed host.
        val mediaHosts = plugin.manifest.site?.mediaHosts.orEmpty()
        val allDomains = (domains + mediaHosts).distinct()
        if (allDomains.isEmpty()) return
        val updated = plugin.copy(domainConfirmed = true, enabled = true)
        val plugins = _state.value.plugins.map { if (it.manifest.id == pluginId) updated else it }
        persistPlugins(plugins)
        val settings = _state.value.settings.copy(
            confirmedDomains = (_state.value.settings.confirmedDomains + allDomains).distinct(),
        )
        persistSettings(settings)
        _state.update {
            it.copy(plugins = plugins, activePluginId = pluginId, message = "Domains confirmed: ${allDomains.joinToString(", ")}")
        }
        refreshHome()
    }

    fun removePlugin(pluginId: String) {
        val removed = _state.value.plugins.firstOrNull { it.manifest.id == pluginId }
        val plugins = _state.value.plugins.filterNot { it.manifest.id == pluginId }
        persistPlugins(plugins)

        // Revoke domain grants that are no longer declared by any remaining
        // plugin. A host still declared by another plugin stays confirmed, so
        // removing one source cannot silently revoke an unrelated one.
        if (removed != null) {
            val removedDomains = (
                removed.manifest.site?.domains.orEmpty() +
                    removed.manifest.site?.mediaHosts.orEmpty()
                ).toSet()
            val stillDeclared = plugins.flatMap {
                (it.manifest.site?.domains.orEmpty() + it.manifest.site?.mediaHosts.orEmpty())
            }.toSet()
            val revoked = removedDomains - stillDeclared
            if (revoked.isNotEmpty()) {
                val settings = _state.value.settings.copy(
                    confirmedDomains = _state.value.settings.confirmedDomains.filterNot { it in revoked },
                )
                persistSettings(settings)
            }
        }

        val active = if (_state.value.activePluginId == pluginId) {
            plugins.firstOrNull { it.enabled }?.manifest?.id ?: ""
        } else {
            _state.value.activePluginId
        }
        _state.update { it.copy(plugins = plugins, activePluginId = active) }
    }

    fun playSource(url: String, title: String) {
        // Playback is restricted to the media hosts the user confirmed. The
        // core re-checks this allowlist on every range request; ExoPlayer never
        // opens a socket or follows a redirect on its own.
        val confirmed = _state.value.settings.confirmedDomains.toSet()
        val declared = _state.value.activePlugin?.manifest?.site?.mediaHosts.orEmpty()
        val allowed = declared.filter { it in confirmed }
        if (allowed.isEmpty()) {
            toast("No confirmed media host for this source")
            return
        }
        _effects.tryEmit(Effect.OpenPlayer(url, title, allowed))
    }

    /** Stream a source into app-private storage through the native resumable
     * downloader. The same confirmed-media-host gate as playback applies, and
     * the core re-checks it on every range request. */
    fun downloadSource(url: String, title: String, quality: Int) {
        // Derive the allowlist from the active plugin exactly as playSource does,
        // so playback and download grant the same confirmed media hosts.
        val confirmed = _state.value.settings.confirmedDomains.toSet()
        val declared = _state.value.activePlugin?.manifest?.site?.mediaHosts.orEmpty()
        val allowed = declared.filter { it in confirmed }
        if (allowed.isEmpty()) {
            toast("No confirmed media host for download")
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val total = repo.download(title, url, allowed)
                    repo.upsertDownload(
                        DownloadRecord(
                            title = title,
                            quality = quality,
                            total = total,
                            createdAt = System.currentTimeMillis(),
                        )
                    )
                    repo.loadDownloads()
                }
            }
            result.fold(
                onSuccess = { list ->
                    _state.update { it.copy(isLoading = false, downloads = list) }
                    toast("Saved offline")
                },
                onFailure = { e ->
                    _state.update { it.copy(isLoading = false) }
                    toast(friendlyError(e, "Download failed"))
                },
            )
        }
    }

    fun removeDownload(title: String) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { repo.removeDownload(title) } }
            result.fold(
                onSuccess = { list -> _state.update { it.copy(downloads = list) } },
                onFailure = { toast("Remove failed") },
            )
        }
    }

    /** Offline playback opens a local file already verified by the core; no
     * network host is involved, so no allowlist is needed here. Path resolution
     * touches the filesystem through JNI, so keep it off the main thread. */
    fun playDownloaded(title: String) {
        viewModelScope.launch {
            val path = withContext(Dispatchers.IO) {
                runCatching { repo.mediaPath(title) }.getOrNull()
            }
            if (path == null) {
                toast("Offline file missing")
                return@launch
            }
            _effects.tryEmit(Effect.OpenLocalPlayer(path, title))
        }
    }

    fun refreshDownloads() {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { repo.loadDownloads() } }
            result.onSuccess { list -> _state.update { it.copy(downloads = list) } }
        }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    /** Single channel for all on-disk writes. Runs off the main thread and
     * surfaces failures to the UI instead of silently swallowing them, so the
     * in-memory state never diverges from storage without the user knowing. */
    private fun writeIo(fallback: String, block: () -> Unit) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(block) }
            result.onFailure { e ->
                _state.update { it.copy(message = friendlyError(e, "$fallback failed")) }
            }
        }
    }

    private fun persistSettings(settings: Settings) {
        _state.update { it.copy(settings = settings) }
        writeIo("Save settings") { saveSettings(settings) }
    }

    /** Plugin writes cross JNI into on-disk JSON. In-memory state is updated
     * by the caller; persistence runs through the shared write channel. */
    private fun persistPlugins(plugins: List<InstalledPlugin>) {
        writeIo("Save source") { repo.savePlugins(plugins) }
    }

    private fun applyCards(cards: List<Card>) {
        cards.forEach { cardCache[it.id] = it }
        allCards = cards
        val shown = filterWatched(cards, watched, _state.value.settings.hideWatched)
        _state.update { it.copy(cards = shown, isLoading = false) }
        if (_state.value.settings.showImages) loadThumbnails(shown)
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
        val generation = ++thumbGeneration
        viewModelScope.launch {
            val pairs = withContext(Dispatchers.IO) {
                cards.map { card ->
                    async {
                        val rel = if (card.thumb.isBlank()) null else runCatching {
                            repo.fetchThumbnail(card.thumb, allowed)
                        }.getOrNull()
                        card.id to rel
                    }
                }.awaitAll()
            }
            if (generation != thumbGeneration) return@launch
            val additions = pairs.filter { it.second != null }
                .take(200)
                .associate { it.first to it.second!! }
            _state.update { current ->
                val currentIds = cards.map { card -> card.id }.toSet()
                val kept = current.thumbnails.filterKeys { id -> id in currentIds }
                val bounded = (kept + additions).entries.take(300).associate { entry ->
                    entry.key to entry.value
                }
                current.copy(thumbnails = bounded)
            }
        }
    }

    private fun <T> runIo(
        block: () -> T,
        errorMessage: String,
        onSuccess: (T) -> Unit,
    ) {
        // Tag each request so a slow earlier response cannot overwrite a newer
        // one after the user switched tab, plugin or page.
        val generation = ++loadGeneration
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, message = null) }
            val result = withContext(Dispatchers.IO) { runCatching(block) }
            if (generation != loadGeneration) return@launch
            result.fold(
                onSuccess = { value ->
                    _state.update { it.copy(isLoading = false) }
                    onSuccess(value)
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(isLoading = false, message = friendlyError(e, errorMessage))
                    }
                },
            )
        }
    }

    /** Never surface raw transport errors: they carry full URLs, host names
     * and OS error codes that can leak browse activity to anyone near the
     * screen. Keep the message short and stable. */
    private fun friendlyError(e: Throwable, fallback: String): String = when {
        e.message?.contains("No route to host", true) == true ||
            e.message?.contains("os error 113", true) == true -> "Network unreachable"
        e.message?.contains("Connection", true) == true ||
            e.message?.contains("timed out", true) == true -> "Connection failed"
        else -> fallback
    }

    private fun toast(text: String) {
        _effects.tryEmit(Effect.Toast(text))
    }
}
