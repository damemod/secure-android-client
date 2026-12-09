package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class LocalMountTest {
    @Test fun categoryIdsStayDistinctWithEqualDisplayNamesAndNoFallbackOnMissingId() {
        val names = mapOf("SF" to "Same", "sf" to "Same")
        val upper = Card(id = "a", categoryIds = listOf("SF"), badges = listOf("badge"))
        val lower = upper.copy(id = "b", categoryIds = listOf("sf"))
        assertEquals(setOf("SF","sf"), CardCategories.collect(listOf(upper,lower), names).toSet())
        assertTrue(CardCategories.matches(upper,"SF",names))
        assertFalse(CardCategories.matches(lower,"SF",names))
        assertTrue(CardCategories.collect(listOf(upper.copy(categoryIds = emptyList())), names).isEmpty())
    }
    @Test fun categoriesAreLocalToTheInstalledPairAndPage() {
        val a = InstalledPlugin(PluginManifest(id="site-a",site=SiteSpec(domains=listOf("shared.invalid"))),enabled=true,domainConfirmed=true,checksum="site",installationId="site-install")
        val b = a.copy(manifest=a.manifest.copy(id="site-b"))
        val f = InstalledPlugin(PluginManifest(id="map",kind=PluginKind.Feature,feature=FeatureSpec("category_map","Map",mapOf("from" to "SF","to" to "Sci-fi"),"home")),enabled=true,domainConfirmed=true,checksum="feature",installationId="map-install")
        val initial = AppState(activePluginId=a.manifest.id,plugins=listOf(a,b,f))
        val state = initial.copy(settings = initial.updatedPackBindings(initial.settings, f, a, "", false)!!)
        val card = Card(id="x",badges=listOf("SF"))
        assertEquals(listOf("SF"),CardCategories.collect(listOf(card),state.categoryNames()))
        val lower = card.copy(id = "y", badges = listOf("sf"))
        assertEquals(listOf("SF", "sf"), CardCategories.collect(listOf(card, lower), state.categoryNames()))
        assertFalse(CardCategories.matches(lower, "Sci-fi", state.categoryNames()))
        assertEquals("Sci-fi", CardCategories.displayLabel("sf", state.categoryNames()))
        assertEquals(listOf("SF"),card.badges)
        assertTrue(state.copy(activePluginId=b.manifest.id).categoryNames().isEmpty())
        assertTrue(state.copy(tab=Tab.Search).categoryNames().isEmpty())
        assertEquals(state.categoryNames(), state.copy(plugins=listOf(a.copy(),b,f)).categoryNames())
        assertTrue(state.copy(plugins=listOf(a.copy(installationId="reinstalled"),b,f)).categoryNames().isEmpty())
        assertTrue(state.copy(plugins=listOf(a,b,f.copy(enabled=false))).categoryNames().isEmpty())
        val second = f.copy(manifest=f.manifest.copy(id="other-map"),
            installationId="second-map", checksum="other")
        val expanded = state.copy(plugins=state.plugins+second)
        val both = expanded.copy(settings=expanded.updatedPackBindings(expanded.settings,second,null,"",false)!!)
        assertEquals(listOf(f,second), both.listingPlugins().filter { it.manifest.kind == PluginKind.Feature })
    }

    @Test fun featureOrderCanBeChangedWhileTheUserSwitchRemainsAuthoritative() {
        val source = InstalledPlugin(PluginManifest(id="site"), "s", true, true, "site-install")
        val feature = InstalledPlugin(PluginManifest(id="sort",kind=PluginKind.Feature,
            feature=FeatureSpec("sort","Title",mapOf("by" to "title"),"listing")), "f", true, true, "sort-install")
        val initial = AppState(activePluginId="site",plugins=listOf(source,feature))
        val state = initial.copy(settings=initial.updatedPackBindings(initial.settings,feature,null,"desc",false)!!)
        val cards = listOf(Card(title="A"),Card(title="Z"))
        val apply = com.ygsandbox.secureclient.domain.usecase.ApplyFeaturePlugins()
        assertEquals(cards.reversed(),apply(cards,state.listingPlugins(),state::featureOption))
        val disabled = state.copy(plugins=listOf(source,feature.copy(enabled=false)))
        assertEquals(cards,apply(cards,disabled.listingPlugins(),disabled::featureOption))
        assertNull(state.updatedPackBindings(state.settings,feature,source,"exclude",false))
        assertEquals(mapOf("by" to "title"),feature.manifest.feature!!.config)
    }

    @Test fun localVisualOverridesGlobalAndResetRestoresItWithoutChangingManifest() {
        val site = InstalledPlugin(PluginManifest(id="source"),"s",true,true,"site")
        fun theme(name: String) = InstalledPlugin(PluginManifest(id=name,kind=PluginKind.Theme,theme=ThemeSpec("rose")),
            checksum="sum-$name", installationId="install-$name")
        val a = theme("first")
        val b = theme("second")
        val initial = AppState(plugins=listOf(site,a,b), activePluginId="source")
        val global = initial.copy(settings=initial.updatedPackBindings(initial.settings,a,null,"ocean",false)!!)
        val local = global.copy(settings=global.updatedPackBindings(global.settings,b,site,"amber",false)!!)
        assertEquals("amber",local.effectivePack(PluginKind.Theme)!!.second.option)
        assertEquals("rose", b.manifest.theme!!.palette)
        assertNull(local.updatedPackBindings(local.settings,b,site,"other",false))
        assertNull(local.updatedPackBindings(local.settings,b,site.copy(), "",false))
        val replaced = local.copy(plugins=listOf(site,a,b.copy(checksum="updated")))
        assertEquals(a, replaced.effectivePack(PluginKind.Theme)!!.first)
        val reset = local.copy(settings=local.updatedPackBindings(local.settings,b,site,"",true)!!)
        assertEquals("ocean",reset.effectivePack(PluginKind.Theme)!!.second.option)
        val off = local.copy(settings=local.updatedPackBindings(local.settings,b,site,BLOCK_INHERITED_PACK,false)!!)
        assertNull(off.effectivePack(PluginKind.Theme))
        assertNull(off.updatedPackBindings(off.settings,b,null,BLOCK_INHERITED_PACK,false))
        val inherited = off.copy(settings=off.updatedPackBindings(off.settings,b,site,"",true)!!)
        assertEquals("ocean",inherited.effectivePack(PluginKind.Theme)!!.second.option)
        val paused = local.copy(settings=local.pauseVisual(local.settings, b, true)!!)
        assertNull(paused.effectivePack(PluginKind.Theme))
        assertEquals(local.settings.packBindings,paused.settings.packBindings)
        assertEquals("amber",paused.copy(settings=paused.pauseVisual(paused.settings,b,false)!!).effectivePack(PluginKind.Theme)!!.second.option)
        val privateWindow = local.copy(temporary=true)
        assertNull(privateWindow.effectivePack(PluginKind.Theme))
        assertNull(privateWindow.updatedPackBindings(local.settings,b,site,"",true))
    }
}
