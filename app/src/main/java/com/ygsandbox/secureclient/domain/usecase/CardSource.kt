package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind

/** Never send a saved identifier to a different or unconfirmed source. */
internal object CardSource {
    fun resolve(card: Card, plugins: List<InstalledPlugin>, confirmedDomains: List<String>): InstalledPlugin? {
        if (card.sourceId.isBlank() || card.sourceChecksum.isBlank()) return null
        return plugins.firstOrNull { plugin ->
            val site = plugin.manifest.site
            plugin.manifest.id == card.sourceId && plugin.checksum == card.sourceChecksum &&
                plugin.enabled && plugin.domainConfirmed &&
                plugin.manifest.kind == PluginKind.Site && site != null &&
                site.endpoints.containsKey("detail") && site.domains.any { it in confirmedDomains }
        }
    }
}
