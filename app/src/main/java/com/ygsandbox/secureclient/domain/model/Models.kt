package com.ygsandbox.secureclient.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Plain-text card rendered from a plugin's card selector. */
@Serializable
data class Card(
    val id: String = "",
    val title: String = "",
    val thumb: String = "",
    val duration: String = "",
    val badges: List<String> = emptyList(),
    val author: String = "",
    val sourceId: String = "",
    val sourceChecksum: String = "",
    val categoryIds: List<String>? = null,
)

@Serializable
data class HomeContent(
    val cards: List<Card>,
    val categoryLabels: Map<String, String> = emptyMap(),
    val announcements: List<String> = emptyList(),
)

@Serializable
data class Favorites(val ids: Set<String>, val cards: List<Card>, val unresolved: Map<String, List<Card>> = emptyMap())

enum class FavoriteRecoveryScope(val token: String) {
    Missing("missing"), Unresolved("unresolved"), Both("both")
}

@Serializable
data class FavoriteRecoveryPreview(val snapshot: String, val missing: Int, val unresolved: Int)

enum class FavoriteResolution(val token: String) {
    RemoveMissing("remove_missing"), RemoveLegacy("remove_legacy"), UseSource("use_source"), UseUnbound("use_unbound")
}

@Serializable
data class Source(
    val label: String = "",
    val url: String = "",
    val quality: Int = 0,
)

@Serializable
data class Detail(
    val id: String = "",
    val title: String = "",
    val poster: String = "",
    val description: String = "",
    val sources: List<Source> = emptyList(),
    val tags: List<String> = emptyList(),
    val author: String = "",
    val related: List<Card> = emptyList(),
    val episodes: List<Episode> = emptyList(),
    val recommendations: List<ContentReference> = emptyList(),
    val articleBlocks: List<ArticleBlock>? = null,
)

@Serializable
data class ContentReference(val id: String, val title: String, val thumb: String = "", val group: String = "")

typealias Episode = ContentReference

@Serializable
data class Subscription(
    val sourceId: String = "",
    val kind: String = "",
    val name: String = "",
    val sourceInstallationId: String = "",
    val sourceChecksum: String = "",
)

@Serializable
data class Settings(
    val bridgeUrl: String = "",
    val relayHttpsOnly: Boolean = true,
    val autoplay: Boolean = false,
    val quality: Int = 720,
    val hideWatched: Boolean = true,
    val downloadDir: String = "",
    val enabledPlugins: List<String> = emptyList(),
    val themeMode: String = "system",
    val palette: String = "dynamic",
    val eyeComfort: Boolean = false,
    val showImages: Boolean = false,
    val connectionMode: String = "direct",
    val blockedTerms: List<String> = emptyList(),
    val blockedTags: List<String> = emptyList(),
    val blockedAuthors: List<String> = emptyList(),
    val subscriptions: List<Subscription> = emptyList(),
    val packBindings: List<PackBinding> = emptyList(),
    val pausedVisualPacks: List<PackIdentity> = emptyList(),
)

@Serializable
data class PackIdentity(val id: String, val installationId: String, val checksum: String)

@Serializable
data class PackBinding(
    val kind: PluginKind,
    val pack: PackIdentity,
    val source: PackIdentity? = null,
    val option: String = "",
)

/** One item in the offline library. No remote URL is stored. */
@Serializable
data class StagingCleanup(
    val keysCleared: Int,
    val keysNotCleared: Int,
    val scanIncomplete: Boolean,
)

@Serializable
data class DownloadRecord(
    val generation: String = "",
    val sourceId: String = "",
    val title: String = "",
    val storageKey: String = "",
    val quality: Int = 0,
    val total: Long = 0,
    val createdAt: Long = 0,
)

@Serializable
data class InstalledPlugin(
    val manifest: PluginManifest,
    val checksum: String = "",
    val domainConfirmed: Boolean = false,
    val enabled: Boolean = false,
    val installationId: String = "",
)

@Serializable
data class PluginManifest(
    val schema: String = "1",
    val id: String = "",
    val name: String = "",
    val version: String = "",
    val kind: PluginKind = PluginKind.Site,
    val description: String = "",
    val permissions: List<String> = emptyList(),
    val site: SiteSpec? = null,
    val feature: FeatureSpec? = null,
    val presentation: PresentationSpec? = null,
    val theme: ThemeSpec? = null,
)

@Serializable
enum class PluginKind {
    @SerialName("site") Site,
    @SerialName("feature") Feature,
    @SerialName("presentation") Presentation,
    @SerialName("theme") Theme,
}

