package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Subscription
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind

/** Local, source-scoped search shortcuts. They never grant a network capability. */
internal object Subscriptions {
    const val MAX = 100

    fun supports(source: InstalledPlugin?): Boolean = source != null &&
        source.enabled && source.domainConfirmed && source.manifest.kind == PluginKind.Site &&
        source.installationId.isNotBlank() && source.checksum.isNotBlank() &&
        !source.manifest.site?.domains.isNullOrEmpty() &&
        source.manifest.site?.endpoints?.containsKey("search") == true

    fun source(item: Subscription, plugins: List<InstalledPlugin>): InstalledPlugin? =
        candidate(item, plugins)?.takeIf {
            item.sourceInstallationId.isNotBlank() && item.sourceChecksum.isNotBlank() &&
                it.installationId == item.sourceInstallationId && it.checksum == item.sourceChecksum
        }

    /** Candidate is shown for explicit user confirmation; it does not send a query. */
    fun candidate(item: Subscription, plugins: List<InstalledPlugin>): InstalledPlugin? =
        plugins.firstOrNull { it.manifest.id == item.sourceId && supports(it) }

    fun rebind(items: List<Subscription>, item: Subscription, confirmed: InstalledPlugin): List<Subscription> {
        if (item !in items || candidate(item, listOf(confirmed)) == null) return items
        return items.map {
            if (it == item) it.copy(
                sourceInstallationId = confirmed.installationId,
                sourceChecksum = confirmed.checksum,
            ) else it
        }
    }

    /** Never truncate a selected value when deciding which entry to remove. */
    fun matching(items: List<Subscription>, sourceId: String, kind: String, name: String): Subscription? {
        if (name.length > 1024) return null
        val key = BlockedContent.metadataKey(name)
        return items.firstOrNull {
            it.sourceId == sourceId && it.kind == kind && it.name.length <= 1024 &&
                BlockedContent.metadataKey(it.name) == key
        }
    }

    /** Filters only the user's local subscription list; it never sends a query. */
    fun filter(
        items: List<Subscription>,
        sourceNames: Map<String, String>,
        query: String,
        kind: String,
    ): List<Subscription> {
        val needle = BlockedContent.metadataKey(query)
        return items.filter {
            (kind == "all" || it.kind == kind) &&
                (needle.isEmpty() || BlockedContent.metadataKey(it.name).contains(needle) ||
                    BlockedContent.metadataKey(sourceNames[it.sourceId] ?: it.sourceId).contains(needle))
        }
    }

    fun add(items: List<Subscription>, source: InstalledPlugin?, kind: String, name: String): List<Subscription> {
        val sourceId = source?.manifest?.id ?: return items
        if (!supports(source) || !canAdd(items, sourceId, kind, name)) return items
        val label = name.trim()
        return items + Subscription(sourceId, kind, label, source.installationId, source.checksum)
    }

    fun canAdd(items: List<Subscription>, sourceId: String, kind: String, name: String): Boolean {
        if (kind !in setOf("tag", "author") || sourceId.isBlank() || sourceId.length > 80 || name.length > 1024) return false
        val key = BlockedContent.metadataKey(name.trim())
        return key.isNotBlank() && items.size < MAX && items.none {
            it.sourceId == sourceId && it.kind == kind && BlockedContent.metadataKey(it.name) == key
        }
    }
}
