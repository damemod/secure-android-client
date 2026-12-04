package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Subscription
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind

/** Local, source-scoped search shortcuts. They never grant a network capability. */
internal object Subscriptions {
    const val MAX = 100

    fun source(item: Subscription, plugins: List<InstalledPlugin>): InstalledPlugin? =
        plugins.firstOrNull {
            it.manifest.id == item.sourceId && it.enabled && it.domainConfirmed &&
                it.manifest.kind == PluginKind.Site &&
                it.manifest.site?.endpoints?.containsKey("search") == true
        }

    fun add(items: List<Subscription>, sourceId: String, kind: String, name: String): List<Subscription> {
        if (kind !in setOf("tag", "author") || sourceId.isBlank() || sourceId.length > 80) return items
        if (name.length > 1024) return items
        val label = name.trim()
        val key = BlockedContent.metadataKey(label)
        if (key.isBlank() || items.size >= MAX || items.any {
            it.sourceId == sourceId && it.kind == kind && BlockedContent.metadataKey(it.name) == key
        }) return items
        return items + Subscription(sourceId, kind, label)
    }
}
