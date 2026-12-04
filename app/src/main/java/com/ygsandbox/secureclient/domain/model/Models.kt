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
)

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
)

@Serializable
data class Subscription(
    val sourceId: String = "",
    val kind: String = "",
    val name: String = "",
)

@Serializable
data class Settings(
    val bridgeUrl: String = "",
    val autoplay: Boolean = false,
    val quality: Int = 720,
    val hideWatched: Boolean = true,
    val downloadDir: String = "",
    val enabledPlugins: List<String> = emptyList(),
    val confirmedDomains: List<String> = emptyList(),
    val themeMode: String = "system",
    val palette: String = "dynamic",
    val eyeComfort: Boolean = false,
    val showImages: Boolean = false,
    val connectionMode: String = "direct",
    val blockedTerms: List<String> = emptyList(),
    val blockedTags: List<String> = emptyList(),
    val blockedAuthors: List<String> = emptyList(),
    val subscriptions: List<Subscription> = emptyList(),
)

/** One item in the offline library. No remote URL is stored. */
@Serializable
data class DownloadRecord(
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
)

@Serializable
enum class PluginKind {
    @SerialName("site") Site,
    @SerialName("feature") Feature,
}

@Serializable
data class SiteSpec(
    val documentFormat: String = "html",
    val domains: List<String> = emptyList(),
    val endpoints: Map<String, String> = emptyMap(),
    val selectors: Map<String, SelectorRule> = emptyMap(),
    val mediaHosts: List<String> = emptyList(),
)

@Serializable
data class FeatureSpec(
    val extensionPoint: String = "",
    val label: String = "",
    val config: Map<String, String> = emptyMap(),
)

@Serializable
data class SelectorRule(
    val selector: String = "",
    val extract: String = "text",
    val multiple: Boolean = false,
)
