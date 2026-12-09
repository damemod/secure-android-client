package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.HomeCategoryPlacement
import com.ygsandbox.secureclient.domain.model.PackBinding
import com.ygsandbox.secureclient.domain.model.PackIdentity
import com.ygsandbox.secureclient.domain.model.PluginKind
import com.ygsandbox.secureclient.domain.model.PresentationSpec
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeLayoutTest {
    @OptIn(ExperimentalSerializationApi::class)
    @Test fun nativeManifestChoiceOnlyControlsHomeAndFallsBackWhenNecessary() {
        val json = Json { namingStrategy = JsonNamingStrategy.SnakeCase }
        val spec = json.decodeFromString<PresentationSpec>(
            """{"layout":"grid","metadata":"sheet","home_category_placement":"rail","page_layouts":{"search":"list"}}""",
        )
        fun placement(
            tab: Tab = Tab.Home, mode: HomeCategoryPlacement? = spec.homeCategoryPlacement,
            width: Float = 600f, count: Int = 2, font: Float = 1f, show: Boolean = true,
        ) = listingCategoryPlacement(tab, mode, show, count, width, font)
        assertEquals(ListingCategoryPlacement.Rail, placement())
        assertEquals(ListingCategoryPlacement.Top, placement(mode = HomeCategoryPlacement.Top))
        assertEquals(ListingCategoryPlacement.Top, placement(width = 599f))
        assertEquals(ListingCategoryPlacement.Top, placement(font = 1.4f))
        assertEquals(ListingCategoryPlacement.Top, placement(count = 1))
        assertEquals(ListingCategoryPlacement.Filters, placement(count = 0))
        assertEquals(ListingCategoryPlacement.Filters, placement(show = false))
        assertEquals(ListingCategoryPlacement.Rail, placement(tab = Tab.Search, mode = HomeCategoryPlacement.Top))
        assertEquals(ListingCategoryPlacement.Filters, placement(tab = Tab.Search, width = 599f))
        assertEquals(ListingCategoryPlacement.Filters, placement(mode = null, width = 599f))
        assertEquals("list", spec.onPage("search").layout)
    }

    @Test fun visualBindingPublicationPreservesLoadedHomeAndFeatureChangeRecomputesIt() {
        val cards = listOf(Card(id = "item", title = "Title"))
        val home = AppState(
            tab = Tab.Home, cards = cards, selectedCategory = "weekly",
            homeCategoryLabels = mapOf("weekly" to "Weekly"), homeAnnouncements = listOf("Notice"),
            listingAvailability = ListingAvailability.ExplicitlyLoaded, homePage = 2,
        )
        val identity = PackIdentity("test", "test-installation", "test-checksum")
        val visual = PackBinding(PluginKind.Presentation, identity)
        val switched = AppStateTransitions.withPublishedSettings(home, home.settings.copy(packBindings = listOf(visual))) {
            error("A visual binding does not change visible data")
        }
        assertEquals(home.copy(settings = switched.settings), switched)
        val feature = PackBinding(PluginKind.Feature, identity)
        val filtered = AppStateTransitions.withPublishedSettings(
            switched, switched.settings.copy(packBindings = listOf(visual, feature)),
        ) { emptyList() }
        assertEquals("", filtered.selectedCategory)
        assertEquals(emptyList<Card>(), filtered.cards)
        assertEquals(home.homeAnnouncements, filtered.homeAnnouncements)
    }
}
