package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.FeatureSpec
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind
import com.ygsandbox.secureclient.domain.model.PluginManifest
import org.junit.Assert.assertEquals
import org.junit.Test

class ApplyFeaturePluginsTest {
    private val apply = ApplyFeaturePlugins()

    @Test
    fun durationSortOrdersNumericallyAndKeepsUnknownLast() {
        val cards = listOf(
            Card(id = "missing"), Card(id = "long", duration = "1:00:00"),
            Card(id = "short", duration = "8:10"), Card(id = "medium", duration = "12:10"),
        )
        val asc = plugin("sort", "by" to "duration")
        val desc = plugin("sort", "by" to "duration", "order" to "desc")
        assertEquals(listOf("short", "medium", "long", "missing"), apply(cards, listOf(asc)).map { it.id })
        assertEquals(listOf("long", "medium", "short", "missing"), apply(cards, listOf(desc)).map { it.id })
    }

    @Test
    fun filtersMatchLiteralTextAndDisabledRulesHaveNoEffect() {
        val cards = listOf(Card(id = "a", badges = listOf("[Extras]")), Card(id = "b", badges = listOf("Extras")))
        val built = plugin("filter", "key" to "badges", "contains" to "[extras]")
        val excluded = plugin("filter", "key" to "badges", "contains" to "[extras]", "mode" to "exclude")
        assertEquals(listOf(cards.first()), apply(cards, listOf(built)))
        assertEquals(listOf(cards.last()), apply(cards, listOf(excluded)))
        assertEquals(cards, apply(cards, listOf(excluded.copy(enabled = false))))
    }

    @Test
    fun unknownLegacyModeLeavesListUnchanged() {
        val cards = listOf(Card(title = "Keep this"))
        val rule = plugin("filter", "key" to "title", "contains" to "missing", "mode" to "invalid")
        assertEquals(cards, apply(cards, listOf(rule)))
    }

    @Test
    fun authorRulesUseLocalMetadataAndKeepMissingAuthorsLast() {
        val cards = listOf(
            Card(id = "missing"), Card(id = "b", author = "Bob"),
            Card(id = "a", author = "alice"), Card(id = "a2", author = "Alice"),
        )
        assertEquals(listOf("a", "a2", "b", "missing"),
            apply(cards, listOf(plugin("sort", "by" to "author"))).map { it.id })
        assertEquals(listOf("b", "a", "a2", "missing"),
            apply(cards, listOf(plugin("sort", "by" to "author", "order" to "desc"))).map { it.id })
        assertEquals(listOf("a", "a2"),
            apply(cards, listOf(plugin("filter", "key" to "author", "contains" to "ALICE"))).map { it.id })
    }

    @Test
    fun durationRangeIsInclusiveAndHandlesMissingAndInvalidMetadata() {
        val cards = listOf(
            Card(id = "short", duration = "9:59"), Card(id = "min", duration = "10:00"),
            Card(id = "max", duration = "30:00"), Card(id = "long", duration = "30:01"),
            Card(id = "unknown", duration = "live"),
        )
        val range = plugin("duration_range", "min-seconds" to "600", "max-seconds" to "1800")
        assertEquals(listOf("min", "max"), apply(cards, listOf(range)).map { it.id })
        val includeUnknown = plugin("duration_range", "min-seconds" to "600", "max-seconds" to "1800", "include-unknown" to "true")
        assertEquals(listOf("min", "max", "unknown"), apply(cards, listOf(includeUnknown)).map { it.id })
        for (invalid in listOf(
            plugin("duration_range"),
            plugin("duration_range", "min-seconds" to "1801", "max-seconds" to "1800"),
            plugin("duration_range", "min-seconds" to "4294967296"),
            plugin("duration_range", "min-seconds" to "+1"),
            plugin("duration_range", "min-seconds" to "1", "include-unknown" to "maybe"),
            plugin("duration_range", "min-seconds" to "1", "unexpected" to "x"),
        )) assertEquals(cards, apply(cards, listOf(invalid)))
    }

    private fun plugin(point: String, vararg config: Pair<String, String>) = InstalledPlugin(
        manifest = PluginManifest(
            kind = PluginKind.Feature,
            feature = FeatureSpec(extensionPoint = point, config = config.toMap()),
        ),
        enabled = true,
    )
}
