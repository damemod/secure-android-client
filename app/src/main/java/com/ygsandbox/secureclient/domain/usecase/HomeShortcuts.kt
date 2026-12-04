package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind

/** A declarative entry can only search the source selected by the user. */
internal data class HomeShortcut(val id: String, val checksum: String, val label: String, val query: String)

internal object HomeShortcuts {
    const val MAX_ENTRIES = 5
    private const val MAX_TEXT = 40

    fun collect(plugins: List<InstalledPlugin>): List<HomeShortcut> = plugins.asSequence()
        .filter { it.enabled && it.domainConfirmed && it.manifest.kind == PluginKind.Feature }
        .mapNotNull { plugin ->
            val feature = plugin.manifest.feature ?: return@mapNotNull null
            if (feature.extensionPoint != "home_shortcut" || feature.config.keys != setOf("query")) return@mapNotNull null
            val label = feature.label.trim()
            val query = feature.config["query"]?.trim().orEmpty()
            if (plugin.manifest.id.isBlank() || !safeText(label) || !safeText(query)) return@mapNotNull null
            HomeShortcut(plugin.manifest.id, plugin.checksum, label, query)
        }
        .distinctBy { it.id }
        .take(MAX_ENTRIES)
        .toList()

    fun canSearch(source: InstalledPlugin?, confirmedDomains: List<String>): Boolean {
        if (source == null || !source.enabled || !source.domainConfirmed || source.manifest.kind != PluginKind.Site) return false
        val site = source.manifest.site ?: return false
        return site.endpoints.containsKey("search") && site.domains.any { it in confirmedDomains }
    }

    /** Check that the entry and source the user saw are still the active ones. */
    fun resolve(
        plugins: List<InstalledPlugin>, id: String, checksum: String,
        source: InstalledPlugin?, sourceId: String, sourceChecksum: String, confirmedDomains: List<String>,
    ): HomeShortcut? {
        if (source == null || source.manifest.id != sourceId || source.checksum != sourceChecksum ||
            !canSearch(source, confirmedDomains)) return null
        return collect(plugins).firstOrNull { it.id == id && it.checksum == checksum }
    }

    private fun safeText(value: String): Boolean = value.isNotBlank() &&
        value.codePointCount(0, value.length) <= MAX_TEXT &&
        value.codePoints().noneMatch { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() }
}
