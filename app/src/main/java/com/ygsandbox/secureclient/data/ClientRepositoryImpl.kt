package com.ygsandbox.secureclient.data
import com.ygsandbox.secureclient.domain.model.FavoriteRecoveryScope
import com.ygsandbox.secureclient.domain.model.LocalMarks
import com.ygsandbox.secureclient.domain.model.MarkChange
import com.ygsandbox.secureclient.domain.model.MarkKind


import com.ygsandbox.secureclient.core.NativeBridge
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.HomeContent
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.model.StagingCleanup
import com.ygsandbox.secureclient.domain.model.FetchOptions
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.domain.repository.CachedListing
import com.ygsandbox.secureclient.domain.repository.ClientRepository
import com.ygsandbox.secureclient.domain.store.DocumentCacheStore
import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorization
import com.ygsandbox.secureclient.domain.usecase.SourceIdentityWriteException
import com.ygsandbox.secureclient.domain.usecase.SourceIdentitySummary
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import com.ygsandbox.secureclient.domain.model.isRelatedWorkIdentity
import com.ygsandbox.secureclient.domain.model.listingUrl
import com.ygsandbox.secureclient.domain.model.relatedCards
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

    override fun loadPlugins(): List<InstalledPlugin> {
        val stored = native.storageLoadPlugins(root)
        if (stored.none { it.installationId.isEmpty() }) return stored
        // SourceRegistry serializes reads and writes. Publish IDs before returning them.
        val identified = stored.map { if (it.installationId.isEmpty()) it.copy(
            installationId = java.util.UUID.randomUUID().toString(),
        ) else it }
        try {
            native.storageSavePlugins(root, identified)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SourceIdentityWriteException(
                SourceIdentitySummary(stored.size, stored.take(8).map { it.manifest.name }), e,
                capacity = (e as? NativeBridge.CoreException)?.code == "registry_capacity",
            )
        }
        return identified
    }

    override fun importPlugin(rawManifest: String): InstalledPlugin =
        native.importPluginDecoded(rawManifest).copy(installationId = java.util.UUID.randomUUID().toString())

    override fun savePlugins(plugins: List<InstalledPlugin>) =
        native.storageSavePlugins(root, plugins)

    /** The set of hosts this request is allowed to reach. Only declarations the
     * user actually confirmed count; a plugin that declares extra domains gains
     * no network access to them. This is the single gate for every fetch. */
    private fun confirmedAllowlist(
        plugin: InstalledPlugin,
    ): List<String> {
        val site = requireNotNull(plugin.manifest.site) { "plugin has no site declaration" }
        require(plugin.enabled && plugin.domainConfirmed) { "source has no approval" }
        val allowed = site.domains
        require(allowed.isNotEmpty()) { "no confirmed domain for this plugin" }
        return allowed
    }

    private val documents = AuthorizedDocuments(docCache, native::fetchDocumentDecoded)

    override fun fetchListing(
        plugin: InstalledPlugin,
        endpoint: String,
        query: String,
        page: Int,
        options: FetchOptions,
        bypassCache: Boolean,
    ): List<Card> {
        val site = requireNotNull(plugin.manifest.site) { "plugin has no site declaration" }
        val allowed = confirmedAllowlist(plugin)
        val url = site.listingUrl(endpoint, allowed.first(), query, page)
        if (endpoint == "related") {
            // Commit only after the related document has successfully parsed.
            return documents.loadParsed(url, allowed, options, plugin.checksum, bypassCache, site.maxAgeSeconds[endpoint]) {
                relatedCards(parseListing(plugin, url, it), query)
            }
        }
        val html = documents.load(url, allowed, options, plugin.checksum, bypassCache, site.maxAgeSeconds[endpoint])
        return parseListing(plugin, url, html)
    }

    override fun fetchHome(plugin: InstalledPlugin, page: Int, options: FetchOptions, bypassCache: Boolean): HomeContent {
        val site = requireNotNull(plugin.manifest.site)
        val allowed = confirmedAllowlist(plugin)
        val url = site.listingUrl("home", allowed.first(), "", page)
        val age = site.maxAgeSeconds["home"]
        if (site.homeGroups != null || site.feedCatalogV1 != null) {
            return documents.loadParsed(url, allowed, options, homeCacheId(plugin), bypassCache, age) {
                parseHome(plugin, url, it)
            }
        }
        return parseHome(plugin, url, documents.load(url, allowed, options, plugin.checksum, bypassCache, age))
    }

    override fun readCachedHome(plugin: InstalledPlugin, page: Int, options: FetchOptions): CachedListing {
        val site = requireNotNull(plugin.manifest.site) { "plugin has no site declaration" }
        val allowed = confirmedAllowlist(plugin)
        val url = site.listingUrl("home", allowed.first(), "", page)
        return when (val result = documents.readCached(url, allowed, options, homeCacheId(plugin), site.maxAgeSeconds["home"])) {
            is CacheOnlyDocument.Loaded -> CachedListing.Loaded(parseHome(plugin, url, result.body))
            CacheOnlyDocument.NotLoaded -> CachedListing.NotLoaded
        }
    }

    // Other operations may use the same URL without validating the Home groups.
    private fun homeCacheId(plugin: InstalledPlugin): String = when {
        plugin.manifest.site?.feedCatalogV1 != null -> "home-feed-v1:${plugin.checksum}"
        plugin.manifest.site?.homeGroups != null -> "home-groups-v1:${plugin.checksum}"
        else -> plugin.checksum
    }

    private fun parseHome(plugin: InstalledPlugin, url: String, document: String): HomeContent {
        val content = native.parseHomeDecoded(document, json.encodeToString(plugin.manifest))
        return content.copy(cards = content.cards.map { it.copy(thumb = resolveThumbUrl(it.thumb, url)) })
    }

    private fun parseListing(plugin: InstalledPlugin, url: String, html: String): List<Card> =
        native.parseListingDecoded(html, json.encodeToString(plugin.manifest)).map { card ->
            card.copy(thumb = resolveThumbUrl(card.thumb, url))
        }

    override fun fetchDetail(
        plugin: InstalledPlugin,
        id: String,
        options: FetchOptions,
        bypassCache: Boolean,
    ): Detail {
        val site = requireNotNull(plugin.manifest.site) { "plugin has no site declaration" }
        val template = requireNotNull(site.endpoints["detail"]) { "plugin has no detail endpoint" }
        val allowed = confirmedAllowlist(plugin)
        val domain = allowed.first()
        val isArticle = site.articleBodyV1 != null
        if (isArticle) require(isRelatedWorkIdentity(id)) { "invalid article identity" }
        val encodedId = URLEncoder.encode(id, "UTF-8")
        val url = template
            .replace("{domain}", domain)
            .replace("{id}", encodedId)
            .replace("{query}", "")
            .replace("{page}", "1")
        val age = site.maxAgeSeconds["detail"]
        val manifest = json.encodeToString(plugin.manifest)
        if (isArticle) {
            return documents.loadParsed(url, allowed, options, "article-detail-v1:${plugin.checksum}", bypassCache, age) {
                val article = native.parseDetailDecoded(it, manifest)
                check(!article.articleBlocks.isNullOrEmpty() && article.sources.isEmpty())
                // The request, never display content, supplies the work identity.
                article.copy(id = id)
            }
        }
        val html = documents.load(url, allowed, options, plugin.checksum, bypassCache, age)
        val detail = native.parseDetailDecoded(html, manifest)
        return detail.copy(
            poster = resolveThumbUrl(detail.poster, url),
            recommendations = detail.recommendations.map { it.copy(thumb = resolveThumbUrl(it.thumb, url)) },
        )
    }

    override fun localMarks(kind: MarkKind, change: MarkChange) = native.localMarks(root, kind, change)
    override fun favorites() = native.favorites(root)

    override fun previewFavoriteBulkRecovery(scope: FavoriteRecoveryScope) =
        native.previewFavoriteBulkRecovery(root, scope)

    override fun applyFavoriteBulkRecovery(scope: FavoriteRecoveryScope, snapshot: String) =
        native.applyFavoriteBulkRecovery(root, scope, snapshot)

    override fun removeUnavailableFavorites(missing: List<String>, unresolved: List<String>) =
        native.removeUnavailableFavorites(root, missing, unresolved)
    override fun resolveFavorite(key: String, action: com.ygsandbox.secureclient.domain.model.FavoriteResolution) = native.resolveFavorite(root, key, action)
    override fun setFavorite(card: Card, wanted: Boolean) = native.setFavorite(root, card, wanted)
    override fun loadCards(name: String): List<Card> = native.storageLoadCards(root, name)
    override fun saveCards(name: String, cards: List<Card>) = native.storageSaveCards(root, name, cards)

    override fun validateBridgeUrl(raw: String, httpsOnly: Boolean): String = native.validateBridgeUrlDecoded(raw, httpsOnly)

    override fun download(record: DownloadRecord, url: String, authorization: DownloadAuthorization) {
        require(authorization.allowedHosts.isNotEmpty()) { "no confirmed media host" }
        native.resumeDownloadDecoded(root, record, url, authorization)
    }

    override fun openDownload(record: DownloadRecord) = native.openDownload(root, record)

    override fun loadDownloads(): List<DownloadRecord> = native.storageLoadDownloads(root)
    override fun discardUnindexedStaging(): StagingCleanup = native.storageDiscardUnindexedStaging(root)
    override fun removeDownload(record: DownloadRecord): List<DownloadRecord> =
        native.storageRemoveDownload(root, record)
    override fun mediaPath(title: String): String = native.mediaPathDecoded(root, title)

    override fun fetchThumbnail(url: String, authorization: DownloadAuthorization): String =
        native.fetchThumbnailDecoded(root, url, authorization)

    override fun clearThumbnails() = native.clearThumbnailsDecoded(root)

    override val cachePolicy get() = docCache?.policy
    override fun isDocumentCacheEnabled(): Boolean = docCache?.isEnabled() ?: false
    override fun setDocumentCacheEnabled(value: Boolean) { docCache?.setEnabled(value) }
    override fun clearDocumentCache() { docCache?.clear() }
    override fun isRelayCacheShared(): Boolean = docCache?.isRelayCacheShared() ?: false
    override fun setRelayCacheShared(value: Boolean) { docCache?.setRelayCacheShared(value) }
}