@Serializable
enum class HomeCategoryPlacement {
    @SerialName("top") Top,
    @SerialName("rail") Rail,
}

@Serializable
enum class DetailField {
    @SerialName("description") Description,
    @SerialName("author") Author,
    @SerialName("tags") Tags,
}

@Serializable
sealed class DetailLayoutNode {
    @Serializable @SerialName("column")
    data class Column(val children: List<DetailLayoutNode>) : DetailLayoutNode()
    @Serializable @SerialName("row")
    data class Row(val children: List<DetailLayoutNode>) : DetailLayoutNode()
    @Serializable @SerialName("field")
    data class Field(val field: DetailField) : DetailLayoutNode()
    @Serializable @SerialName("when_present")
    data class WhenPresent(val field: DetailField, val child: DetailLayoutNode) : DetailLayoutNode()
}

@Serializable
sealed class DetailMetadataSlotPatch {
    @Serializable @SerialName("remove")
    data object Remove : DetailMetadataSlotPatch()

    @Serializable @SerialName("replace")
    data class Replace(val layout: DetailLayoutNode) : DetailMetadataSlotPatch()
}

@Serializable
data class PresentationSpec(
    val layout: String,
    val metadata: String,
    val pageLayouts: Map<String, String> = emptyMap(),
    val homeCategoryPlacement: HomeCategoryPlacement? = null,
    val detailFields: List<DetailField>? = null,
    val detailLayout: DetailLayoutNode? = null,
    @SerialName("detail_metadata_slot_v1") val detailMetadataSlotV1: DetailMetadataSlotPatch? = null,
) {
    fun onPage(page: String): PresentationSpec = pageLayouts[page]?.let { copy(layout = it) } ?: this
}

@Serializable
data class ThemeSpec(val palette: String)

@Serializable
data class SiteSpec(
    val documentFormat: String = "html",
    val domains: List<String> = emptyList(),
    val endpoints: Map<String, String> = emptyMap(),
    val selectors: Map<String, SelectorRule> = emptyMap(),
    val mediaHosts: List<String> = emptyList(),
    val fieldAliases: Map<String, List<String>> = emptyMap(),
    val categories: CategoryRecipe? = null,
    val cardIdAttribute: String? = null,
    val episodes: EpisodeSpec? = null,
    val recommendations: EpisodeSpec? = null,
    val maxAgeSeconds: Map<String, Int> = emptyMap(),
    val detailSections: SectionPolicy? = null,
    val homeGroups: HomeGroups? = null,
    val localPages: LocalPages? = null,
    @SerialName("catalog_detail_v1") val catalogDetailV1: CatalogDetailPage? = null,
    @SerialName("article_body_v1") val articleBodyV1: ArticleBodyRecipe? = null,
    @SerialName("feed_catalog_v1") val feedCatalogV1: FeedCatalog? = null,
)

@Serializable
data class FeedCatalog(val pathPrefix: String)

@Serializable
data class CatalogDetailPage(val id: String, val title: String, val directPlay: Boolean = false)

@Serializable
data class LocalPages(val version: Int, val entry: String, val pages: List<LocalPage>)

@Serializable
data class LocalPage(val id: String, val title: String, val body: String? = null, val links: List<LocalPageLink>)

@Serializable
data class LocalPageLink(val id: String, val label: String, val target: String)

@Serializable
data class HomeGroups(val categories: String? = null, val announcements: String? = null)

@Serializable
data class SectionPolicy(val rules: List<SectionRule>, val otherwise: SectionMode) {
    fun mode(contentId: String, tags: List<String>): SectionMode =
        rules.firstOrNull { (it.contentId == null || it.contentId == contentId) &&
            (it.tag == null || it.tag in tags) }?.show ?: otherwise
}

@Serializable
data class SectionRule(val contentId: String? = null, val tag: String? = null, val show: SectionMode)

@Serializable
enum class SectionMode {
    @SerialName("episodes") Episodes, @SerialName("recommendations") Recommendations,
    @SerialName("both") Both, @SerialName("neither") Neither,
}

@Serializable
data class CategoryRecipe(val field: String, val labels: Map<String, String>)

@Serializable
data class EpisodeSpec(val items: String, val id: String, val title: String, val thumb: String? = null, val group: String? = null)

@Serializable
data class FeatureSpec(
    val extensionPoint: String = "",
    val label: String = "",
    val config: Map<String, String> = emptyMap(),
    val mount: String? = null,
)

@Serializable
data class SelectorRule(
    val selector: String = "",
    val extract: String = "text",
    val multiple: Boolean = false,
)
