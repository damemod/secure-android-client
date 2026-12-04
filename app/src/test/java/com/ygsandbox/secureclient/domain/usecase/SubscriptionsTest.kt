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
    @Test
    fun subscriptionsAreScopedToSourceAndKindAndDoNotGrantHosts() {
        val items = Subscriptions.add(emptyList(), "source.one", "tag", "Ｓｃｉｅｎｃｅ")
        assertEquals(items, Subscriptions.add(items, "source.one", "tag", "science"))
        val otherSource = Subscriptions.add(items, "source.two", "tag", "science")
        val otherKind = Subscriptions.add(otherSource, "source.one", "author", "science")
        assertEquals(3, otherKind.size)
        assertEquals(otherKind, Subscriptions.add(otherKind, "source.one", "unknown", "science"))
        val options = BuildFetchOptions()(Settings(subscriptions = otherKind, blockedAuthors = listOf("alice")))
        assertTrue(options.confirmedDomains.isEmpty())
    }

    @Test
    fun onlyOriginalEnabledConfirmedSearchableSiteCanOpen() {
        val item = Subscription("site.one", "tag", "Art")
        val plugin = InstalledPlugin(
            PluginManifest(id = "site.one", kind = PluginKind.Site,
                site = SiteSpec(endpoints = mapOf("search" to "https://example.invalid/"))),
            domainConfirmed = true, enabled = true,
        )
        assertEquals(plugin, Subscriptions.source(item, listOf(plugin)))
        assertEquals(null, Subscriptions.source(item, listOf(plugin.copy(enabled = false))))
        assertEquals(null, Subscriptions.source(item, listOf(plugin.copy(domainConfirmed = false))))
        assertEquals(null, Subscriptions.source(item.copy(sourceId = "site.two"), listOf(plugin)))
        assertEquals(null, Subscriptions.source(item, listOf(plugin.copy(manifest =
            plugin.manifest.copy(site = SiteSpec(endpoints = mapOf("home" to "/")))))))
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun kotlinWireFormatRoundTripsLocalRulesAndUsesRustFieldNames() {
        val json = Json { namingStrategy = JsonNamingStrategy.SnakeCase; encodeDefaults = true }
        val settings = Settings(blockedTags = listOf("art"),
            subscriptions = listOf(Subscription("site.one", "tag", "Art")))
        val encoded = json.encodeToString(settings)
        assertTrue(encoded.contains("\"source_id\":\"site.one\""))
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
            Subscriptions.add(acc, "source.one", "tag", "tag$n")
        }
        assertEquals(Subscriptions.MAX, items.size)
        assertEquals(items, Subscriptions.add(items, "source.one", "tag", "overflow"))
    }
}
