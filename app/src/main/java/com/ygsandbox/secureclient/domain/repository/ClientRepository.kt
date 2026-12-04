package com.ygsandbox.secureclient.domain.repository

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.model.FetchOptions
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

    /** Only [options.confirmedDomains] may be contacted; the plugin's
     * declarations alone never grant network access. The connection mode and
     * relay select the transport but never widen the allowlist. */
    fun fetchListing(
        plugin: InstalledPlugin,
        endpoint: String,
        query: String,
        page: Int,
        options: FetchOptions,
    ): List<Card>

    fun fetchDetail(plugin: InstalledPlugin, id: String, options: FetchOptions): Detail

    fun watchedSet(): Set<String>
    fun favoriteSet(): Set<String>
    fun markWatched(id: String, watched: Boolean)
    fun toggleFavorite(id: String): Boolean

    /** Display-only card snapshots so favorites/history survive a restart.
     * The id sets above remain the source of truth; these are never used as a
     * network or capability source. */
    fun loadCards(name: String): List<Card>
    fun saveCards(name: String, cards: List<Card>)

    fun validateBridgeUrl(raw: String): String

    /** Download only from [allowedHosts], the active plugin's media hosts
     * already intersected with the user-confirmed domains by the caller. The
     * native core re-checks the host on every range request, so this is the
     * first gate, not the only one. The repo's app-private root is used;
     * callers cannot redirect writes elsewhere. */
    fun download(title: String, url: String, allowedHosts: List<String>): Long
    fun verifyFile(title: String): Long

    /** Offline library metadata. Playback paths are derived by the core from
     * the title; records never carry remote URLs. */
    fun loadDownloads(): List<DownloadRecord>
    fun upsertDownload(record: DownloadRecord)
    fun removeDownload(title: String): List<DownloadRecord>
    fun mediaPath(title: String): String

    /** Fetch an allowlisted thumbnail into app-private storage; returns a relative path. */
    fun fetchThumbnail(url: String, allowed: List<String>): String
    fun clearThumbnails()

    /** Offline document cache. Covers both direct and relay fetches; disabling
     * clears stored pages. It never affects playback/download allowlist checks. */
    fun isDocumentCacheEnabled(): Boolean
    fun setDocumentCacheEnabled(value: Boolean)
    fun clearDocumentCache()
}
