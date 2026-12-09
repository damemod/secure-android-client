package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.InstalledPlugin

/** An explicit handoff of the site's public-looking origin, never a content or relay URL. */
internal object ExternalSourcePage {
    private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val excluded = setOf("localhost", "local", "internal", "home", "lan", "onion", "test", "invalid", "example")

    fun destination(
        expected: InstalledPlugin,
        latest: List<InstalledPlugin>?,
        temporary: Boolean,
    ): String? {
        if (temporary || latest?.any { it === expected } != true ||
            !expected.canOpenAsSource() || expected.bindingIdentity() == null
        ) return null
        val host = expected.manifest.site?.domains?.firstOrNull() ?: return null
        if (host.length !in 3..253) return null
        val labels = host.split('.')
        val tld = labels.last()
        if (labels.size < 2 || labels.any { !label.matches(it) } ||
            tld.isEmpty() || tld.first() !in 'a'..'z' || tld in excluded
        ) return null
        return "https://$host/"
    }
}
