package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.InstalledPlugin

/** Media hosts belong to an explicitly confirmed installation. */
class ResolveAllowedHosts {
    operator fun invoke(plugin: InstalledPlugin?): List<String> =
        plugin?.takeIf { it.enabled && it.domainConfirmed }?.manifest?.site?.mediaHosts.orEmpty().distinct()
}
