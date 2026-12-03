package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.InstalledPlugin

/**
 * Applies enabled `feature` plugins to a card list. Feature plugins are pure
 * declarative config: they never execute code and never touch the network.
 *
 * Supported extension points:
 *  - `sort`: config `by` = title|duration, config `order` = asc|desc.
 *  - `filter`: config `key` = title|badges|duration, config `contains` =
 *    substring matched case-insensitively; cards that do not match are removed.
 *
 * Unknown extension points and malformed config are ignored so a bad plugin
 * can never blank the list or crash the UI.
 */
class ApplyFeaturePlugins {
    operator fun invoke(cards: List<Card>, plugins: List<InstalledPlugin>): List<Card> {
        var result = cards
        plugins.forEach { plugin ->
            if (!plugin.enabled || plugin.manifest.kind.name != "Feature") return@forEach
            val feature = plugin.manifest.feature ?: return@forEach
            when (feature.extensionPoint) {
                "sort" -> result = applySort(result, feature.config)
                "filter" -> result = applyFilter(result, feature.config)
                // theme / metadata have no list effect here; they are accepted
                // but intentionally inert until a consumer is defined.
            }
        }
        return result
    }

    private fun applySort(cards: List<Card>, config: Map<String, String>): List<Card> {
        val by = config["by"]?.lowercase() ?: return cards
        val descending = config["order"]?.lowercase() == "desc"
        val comparator = when (by) {
            "title" -> compareBy<Card> { it.title }
            "duration" -> compareBy<Card> { it.duration }
            else -> return cards
        }
        return cards.sortedWith(if (descending) comparator.reversed() else comparator)
    }

    private fun applyFilter(cards: List<Card>, config: Map<String, String>): List<Card> {
        val key = config["key"]?.lowercase() ?: return cards
        val needle = config["contains"]?.trim()?.lowercase().orEmpty()
        if (needle.isEmpty()) return cards
        return cards.filter { card ->
            when (key) {
                "title" -> card.title.lowercase().contains(needle)
                "duration" -> card.duration.lowercase().contains(needle)
                "badges" -> card.badges.any { it.lowercase().contains(needle) }
                else -> true
            }
        }
    }
}
