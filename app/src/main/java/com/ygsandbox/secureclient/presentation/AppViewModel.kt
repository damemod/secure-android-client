package com.ygsandbox.secureclient.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ygsandbox.secureclient.domain.model.Card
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

    /** Card objects are not persisted; the core stores only id sets. */
    private val cardCache = mutableMapOf<String, Card>()
    private var watched: Set<String> = emptySet()
    private var favorites: Set<String> = emptySet()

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
                    )
                }
            }
            boot.fold(
                onSuccess = { data ->
                    watched = data.watched
                    favorites = data.favorites
                    val active = data.plugins.firstOrNull { it.enabled }?.manifest?.id ?: ""
                    _state.update {
                        it.copy(
                            settings = data.settings,
                            plugins = data.plugins,
                            activePluginId = active,
                            watchedIds = data.watched,
                            favoriteIds = data.favorites,
                        )
                    }
                },
                onFailure = { e -> _effects.tryEmit(Effect.Toast(e.message ?: "Load failed")) },
            )
        }
    }

    fun onTab(tab: Tab) {
        _state.update { it.copy(tab = tab, message = null) }
        when (tab) {
            Tab.Home -> refreshHome()
            Tab.Favorites -> {
                val cards = favorites.mapNotNull { cardCache[it] }
                _state.update { it.copy(cards = cards) }
            }
            Tab.History -> Unit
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

    fun refreshHome() {
        val plugin = _state.value.activePlugin ?: return toast("No enabled plugin")
        val confirmed = _state.value.settings.confirmedDomains.toSet()
        runIo(
            block = { loadHome(plugin, _state.value.page, confirmed) },
            errorMessage = "Load failed",
            onSuccess = ::applyCards,
        )
    }

    fun submitSearch(query: String) {
        val plugin = _state.value.activePlugin ?: return toast("No enabled plugin")
        _state.update { it.copy(query = query, page = 1, tab = Tab.Search) }
        val confirmed = _state.value.settings.confirmedDomains.toSet()
        runIo(
            block = { search(plugin, query, 1, confirmed) },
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
        val confirmed = _state.value.settings.confirmedDomains.toSet()
        if (_state.value.tab == Tab.Search) {
            runIo(
                block = { search(plugin, _state.value.query, page, confirmed) },
                errorMessage = "Search failed",
                onSuccess = ::applyCards,
            )
        } else {
            runIo(
                block = { loadHome(plugin, page, confirmed) },
                errorMessage = "Load failed",
                onSuccess = ::applyCards,
            )
        }
    }

    fun openDetail(id: String) {
        val plugin = _state.value.activePlugin ?: return toast("No enabled plugin")
        val confirmed = _state.value.settings.confirmedDomains.toSet()
        runIo(
            block = { loadDetail(plugin, id, confirmed) },
            errorMessage = "Detail failed",
            onSuccess = { detail ->
                cardCache[id]?.let { card ->
                    val updated = (_state.value.history.filterNot { it.id == id } + card).takeLast(50)
                    _state.update { it.copy(history = updated) }
                }
                _state.update { it.copy(detail = detail) }
            },
        )
    }

    fun closeDetail() = _state.update { it.copy(detail = null) }

    fun onFavorite(id: String) {
        val nowFav = runCatching { toggleFavorite(id) }.getOrDefault(false)
        favorites = if (nowFav) favorites + id else favorites - id
        cardCache[id]?.let { card ->
            val list = if (nowFav) {
                _state.value.favorites.filterNot { it.id == id } + card
            } else {
                _state.value.favorites.filterNot { it.id == id }
            }
            _state.update { it.copy(favorites = list) }
        }
        toast(if (nowFav) "Saved to favorites" else "Removed from favorites")
    }

    fun onWatched(id: String, watchedFlag: Boolean) {
        runCatching { markWatched(id, watchedFlag) }
        watched = if (watchedFlag) watched + id else watched - id
        _state.update { it.copy(watchedIds = watched) }
        refreshHome()
    }

    fun onThemeModeChanged(mode: String) = persistSettings(_state.value.settings.copy(themeMode = mode))

    fun onEyeComfortChanged(value: Boolean) = persistSettings(_state.value.settings.copy(eyeComfort = value))

    fun onShowImagesChanged(value: Boolean) {
        persistSettings(_state.value.settings.copy(showImages = value))
        if (!value) {
            runCatching { repo.clearThumbnails() }
            _state.update { it.copy(thumbnails = emptyMap()) }
        } else {
            loadThumbnails(_state.value.cards)
        }
    }

    fun onQualityChanged(quality: Int) = persistSettings(_state.value.settings.copy(quality = quality))

    fun onAutoplayChanged(value: Boolean) = persistSettings(_state.value.settings.copy(autoplay = value))

    fun onHideWatchedChanged(value: Boolean) {
        persistSettings(_state.value.settings.copy(hideWatched = value))
        refreshHome()
    }

    fun onBridgeUrlChanged(value: String) = persistSettings(_state.value.settings.copy(bridgeUrl = value.trim()))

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
                runCatching { repo.savePlugins(plugins) }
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
        if (domains.isEmpty()) return
        val updated = plugin.copy(domainConfirmed = true, enabled = true)
        val plugins = _state.value.plugins.map { if (it.manifest.id == pluginId) updated else it }
        runCatching { repo.savePlugins(plugins) }
        val settings = _state.value.settings.copy(
            confirmedDomains = (_state.value.settings.confirmedDomains + domains).distinct(),
        )
        persistSettings(settings)
        _state.update {
            it.copy(plugins = plugins, activePluginId = pluginId, message = "Domains confirmed: ${domains.joinToString(", ")}")
        }
        refreshHome()
    }

    fun removePlugin(pluginId: String) {
        val plugins = _state.value.plugins.filterNot { it.manifest.id == pluginId }
        runCatching { repo.savePlugins(plugins) }
        val active = if (_state.value.activePluginId == pluginId) {
            plugins.firstOrNull { it.enabled }?.manifest?.id ?: ""
        } else {
            _state.value.activePluginId
        }
        _state.update { it.copy(plugins = plugins, activePluginId = active) }
    }

    fun playSource(url: String, title: String) {
        _effects.tryEmit(Effect.OpenPlayer(url, title))
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    private fun persistSettings(settings: Settings) {
        _state.update { it.copy(settings = settings) }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { saveSettings(settings) } }
        }
    }

    private fun applyCards(cards: List<Card>) {
        cards.forEach { cardCache[it.id] = it }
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
        viewModelScope.launch {
            val additions = withContext(Dispatchers.IO) {
                cards.associate { card ->
                    val rel = if (card.thumb.isBlank()) null else runCatching {
                        repo.fetchThumbnail(card.thumb, allowed)
                    }.getOrNull()
                    card.id to rel
                }.filterValues { it != null }.mapValues { it.value!! }
            }
            _state.update { it.copy(thumbnails = it.thumbnails + additions) }
        }
    }

    private fun <T> runIo(
        block: () -> T,
        errorMessage: String,
        onSuccess: (T) -> Unit,
    ) {
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, message = null) }
            val result = withContext(Dispatchers.IO) { runCatching(block) }
            result.fold(
                onSuccess = { value ->
                    _state.update { it.copy(isLoading = false) }
                    onSuccess(value)
                },
                onFailure = { e ->
                    _state.update { it.copy(isLoading = false, message = e.message ?: errorMessage) }
                },
            )
        }
    }

    private fun toast(text: String) {
        _effects.tryEmit(Effect.Toast(text))
    }
}
