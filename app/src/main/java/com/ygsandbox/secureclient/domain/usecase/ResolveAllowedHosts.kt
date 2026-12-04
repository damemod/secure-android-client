package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.InstalledPlugin

/**
 * Derives the exact host set a media action may target. A host is usable only
 * when the active plugin declares it AND the user confirmed it. The native core
 * re-checks this set on every byte-range request; this pure function keeps the
 * UI-side gate identical for streaming, download, and thumbnail requests.
 */
class ResolveAllowedHosts {
    operator fun invoke(plugin: InstalledPlugin?, confirmedDomains: Set<String>): List<String> =
        plugin?.manifest?.site?.mediaHosts.orEmpty().filter { it in confirmedDomains }.distinct()
}
