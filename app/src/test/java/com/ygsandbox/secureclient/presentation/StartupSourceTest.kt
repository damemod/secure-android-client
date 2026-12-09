package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginManifest
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class StartupSourceTest {
    private val a = InstalledPlugin(PluginManifest(id = "a"), "sum-a", true, true, "install-a")
    private val b = InstalledPlugin(PluginManifest(id = "b"), "sum-b", true, true, "install-b")

    @Test fun restoresTheExplicitChoiceInsteadOfTheFirstSource() {
        val reloaded = b.copy()
        assertSame(reloaded, startupSource(listOf(a, reloaded), b.bindingIdentity()))
    }

    @Test fun staleOrUnauthorizedChoicesCannotOverrideTheDefault() {
        val saved = b.bindingIdentity()
        for (candidate in listOf(b.copy(enabled = false), b.copy(domainConfirmed = false),
            b.copy(installationId = "different"), b.copy(checksum = "changed"))) {
            assertSame(a, startupSource(listOf(a, candidate), saved))
        }
        assertNull(startupSource(listOf(b.copy(domainConfirmed = false)), saved))
    }
}
