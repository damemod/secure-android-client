package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.FeatureSpec
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind
import com.ygsandbox.secureclient.domain.model.PluginManifest
import com.ygsandbox.secureclient.domain.model.SiteSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeShortcutsTest {
    private fun shortcut(id: String, query: String = "science") = InstalledPlugin(
        manifest = PluginManifest(id = id, kind = PluginKind.Feature,
            feature = FeatureSpec(extensionPoint = "home_shortcut", label = "Explore", config = mapOf("query" to query))),
        checksum = "checksum-$id", enabled = true, domainConfirmed = true,
    )

    @Test
    fun entriesRequireEnabledConfirmedValidRulesAndAreBounded() {
        val entries = listOf(
            shortcut("disabled").copy(enabled = false), shortcut("unconfirmed").copy(domainConfirmed = false),
            shortcut("blank", " "), shortcut("long", "x".repeat(41)), shortcut("control", "x\u202Ey"),
        ) + (1..8).map { shortcut("rule-$it") }
        assertEquals((1..5).map { "rule-$it" }, HomeShortcuts.collect(entries).map { it.id })
        assertEquals("checksum-rule-1", HomeShortcuts.collect(entries).first().checksum)
    }

    @Test
    fun entriesCannotSearchWithoutEnabledConfirmedSourceAndGrantedHost() {
        val source = InstalledPlugin(
            manifest = PluginManifest(kind = PluginKind.Site,
                site = SiteSpec(domains = listOf("example.invalid"), endpoints = mapOf("search" to "template"))),
            enabled = true, domainConfirmed = true,
        )
        assertTrue(HomeShortcuts.canSearch(source, listOf("example.invalid")))
        assertFalse(HomeShortcuts.canSearch(source, emptyList()))
        assertFalse(HomeShortcuts.canSearch(source.copy(domainConfirmed = false), listOf("example.invalid")))
        assertFalse(HomeShortcuts.canSearch(source.copy(enabled = false), listOf("example.invalid")))
        assertFalse(HomeShortcuts.canSearch(source.copy(manifest = source.manifest.copy(site = source.manifest.site!!.copy(endpoints = emptyMap()))), listOf("example.invalid")))
    }

    @Test
    fun tapRejectsChangedPluginOrSourceAndRevokedGrant() {
        val entry = shortcut("entry")
        val source = InstalledPlugin(
            manifest = PluginManifest(id = "source", kind = PluginKind.Site,
                site = SiteSpec(domains = listOf("example.invalid"), endpoints = mapOf("search" to "template"))),
            checksum = "source-v1", enabled = true, domainConfirmed = true,
        )
        fun resolve(plugins: List<InstalledPlugin>, current: InstalledPlugin, grants: List<String>) =
            HomeShortcuts.resolve(plugins, "entry", entry.checksum, current, "source", "source-v1", grants)
        val grants = listOf("example.invalid")
        assertEquals("science", resolve(listOf(entry), source, grants)?.query)
        assertNull(resolve(listOf(entry.copy(checksum = "new")), source, grants))
        assertNull(resolve(listOf(entry.copy(enabled = false)), source, grants))
        assertNull(resolve(listOf(entry), source.copy(checksum = "source-v2"), grants))
        assertNull(resolve(listOf(entry), source.copy(manifest = source.manifest.copy(id = "other")), grants))
        assertNull(resolve(listOf(entry), source, emptyList()))
    }
}
