package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginManifest
import com.ygsandbox.secureclient.domain.model.SiteSpec
import org.junit.Assert.*
import org.junit.Test

class ExternalSourcePageTest {
    private fun source(host: String) = InstalledPlugin(
        manifest = PluginManifest(id = "source", site = SiteSpec(
            domains = listOf(host),
            endpoints = mapOf("home" to "https://$host/?sensitive=ignored"),
        )),
        checksum = "digest", installationId = "install", enabled = true, domainConfirmed = true,
    )
    @Test fun onlyTheOriginLeavesTheAppAndTheCurrentInstallationMustStillMatch() {
        val origin = source("example.com")
        assertEquals("https://example.com/", ExternalSourcePage.destination(origin, listOf(origin), false))
        assertNull(ExternalSourcePage.destination(origin, listOf(origin.copy(installationId = "other")), false))
        assertNull(ExternalSourcePage.destination(origin, null, false))
        assertNull(ExternalSourcePage.destination(origin, listOf(origin), true))
        val revoked = origin.copy(domainConfirmed = false)
        assertNull(ExternalSourcePage.destination(revoked, listOf(revoked), false))
    }

    @Test fun rejectsNumericLocalAndNonHostInputs() {
        for (raw in listOf("127.0.0.1", "0x7f.0x0.0x0.0x1", "localhost", "host.local", "example.com/path",
            "example.com:443", "user@example.com", "example.com.", "example..com", "example.com?item=abc")) {
            val plugin = source(raw)
            assertNull(raw, ExternalSourcePage.destination(plugin, listOf(plugin), false))
        }
    }
}
