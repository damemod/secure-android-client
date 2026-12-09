package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.MediaDuration
import com.ygsandbox.secureclient.domain.model.PluginKind

/** Applies enabled declarative list rules without I/O or new capabilities. */
class ApplyFeaturePlugins {
    operator fun invoke(
        cards: List<Card>, plugins: List<InstalledPlugin>, option: (InstalledPlugin) -> String? = { null },
    ): List<Card> {
        var result = cards
        for (plugin in plugins) {
            if (!plugin.enabled || plugin.manifest.kind != PluginKind.Feature) continue
            val feature = plugin.manifest.feature ?: continue
            result = when (feature.extensionPoint) {
                "sort" -> applySort(result, feature.config, option(plugin))
                "filter" -> applyFilter(result, feature.config, option(plugin))
                "duration_range" -> applyDurationRange(result, feature.config)
                else -> result
            }
        }
        return result
    }

    private fun applySort(cards: List<Card>, config: Map<String, String>, order: String?): List<Card> {
        val descending = when (order ?: config["order"]?.lowercase() ?: "asc") {
            "asc" -> false
            "desc" -> true
            else -> return cards
        }
        return when (config["by"]?.lowercase()) {
            "title" -> cards.sortedWith(
                if (descending) compareByDescending { it.title } else compareBy { it.title },
            )
            "duration" -> MediaDuration.sort(cards, descending)
            "author" -> {
                val known = cards.filter { it.author.isNotBlank() }
                val comparator = compareBy<Card, String>(String.CASE_INSENSITIVE_ORDER) { it.author.trim() }
                known.sortedWith(if (descending) comparator.reversed() else comparator) +
                    cards.filter { it.author.isBlank() }
            }
            else -> cards
        }
    }

    private fun applyFilter(cards: List<Card>, config: Map<String, String>, mode: String?): List<Card> {
        val needle = config["contains"]?.trim().orEmpty()
        if (needle.isEmpty()) return cards
        val include = when (mode ?: config["mode"]?.lowercase() ?: "include") {
            "include" -> true
            "exclude" -> false
            else -> return cards
        }
        val matches: (Card) -> Boolean = when (config["key"]?.lowercase()) {
            "title" -> { card -> card.title.contains(needle, ignoreCase = true) }
            "duration" -> { card -> card.duration.contains(needle, ignoreCase = true) }
            "badges" -> { card -> card.badges.any { it.contains(needle, ignoreCase = true) } }
            "author" -> { card -> card.author.contains(needle, ignoreCase = true) }
            else -> return cards
        }
        return cards.filter { matches(it) == include }
    }

    private fun applyDurationRange(cards: List<Card>, config: Map<String, String>): List<Card> {
        if (config.keys.any { it !in setOf("min-seconds", "max-seconds", "include-unknown") }) return cards
        fun bound(key: String): Long? = config[key]?.let { value ->
            if (value.isEmpty() || value.length > 10 || value.any { it !in '0'..'9' }) null
            else value.toLongOrNull()?.takeIf { it <= 4_294_967_295L }
        }
        val min = bound("min-seconds")
        val max = bound("max-seconds")
        if ((min == null && max == null) || ("min-seconds" in config && min == null) ||
            ("max-seconds" in config && max == null) || (min ?: 0L) > (max ?: 4_294_967_295L)) return cards
        val includeUnknown = when (config["include-unknown"]?.lowercase() ?: "false") {
            "true" -> true
            "false" -> false
            else -> return cards
        }
        return cards.filter { card ->
            val seconds = MediaDuration.seconds(card.duration)
            if (seconds == null) includeUnknown
            else (min == null || seconds >= min) && (max == null || seconds <= max)
        }
    }
}
