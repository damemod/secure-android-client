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

    private fun plugin(point: String, vararg config: Pair<String, String>) = InstalledPlugin(
        manifest = PluginManifest(
            kind = PluginKind.Feature,
            feature = FeatureSpec(extensionPoint = point, config = config.toMap()),
        ),
        enabled = true,
    )
}
