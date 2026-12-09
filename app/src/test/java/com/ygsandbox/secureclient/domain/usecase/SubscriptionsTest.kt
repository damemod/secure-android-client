package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionsTest {
    private fun site(id: String) = InstalledPlugin(
        PluginManifest(id = id, kind = PluginKind.Site,
            site = SiteSpec(domains = listOf("example.invalid"), endpoints = mapOf("search" to "https://example.invalid/"))),
        checksum = "digest-$id", installationId = "installation-$id", domainConfirmed = true, enabled = true,
    )
    @Test
    fun subscriptionsAreScopedToSourceAndKindAndDoNotGrantHosts() {
        val items = Subscriptions.add(emptyList(), site("source.one"), "tag", "Ｓｃｉｅｎｃｅ")
        assertEquals(items, Subscriptions.add(items, site("source.one"), "tag", "science"))
        val otherSource = Subscriptions.add(items, site("source.two"), "tag", "science")
        val otherKind = Subscriptions.add(otherSource, site("source.one"), "author", "science")
        assertEquals(3, otherKind.size)
        assertEquals(otherKind, Subscriptions.add(otherKind, site("source.one"), "unknown", "science"))
        val options = BuildFetchOptions()(Settings(subscriptions = otherKind, blockedAuthors = listOf("alice")))
        assertEquals(null, options.authorization)
    }

    @Test
    fun longMetadataCannotMatchOrRemoveAShorterSubscription() {
        val shortName = "a".repeat(1024)
        val item = Subscription("source.one", "tag", shortName)
        val items = listOf(item)
        assertEquals(item, Subscriptions.matching(items, "source.one", "tag", shortName))
        assertEquals(null, Subscriptions.matching(items, "source.one", "tag", shortName + "b"))
        assertEquals(null, Subscriptions.matching(items, "source.two", "tag", shortName))
        assertEquals(null, Subscriptions.matching(items, "source.one", "author", shortName))
        assertEquals(false, Subscriptions.canAdd(items, "source.one", "tag", shortName + "b"))
    }

    @Test
    fun onlyOriginalEnabledConfirmedSearchableSiteCanOpen() {
        val plugin = site("site.one")
        val item = Subscriptions.add(emptyList(), plugin, "tag", "Art").single()
        assertEquals(plugin, Subscriptions.source(item, listOf(plugin)))
        assertEquals(null, Subscriptions.source(item, listOf(plugin.copy(enabled = false))))
        assertEquals(null, Subscriptions.source(item, listOf(plugin.copy(domainConfirmed = false))))
        assertEquals(null, Subscriptions.source(item.copy(sourceId = "site.two"), listOf(plugin)))
        val homeOnly = plugin.copy(manifest = plugin.manifest.copy(
            site = plugin.manifest.site!!.copy(endpoints = mapOf("home" to "/")),
        ))
        assertEquals(null, Subscriptions.source(item, listOf(homeOnly)))
        assertEquals(null, Subscriptions.candidate(item, listOf(homeOnly)))
        assertEquals(emptyList<Subscription>(), Subscriptions.add(emptyList(), homeOnly, "tag", "Art"))
        assertEquals(false, Subscriptions.supports(homeOnly))
        assertEquals(true, Subscriptions.supports(plugin))
        assertEquals(false, Subscriptions.supports(plugin.copy(domainConfirmed = false)))
        assertEquals(listOf(item), Subscriptions.rebind(listOf(item), item, homeOnly))
        assertEquals(null, Subscriptions.source(item, listOf(plugin.copy(installationId = "other-install"))))
        assertEquals(null, Subscriptions.source(item, listOf(plugin.copy(checksum = "other-digest"))))
    }

    @Test
    fun legacyOrReplacedSourceMustBeReboundExplicitlyBeforeSearch() {
        val legacy = Subscription("site.one", "author", "Alice")
        val replacement = site("site.one").copy(installationId = "new")
        assertEquals(null, Subscriptions.source(legacy, listOf(replacement)))
        assertEquals(replacement, Subscriptions.candidate(legacy, listOf(replacement)))
        assertEquals(listOf(legacy), Subscriptions.rebind(listOf(legacy), legacy, replacement.copy(domainConfirmed = false)))
        val bound = Subscriptions.rebind(listOf(legacy), legacy, replacement).single()
        assertEquals(replacement, Subscriptions.source(bound, listOf(replacement)))
        assertEquals(null, Subscriptions.source(bound, listOf(replacement.copy(installationId = "reinstalled"))))
        assertEquals(null, Subscriptions.source(bound, listOf(replacement.copy(checksum = "updated"))))
        assertTrue(Subscriptions.rebind(emptyList(), legacy, replacement).isEmpty())
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun kotlinWireFormatRoundTripsLocalRulesAndUsesRustFieldNames() {
        val json = Json { namingStrategy = JsonNamingStrategy.SnakeCase; encodeDefaults = true }
        val legacy = json.decodeFromString<Subscription>("""{"source_id":"site.one","kind":"tag","name":"Art"}""")
        assertEquals("", legacy.sourceInstallationId)
        assertEquals("", legacy.sourceChecksum)
        val settings = Settings(blockedTags = listOf("art"),
            subscriptions = listOf(Subscription("site.one", "tag", "Art")))
        val encoded = json.encodeToString(settings)
        assertTrue(encoded.contains("\"source_id\":\"site.one\""))
        assertTrue(encoded.contains("\"source_installation_id\":\"\""))
        assertTrue(encoded.contains("\"blocked_tags\":[\"art\"]"))
        assertEquals(settings, json.decodeFromString<Settings>(encoded))
    }

    @Test
    fun localFilterFindsNamesAndSourcesWithoutChangingOrderOrSavedItems() {
        val items = listOf(
            Subscription("source.one", "tag", "Ｓｃｉｅｎｃｅ"),
            Subscription("source.two", "author", "Alice"),
            Subscription("source.one", "author", "Sam"),
        )
        val sources = mapOf("source.one" to "Demo Library", "source.two" to "Other")
        assertEquals(listOf(items[0]), Subscriptions.filter(items, sources, "science", "all"))
        assertEquals(listOf(items[2]), Subscriptions.filter(items, sources, "DEMO", "author"))
        assertEquals(listOf(items[1], items[2]), Subscriptions.filter(items, sources, "", "author"))
        assertTrue(Subscriptions.filter(items, sources, "missing", "tag").isEmpty())
        assertEquals(listOf(items[1]), Subscriptions.filter(items, mapOf("source.one" to "Demo"), "source.two", "all"))
        assertEquals(3, items.size)
    }

    @Test
    fun subscriptionsAreBounded() {
        val items = (1..Subscriptions.MAX).fold(emptyList<com.ygsandbox.secureclient.domain.model.Subscription>()) { acc, n ->
            Subscriptions.add(acc, site("source.one"), "tag", "tag$n")
        }
        assertEquals(Subscriptions.MAX, items.size)
        assertEquals(items, Subscriptions.add(items, site("source.one"), "tag", "overflow"))
    }
}
