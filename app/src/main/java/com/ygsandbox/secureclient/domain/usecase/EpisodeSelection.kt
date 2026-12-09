package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.Episode
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind
import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.domain.model.Source
import com.ygsandbox.secureclient.domain.model.SectionMode
import kotlin.math.abs

enum class ReferenceKind { Episode, Recommendation }

/** The same capability and content checks drive rendering and click authorization. */
object EpisodeSelection {
    /**
     * An episode response may omit its series list. Retain it only within the
     * exact installation and explicit episode selection chain. Rendering and
     * action authorization still apply the destination's section policy.
     */
    fun carryEpisodes(
        requestedSource: InstalledPlugin,
        currentSource: InstalledPlugin?,
        previous: Detail,
        next: Detail,
        kind: ReferenceKind,
    ): Detail {
        if (kind != ReferenceKind.Episode || requestedSource !== currentSource ||
            !requestedSource.enabled || !requestedSource.domainConfirmed ||
            requestedSource.manifest.kind != PluginKind.Site ||
            requestedSource.manifest.site?.episodes == null || next.episodes.isNotEmpty()
        ) return next
        return next.copy(episodes = previous.episodes)
    }

    fun visible(plugin: InstalledPlugin?, detail: Detail, settings: Settings, kind: ReferenceKind = ReferenceKind.Episode, originId: String = ""): List<Episode> {
        if (plugin?.manifest?.kind != PluginKind.Site || !plugin.enabled || !plugin.domainConfirmed) return emptyList()
        if (BlockedContent(settings).matches(detail.title, detail.tags, detail.author)) return emptyList()
        val site = plugin.manifest.site ?: return emptyList()
        when (site.detailSections?.mode(originId, detail.tags)) {
            SectionMode.Episodes -> if (kind != ReferenceKind.Episode) return emptyList()
            SectionMode.Recommendations -> if (kind != ReferenceKind.Recommendation) return emptyList()
            SectionMode.Neither -> return emptyList()
            else -> Unit
        }
        val rows = when (kind) {
            ReferenceKind.Episode -> if (site.episodes != null) detail.episodes else emptyList()
            ReferenceKind.Recommendation -> if (site.recommendations != null) detail.recommendations else emptyList()
        }
        // Keep identity unambiguous for both rendering and action resolution,
        // even when a restored or synthetic Detail bypasses parser deduplication.
        val unique = if (kind == ReferenceKind.Recommendation) rows.distinctBy { it.id } else rows
        if (settings.blockedTerms.isEmpty()) return unique
        val blocked = BlockedContent(settings.blockedTerms)
        return unique.filterNot { blocked.matches(it.title) || blocked.matches(it.group) }
    }

    fun resolve(plugin: InstalledPlugin?, detail: Detail, settings: Settings, id: String, kind: ReferenceKind = ReferenceKind.Episode, originId: String = ""): Episode? =
        visible(plugin, detail, settings, kind, originId).firstOrNull { it.id == id }

    fun preferredSource(detail: Detail, preferredQuality: Int): Source? =
        detail.sources.minByOrNull { abs(it.quality.toLong() - preferredQuality) }
}
