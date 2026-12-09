package com.ygsandbox.secureclient.domain.repository
import com.ygsandbox.secureclient.domain.model.FavoriteRecoveryPreview
import com.ygsandbox.secureclient.domain.model.FavoriteRecoveryScope
import com.ygsandbox.secureclient.domain.model.LocalMarks
import com.ygsandbox.secureclient.domain.model.MarkChange
import com.ygsandbox.secureclient.domain.model.MarkKind


import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.HomeContent
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.model.StagingCleanup
import com.ygsandbox.secureclient.domain.model.FetchOptions
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorization

sealed interface CachedListing {
    data class Loaded(val content: HomeContent) : CachedListing
    data object NotLoaded : CachedListing
}

/** Domain boundary. Implementations must route network access through the
 * native core so every host is checked against the confirmed allowlist. */
interface ClientRepository {
    fun loadSettings(): Settings
    fun saveSettings(settings: Settings)

    fun loadPlugins(): List<InstalledPlugin>
    fun importPlugin(rawManifest: String): InstalledPlugin
    fun savePlugins(plugins: List<InstalledPlugin>)

    /** Only the hosts carried in the request permit may be contacted; the plugin's
     * declarations alone never grant network access. The connection mode and
     * relay select the transport but never widen the allowlist. */
    /** [bypassCache] skips the cached document for pull-to-refresh: the user
     * asked for the server's latest page. The fresh response is still written
     * back to the same cache key so later offline opens stay current. Host
     * authorization is identical in both paths — cache never widens it. */
    fun fetchListing(
        plugin: InstalledPlugin,
        endpoint: String,
        query: String,
        page: Int,
        options: FetchOptions,
        bypassCache: Boolean = false,
    ): List<Card>

    fun fetchHome(plugin: InstalledPlugin, page: Int, options: FetchOptions, bypassCache: Boolean): HomeContent

    /** Reads a compatible listing without opening a connection on a cache miss. */
    fun readCachedHome(plugin: InstalledPlugin, page: Int, options: FetchOptions): CachedListing

    fun fetchDetail(plugin: InstalledPlugin, id: String, options: FetchOptions, bypassCache: Boolean = false): Detail

    fun localMarks(kind: MarkKind, change: MarkChange): LocalMarks?
    fun favorites(): com.ygsandbox.secureclient.domain.model.Favorites
    fun previewFavoriteBulkRecovery(scope: FavoriteRecoveryScope): FavoriteRecoveryPreview
    fun applyFavoriteBulkRecovery(scope: FavoriteRecoveryScope, snapshot: String): com.ygsandbox.secureclient.domain.model.Favorites
    fun removeUnavailableFavorites(missing: List<String>, unresolved: List<String>): com.ygsandbox.secureclient.domain.model.Favorites
    fun resolveFavorite(key: String, action: com.ygsandbox.secureclient.domain.model.FavoriteResolution): com.ygsandbox.secureclient.domain.model.Favorites
    fun setFavorite(card: Card, wanted: Boolean): com.ygsandbox.secureclient.domain.model.Favorites

    /** Display-only card snapshots so favorites/history survive a restart.
     * The id sets above remain the source of truth; these are never used as a
     * network or capability source. */
    fun loadCards(name: String): List<Card>
    fun saveCards(name: String, cards: List<Card>)

    fun validateBridgeUrl(raw: String, httpsOnly: Boolean): String

    /** Completes the app-private file and its offline record under the same
     * revocation guard. The native core checks the exact host and the current
     * [authorization] on every range. Revoked responses must not be stored. */
    fun download(record: DownloadRecord, url: String, authorization: DownloadAuthorization)
    fun openDownload(record: DownloadRecord): com.ygsandbox.secureclient.domain.model.LocalMediaSession

    /** Offline library metadata. Playback paths are derived by the core from
     * the title; records never carry remote URLs. */
    fun loadDownloads(): List<DownloadRecord>
    fun discardUnindexedStaging(): StagingCleanup
    fun removeDownload(record: DownloadRecord): List<DownloadRecord>
    fun mediaPath(title: String): String

    /** Fetch an allowlisted thumbnail into app-private storage; returns a relative path. */
    fun fetchThumbnail(url: String, authorization: DownloadAuthorization): String
    fun clearThumbnails()

    /** Offline document cache. Covers both direct and relay fetches; disabling
     * clears stored pages. It never affects playback/download allowlist checks. */
    val cachePolicy: kotlinx.coroutines.flow.StateFlow<com.ygsandbox.secureclient.domain.store.DocumentCachePolicy>?
    fun isDocumentCacheEnabled(): Boolean
    fun setDocumentCacheEnabled(value: Boolean)
    fun clearDocumentCache()

    /** User choice: may relay-supplied pages be reused over Direct? Default
     * false (isolated). Enabling changes the cache key scheme and clears old
     * entries. It never changes host authorization — that stays in the core. */
    fun isRelayCacheShared(): Boolean
    fun setRelayCacheShared(value: Boolean)
}
