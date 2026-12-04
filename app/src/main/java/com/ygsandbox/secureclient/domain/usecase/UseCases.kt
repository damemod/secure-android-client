package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.FetchOptions
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.MediaIdentity
import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.domain.repository.ClientRepository

class LoadHome(private val repo: ClientRepository) {
    operator fun invoke(
        plugin: InstalledPlugin,
        page: Int,
        options: FetchOptions,
        bypassCache: Boolean = false,
    ): List<Card> = repo.fetchListing(plugin, "home", "", page, options, bypassCache)
}

class Search(private val repo: ClientRepository) {
    operator fun invoke(
        plugin: InstalledPlugin,
        query: String,
        page: Int,
        options: FetchOptions,
        bypassCache: Boolean = false,
    ): List<Card> = repo.fetchListing(plugin, "search", query, page, options, bypassCache)
}

class LoadDetail(private val repo: ClientRepository) {
    operator fun invoke(
        plugin: InstalledPlugin,
        id: String,
        options: FetchOptions,
    ): Detail = repo.fetchDetail(plugin, id, options)
}

/** Applies the "hide watched" user setting before cards reach the UI. */
class FilterWatched {
    operator fun invoke(cards: List<Card>, watched: Set<String>, enabled: Boolean): List<Card> =
        if (!enabled) cards else cards.filterNot { MediaIdentity.key(it) in watched }
}

class ToggleFavorite(private val repo: ClientRepository) {
    operator fun invoke(id: String): Boolean = repo.toggleFavorite(id)
}

class MarkWatched(private val repo: ClientRepository) {
    operator fun invoke(id: String, watched: Boolean) = repo.markWatched(id, watched)
}

class ImportPlugin(private val repo: ClientRepository) {
    operator fun invoke(rawManifest: String): InstalledPlugin = repo.importPlugin(rawManifest)
}

class LoadSettings(private val repo: ClientRepository) {
    operator fun invoke(): Settings = repo.loadSettings()
}

class SaveSettings(private val repo: ClientRepository) {
    operator fun invoke(settings: Settings) = repo.saveSettings(settings)
}
