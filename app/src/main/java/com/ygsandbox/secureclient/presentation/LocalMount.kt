package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.*

internal fun InstalledPlugin.bindingIdentity(): PackIdentity? =
    if (manifest.id.isBlank() || checksum.isBlank() || installationId.isBlank()) null
    else PackIdentity(manifest.id, installationId, checksum)

internal fun InstalledPlugin.visualPackage() = manifest.presentation != null || manifest.theme != null

// This is a host binding choice, never accepted as a manifest option.
internal const val BLOCK_INHERITED_PACK = "@host-default"

// Visual packages are inert until selected in this editor. Unlike features,
// they do not participate in the separate feature-enable switch.
private fun InstalledPlugin.configurable() = when (manifest.kind) {
    PluginKind.Theme -> manifest.theme != null
    PluginKind.Presentation -> manifest.presentation != null
    PluginKind.Feature -> enabled && domainConfirmed && manifest.feature?.mount != null
    PluginKind.Site -> false
}

internal fun InstalledPlugin.packOptions(): List<String> = when (manifest.kind) {
    PluginKind.Theme -> listOf("indigo", "ocean", "forest", "rose", "amber", "slate")
    PluginKind.Presentation -> listOf("grid", "list", "table")
    PluginKind.Feature -> when (manifest.feature?.extensionPoint) {
        "sort" -> listOf("asc", "desc")
        "filter" -> listOf("include", "exclude")
        else -> emptyList()
    }
    else -> emptyList()
}

internal fun AppState.pauseVisual(settings: Settings, pack: InstalledPlugin, pause: Boolean): Settings? {
    if (temporary || !pack.visualPackage() || plugins.none { it === pack }) return null
    val key = pack.bindingIdentity() ?: return null
    val installed = plugins.filter { it.visualPackage() }.mapNotNull { it.bindingIdentity() }.toSet()
    val kept = settings.pausedVisualPacks.filter { it != key && it in installed }
    if (pause && kept.size >= 256) return null
    return settings.copy(pausedVisualPacks = if (pause) kept + key else kept)
}

/** Site rows override global rows of the same visual kind, or the same feature. */
internal fun AppState.updatedPackBindings(
    latest: Settings, pack: InstalledPlugin, source: InstalledPlugin?, option: String, remove: Boolean,
): Settings? {
    if (temporary || plugins.none { it === pack } || !pack.configurable()) return null
    val key = pack.bindingIdentity() ?: return null
    val scope = source?.let {
        if (activePlugin !== it || !it.enabled || !it.domainConfirmed || it.manifest.kind != PluginKind.Site) return null
        it.bindingIdentity() ?: return null
    }
    if (option.isNotEmpty() && option !in pack.packOptions() && !(scope != null && option == BLOCK_INHERITED_PACK)) return null
    val kind = pack.manifest.kind
    // Discard obsolete installation identities on the next explicit edit.
    val installed = plugins.mapNotNull { it.bindingIdentity() }.toSet()
    val kept = latest.packBindings.filter {
        it.pack in installed && (it.source == null || it.source in installed) &&
            !(it.source == scope && it.kind == kind && (it.pack == key || (!remove && kind != PluginKind.Feature)))
    }
    if (!remove && kept.size >= 256) return null
    return latest.copy(packBindings = if (remove) kept else kept + PackBinding(kind, key, scope, option))
}

internal fun AppState.effectivePack(kind: PluginKind, feature: InstalledPlugin? = null): Pair<InstalledPlugin, PackBinding>? {
    if (temporary) return null
    val source = activePlugin?.takeIf { it.enabled && it.domainConfirmed && it.manifest.kind == PluginKind.Site }
        ?.bindingIdentity() ?: return null
    val rows = settings.packBindings
    for (scope in listOf(source, null)) {
        for (row in rows) {
            if (row.source != scope || row.kind != kind) continue
            val pack = if (feature != null) {
                feature.takeIf { it.bindingIdentity() == row.pack }
            } else plugins.firstOrNull { it.bindingIdentity() == row.pack }
            if (pack == null) continue
            if (pack.manifest.kind != kind || !pack.configurable()) continue
            if (pack.visualPackage() && row.pack in settings.pausedVisualPacks) return null
            if (scope != null && row.option == BLOCK_INHERITED_PACK) return null
            if (row.option.isNotEmpty() && row.option !in pack.packOptions()) continue
            return pack to row
        }
    }
    return null
}

internal fun AppState.listingPlugins(): List<InstalledPlugin> = plugins.filter { plugin ->
    val page = plugin.manifest.feature?.mount
    page == null || (((tab == Tab.Home && page in setOf("home","listing")) ||
        (tab == Tab.Search && page in setOf("search","listing"))) &&
        effectivePack(PluginKind.Feature, plugin) != null)
}

internal fun AppState.featureOption(plugin: InstalledPlugin): String? =
    if (plugin.manifest.feature?.mount == null) null
    else effectivePack(PluginKind.Feature, plugin)?.second?.option?.takeIf { it.isNotEmpty() }

internal fun AppState.categoryNames(): Map<String,String> = buildMap {
    if (tab == Tab.Home) putAll(homeCategoryLabels)
    for (plugin in listingPlugins()) {
        val feature = plugin.manifest.feature ?: continue
        if (feature.extensionPoint == "category_map" && feature.mount != null) {
            val from = feature.config["from"] ?: continue
            val to = feature.config["to"] ?: continue
            put(from,to)
        }
    }
}
