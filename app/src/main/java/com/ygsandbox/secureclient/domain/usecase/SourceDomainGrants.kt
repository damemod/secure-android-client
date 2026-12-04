package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind

/** Preserve only existing grants that another approved source still uses.
 * An unconfirmed import with the same hostname cannot keep a grant alive. */
internal fun retainOtherSourceGrants(
    confirmed: List<String>,
    removed: InstalledPlugin?,
    remaining: List<InstalledPlugin>,
): List<String> {
    fun hosts(plugin: InstalledPlugin?) =
        plugin?.manifest?.site?.let { it.domains + it.mediaHosts }.orEmpty()
    val oldHosts = hosts(removed).toSet()
    if (oldHosts.isEmpty()) return confirmed
    val stillApproved = remaining.asSequence()
        .filter { it.enabled && it.domainConfirmed && it.manifest.kind == PluginKind.Site }
        .flatMap { hosts(it).asSequence() }
        .toSet()
    return confirmed.filter { it !in oldHosts || it in stillApproved }
}
