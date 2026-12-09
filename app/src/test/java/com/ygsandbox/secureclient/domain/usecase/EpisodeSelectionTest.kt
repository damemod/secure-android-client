package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.Episode
import com.ygsandbox.secureclient.domain.model.EpisodeSpec
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind
import com.ygsandbox.secureclient.domain.model.PluginManifest
import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.domain.model.SiteSpec
import com.ygsandbox.secureclient.domain.model.Source
import com.ygsandbox.secureclient.domain.model.SectionMode
import com.ygsandbox.secureclient.domain.model.SectionRule
import com.ygsandbox.secureclient.domain.model.SectionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeSelectionTest {
    private val site = SiteSpec(episodes = EpisodeSpec(".row", "data-id", ".name"))
    private val manifest = PluginManifest(kind = PluginKind.Site, site = site)
    private val source = InstalledPlugin(manifest = manifest, enabled = true, domainConfirmed = true)

    @Test
    fun recommendationMembershipHasAnIndependentDeclarationAndFilter() {
        val row = Episode("r1", "Other")
        val detail = Detail(episodes = listOf(Episode("ep1", "Episode")), recommendations = listOf(row))
        val kind = ReferenceKind.Recommendation
        val enabled = source.copy(manifest = manifest.copy(site = site.copy(recommendations = site.episodes)))
        assertEquals(null, EpisodeSelection.resolve(source, detail, Settings(), "r1", kind))
        assertEquals(null, EpisodeSelection.resolve(enabled, detail, Settings(), "ep1", kind))
        assertEquals(row, EpisodeSelection.resolve(enabled, detail, Settings(), "r1", kind))
        assertEquals(null, EpisodeSelection.resolve(enabled, detail.copy(tags = listOf("private")), Settings(blockedTags = listOf("private")), "r1", kind))
        assertEquals(null, EpisodeSelection.resolve(enabled, detail, Settings(blockedTerms = listOf("other")), "r1", kind))
    }

    @Test
    fun duplicateRecommendationIdsKeepFirstForDisplayAndActions() {
        val kind = ReferenceKind.Recommendation
        val enabled = source.copy(manifest = manifest.copy(site = site.copy(recommendations = site.episodes)))
        val first = Episode("r1", "First")
        val duplicate = Episode("r1", "Different title")
        val second = Episode("r2", "Second")
        val detail = Detail(recommendations = listOf(first, duplicate, second))
        assertEquals(listOf(first, second), EpisodeSelection.visible(enabled, detail, Settings(), kind))
        assertEquals(first, EpisodeSelection.resolve(enabled, detail, Settings(), "r1", kind))
        val blocked = Settings(blockedTerms = listOf("first"))
        assertEquals(listOf(second), EpisodeSelection.visible(enabled, detail, blocked, kind))
        assertEquals(null, EpisodeSelection.resolve(enabled, detail, blocked, "r1", kind))
    }

    @Test
    fun undisclosedOrUnauthorizedSourcesCannotExposeAnEpisodeAction() {
        val detail = Detail(episodes = listOf(Episode("e1", "First")))
        for (plugin in listOf(
            null, source.copy(enabled = false), source.copy(domainConfirmed = false),
            source.copy(manifest = manifest.copy(site = site.copy(episodes = null))),
            source.copy(manifest = manifest.copy(kind = PluginKind.Feature)),
        )) assertTrue(EpisodeSelection.visible(plugin, detail, Settings()).isEmpty())
    }

    @Test
    fun detailWithoutEpisodesAndFilteredEpisodesDoNotExposeActions() {
        val first = Episode("e1", "First")
        val second = Episode("e2", "Blocked Episode")
        val detail = Detail(episodes = listOf(first, second))
        assertTrue(EpisodeSelection.visible(source, Detail(), Settings()).isEmpty())
        assertEquals(listOf(first), EpisodeSelection.visible(source, detail, Settings(blockedTerms = listOf("blocked"))))
        assertEquals(listOf(first, second), EpisodeSelection.visible(source, detail, Settings()))
    }

    @Test
    fun blockedSeasonCannotBeOpenedByItsEpisodeId() {
        val detail = Detail(episodes = listOf(Episode("e1", "First", group = "Hidden season")))
        assertEquals(null, EpisodeSelection.resolve(source, detail, Settings(blockedTerms = listOf("hidden")), "e1"))
        assertEquals("e1", EpisodeSelection.resolve(source, detail, Settings(), "e1")?.id)
    }

    @Test
    fun resolvesOnlyVisibleIdsFromThisDetailsList() {
        val first = Episode("e1", "First")
        val detail = Detail(episodes = listOf(first, Episode("e2", "Blocked Episode")))
        val settings = Settings(blockedTerms = listOf("blocked"))
        assertEquals(first, EpisodeSelection.resolve(source, detail, settings, "e1"))
        assertEquals(null, EpisodeSelection.resolve(source, detail, settings, "e2"))
        assertEquals(null, EpisodeSelection.resolve(source, detail, settings, "different-page-id"))
        assertEquals(null, EpisodeSelection.resolve(source.copy(enabled = false), detail, settings, "e1"))
    }

    @Test
    fun firstMatchingSectionRuleAndExplicitFallbackLimitActions() {
        val both = Detail(tags = listOf("Series"), episodes = listOf(Episode("e", "One")), recommendations = listOf(Episode("r", "Other")))
        val policy = SectionPolicy(listOf(SectionRule(contentId = "special", show = SectionMode.Neither),
            SectionRule(tag = "Series", show = SectionMode.Episodes)), SectionMode.Recommendations)
        val p = source.copy(manifest = manifest.copy(site = site.copy(detailSections = policy, recommendations = site.episodes)))
        assertTrue(EpisodeSelection.visible(p, both, Settings(), originId = "special").isEmpty())
        assertEquals(null, EpisodeSelection.resolve(p, both, Settings(), "r", ReferenceKind.Recommendation, "series"))
        assertEquals("e", EpisodeSelection.visible(p, both, Settings(), originId = "series").single().id)
        assertEquals("r", EpisodeSelection.visible(p, both.copy(tags = emptyList()), Settings(), ReferenceKind.Recommendation, "film").single().id)
    }

    @Test
    fun episodeSelectionCarriesPriorListWithPolicyButDestinationControlsVisibility() {
        val previous = Detail(title = "Series", tags = listOf("series"), episodes = listOf(
            Episode("ep2", "Second"), Episode("ep3", "Third", group = "Hidden"),
        ))
        val policy = SectionPolicy(listOf(
            SectionRule(contentId = "ep2", show = SectionMode.Episodes),
            SectionRule(contentId = "hidden", show = SectionMode.Neither),
            SectionRule(tag = "series", show = SectionMode.Episodes),
        ), SectionMode.Recommendations)
        val plugin = source.copy(manifest = manifest.copy(site = site.copy(
            detailSections = policy, recommendations = site.episodes,
        )))
        val settings = Settings(blockedTerms = listOf("hidden"))
        assertEquals("ep2", EpisodeSelection.resolve(plugin, previous, settings, "ep2", originId = "series")?.id)

        val next = Detail(title = "Second")
        val resolved = EpisodeSelection.carryEpisodes(plugin, plugin, previous, next, ReferenceKind.Episode)
        assertEquals(previous.episodes, resolved.episodes)
        assertEquals(listOf("ep2"), EpisodeSelection.visible(plugin, resolved, settings, originId = "ep2").map { it.id })
        assertEquals(null, EpisodeSelection.resolve(plugin, resolved, settings, "ep3", originId = "ep2"))
        assertTrue(EpisodeSelection.visible(plugin, resolved, settings, originId = "hidden").isEmpty())
        assertTrue(EpisodeSelection.visible(plugin, resolved, settings, originId = "film").isEmpty())
    }

    @Test
    fun listInheritanceNeverCrossesInstallationsOrRecommendationsAndKeepsFreshRows() {
        val previous = Detail(episodes = listOf(Episode("e1", "One"), Episode("e2", "Two")))
        val empty = Detail()
        assertEquals(empty, EpisodeSelection.carryEpisodes(source, source.copy(), previous, empty, ReferenceKind.Episode))
        assertEquals(empty, EpisodeSelection.carryEpisodes(source, null, previous, empty, ReferenceKind.Episode))
        assertEquals(empty, EpisodeSelection.carryEpisodes(source, source, previous, empty, ReferenceKind.Recommendation))
        val unauthorized = source.copy(domainConfirmed = false)
        assertEquals(empty, EpisodeSelection.carryEpisodes(unauthorized, unauthorized, previous, empty, ReferenceKind.Episode))
        val fresh = Detail(episodes = listOf(Episode("new", "Blocked")))
        assertEquals(fresh, EpisodeSelection.carryEpisodes(source, source, previous, fresh, ReferenceKind.Episode))
        assertTrue(EpisodeSelection.visible(source, fresh, Settings(blockedTerms = listOf("blocked"))).isEmpty())
        val noRecipe = source.copy(manifest = manifest.copy(site = site.copy(episodes = null)))
        assertEquals(empty, EpisodeSelection.carryEpisodes(noRecipe, noRecipe, previous, empty, ReferenceKind.Episode))
    }

    @Test
    fun prefersConfiguredQualityAndHasNoFallbackForAContentOnlyDetail() {
        val hd = Source(label = "720", url = "https://media.example.invalid/720.mp4", quality = 720)
        val fullHd = Source(label = "1080", url = "https://media.example.invalid/1080.mp4", quality = 1080)
        val still = Detail()
        assertEquals(null, EpisodeSelection.preferredSource(still, 720))
        assertEquals(hd, EpisodeSelection.preferredSource(still.copy(sources = listOf(fullHd, hd)), 720))
    }
}
