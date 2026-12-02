package com.ygsandbox.secureclient.domain.repository

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.Settings

/** Domain boundary. Implementations must route network access through the
 * native core so every host is checked against the confirmed allowlist. */
interface ClientRepository {
    fun loadSettings(): Settings
    fun saveSettings(settings: Settings)

    fun loadPlugins(): List<InstalledPlugin>
    fun importPlugin(rawManifest: String): InstalledPlugin
    fun savePlugins(plugins: List<InstalledPlugin>)

    fun fetchListing(plugin: InstalledPlugin, endpoint: String, query: String, page: Int): List<Card>
    fun fetchDetail(plugin: InstalledPlugin, id: String): Detail

    fun watchedSet(): Set<String>
    fun favoriteSet(): Set<String>
    fun markWatched(id: String, watched: Boolean)
    fun toggleFavorite(id: String): Boolean

    fun validateBridgeUrl(raw: String): String
    fun download(root: String, title: String, url: String): Long
    fun verifyFile(title: String): Long

    /** Fetch an allowlisted thumbnail into app-private storage; returns a relative path. */
    fun fetchThumbnail(url: String, allowed: List<String>): String
    fun clearThumbnails()
}
