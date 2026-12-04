package com.ygsandbox.secureclient.data

import com.ygsandbox.secureclient.core.NativeBridge
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.model.FetchOptions
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.domain.repository.ClientRepository
import com.ygsandbox.secureclient.domain.store.DocumentCacheStore
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import java.net.URLEncoder

/**
 * Repository backed by the native core. Network hosts come only from plugin
 * declarations the user has confirmed in the UI; nothing here broadens them.
 */
class ClientRepositoryImpl(
    private val root: String,
    private val native: NativeBridge = NativeBridge,
    private val docCache: DocumentCacheStore? = null,
) : ClientRepository {

    private val json = Json {
        namingStrategy = JsonNamingStrategy.SnakeCase
        ignoreUnknownKeys = true
        explicitNulls = false
        // Keep plugin manifests structurally complete when crossing into serde.
        encodeDefaults = true
    }

    override fun loadSettings(): Settings = native.storageLoadSettings(root)
    override fun saveSettings(settings: Settings) = native.storageSaveSettings(root, settings)

    override fun loadPlugins(): List<InstalledPlugin> = native.storageLoadPlugins(root)

    override fun importPlugin(rawManifest: String): InstalledPlugin =
        native.importPluginDecoded(rawManifest)

    override fun savePlugins(plugins: List<InstalledPlugin>) =
        native.storageSavePlugins(root, plugins)

    /** The set of hosts this request is allowed to reach. Only declarations the
     * user actually confirmed count; a plugin that declares extra domains gains
     * no network access to them. This is the single gate for every fetch. */
    private fun confirmedAllowlist(
        plugin: InstalledPlugin,
        confirmedDomains: Set<String>,
    ): List<String> {
        val site = requireNotNull(plugin.manifest.site) { "plugin has no site declaration" }
        val allowed = site.domains.filter { it in confirmedDomains }
        require(allowed.isNotEmpty()) { "no confirmed domain for this plugin" }
        return allowed
    }

    /** Fetch markup, reusing an app-private cache entry when enabled. A cache
     * hit performs no network request, so there is no allowlist to re-check;
     * the entry is bound to the exact url + allowlist + manifest checksum that
     * produced it. Any actual fetch still goes through the native core, which
     * independently re-checks the confirmed domains on every request. The
     * transport (direct/relay) is intentionally not part of the key, so a page
     * fetched over relay reopens over direct or fully offline. */
    private fun loadHtml(
        url: String,
        allowed: List<String>,
        options: FetchOptions,
        parserId: String,
        bypassCache: Boolean = false,
    ): String {
        val cache = docCache?.takeIf { it.isEnabled() }
        if (cache == null) {
            return native.fetchDocumentDecoded(url, allowed, options.connectionMode, options.relayUrl)
        }
        val key = cache.key(url, allowed, options, parserId)
        if (!bypassCache) {
            cache.get(key)?.let { return it }
        }
        // A pull-to-refresh skips the hit but still writes the fresh response
        // back under the same key, so the next offline open sees current data.
        // Capture the purge boundary before fetching: if a clear/disable wins
        // the race, put() drops the result instead of reviving a purged page.
        val generation = cache.currentGeneration()
        val html = native.fetchDocumentDecoded(url, allowed, options.connectionMode, options.relayUrl)
        cache.put(key, html, generation)
        return html
    }

    override fun fetchListing(
        plugin: InstalledPlugin,
        endpoint: String,
        query: String,
        page: Int,
        options: FetchOptions,
        bypassCache: Boolean,
    ): List<Card> {
        val site = requireNotNull(plugin.manifest.site) { "plugin has no site declaration" }
        val template = requireNotNull(site.endpoints[endpoint]) { "unknown endpoint: $endpoint" }
        val allowed = confirmedAllowlist(plugin, options.confirmedDomains)
        val domain = allowed.first()
        // Encode user input so #/?/& in a query cannot change the URL structure
        // or turn the remainder into a fragment that the core rejects.
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val url = template
            .replace("{domain}", domain)
            .replace("{query}", encodedQuery)
            .replace("{page}", page.toString())
            .replace("{id}", "")
        val html = loadHtml(url, allowed, options, plugin.checksum, bypassCache)
        return native.parseListingDecoded(html, json.encodeToString(plugin.manifest))
    }

    override fun fetchDetail(
        plugin: InstalledPlugin,
        id: String,
        options: FetchOptions,
    ): Detail {
        val site = requireNotNull(plugin.manifest.site) { "plugin has no site declaration" }
        val template = requireNotNull(site.endpoints["detail"]) { "plugin has no detail endpoint" }
        val allowed = confirmedAllowlist(plugin, options.confirmedDomains)
        val domain = allowed.first()
        val encodedId = URLEncoder.encode(id, "UTF-8")
        val url = template
            .replace("{domain}", domain)
            .replace("{id}", encodedId)
            .replace("{query}", "")
            .replace("{page}", "1")
        val html = loadHtml(url, allowed, options, plugin.checksum)
        return native.parseDetailDecoded(html, json.encodeToString(plugin.manifest))
    }

    override fun watchedSet(): Set<String> = native.storageWatchedSet(root)
    override fun favoriteSet(): Set<String> = native.storageFavoriteSet(root)
    override fun markWatched(id: String, watched: Boolean) =
        native.storageMarkWatched(root, id, watched)

    override fun toggleFavorite(id: String): Boolean = native.storageToggleFavorite(root, id)
    override fun loadCards(name: String): List<Card> = native.storageLoadCards(root, name)
    override fun saveCards(name: String, cards: List<Card>) = native.storageSaveCards(root, name, cards)

    override fun validateBridgeUrl(raw: String): String = native.validateBridgeUrlDecoded(raw)

    override fun download(title: String, url: String, allowedHosts: List<String>): Long {
        // allowedHosts is the active plugin's media hosts already intersected
        // with user-confirmed domains. Fail closed if the caller supplies none;
        // the native core independently re-checks every range request.
        if (allowedHosts.isEmpty()) throw IllegalStateException("no confirmed media host")
        return native.resumeDownloadDecoded(root, title, url, allowedHosts)
    }

    override fun verifyFile(title: String): Long = native.storageVerifyFile(root, title)

    override fun loadDownloads(): List<DownloadRecord> = native.storageLoadDownloads(root)
    override fun upsertDownload(record: DownloadRecord) = native.storageUpsertDownload(root, record)
    override fun removeDownload(title: String): List<DownloadRecord> =
        native.storageRemoveDownload(root, title)
    override fun mediaPath(title: String): String = native.mediaPathDecoded(root, title)

    override fun fetchThumbnail(url: String, allowed: List<String>): String =
        native.fetchThumbnailDecoded(root, url, allowed)

    override fun clearThumbnails() = native.clearThumbnailsDecoded(root)

    override fun isDocumentCacheEnabled(): Boolean = docCache?.isEnabled() ?: false
    override fun setDocumentCacheEnabled(value: Boolean) { docCache?.setEnabled(value) }
    override fun clearDocumentCache() { docCache?.clear() }
    override fun isRelayCacheShared(): Boolean = docCache?.isRelayCacheShared() ?: false
    override fun setRelayCacheShared(value: Boolean) { docCache?.setRelayCacheShared(value) }
}
