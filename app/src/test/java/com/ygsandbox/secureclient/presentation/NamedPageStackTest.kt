package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class NamedPageStackTest {
    private fun source() = NamedPageStack(
        "catalog",
        mapOf("catalog" to mapOf("credits" to "about"), "about" to mapOf("catalog" to "catalog")),
    )

    @Test
    fun localPlanOnlyAppearsOnTheConfirmedHomeInstallation() {
        val plan = LocalPages(1, "catalog", emptyList())
        val installed = InstalledPlugin(
            manifest = PluginManifest(id = "source", site = SiteSpec(localPages = plan)),
            checksum = "verified-manifest", installationId = "installed",
            enabled = true, domainConfirmed = true,
        )
        val home = AppState(tab = Tab.Home, activePluginId = "source", plugins = listOf(installed))
        assertSame(plan, home.localHomePages())
        assertNull(home.copy(tab = Tab.Search).localHomePages())
        assertNull(home.copy(activePluginId = "").localHomePages())
        assertNull(home.copy(plugins = listOf(installed.copy(installationId = ""))).localHomePages())
        assertNull(home.copy(plugins = listOf(installed.copy(domainConfirmed = false))).localHomePages())
        assertNull(home.copy(plugins = listOf(installed.copy(enabled = false))).localHomePages())
    }

    @Test
    fun returnRestoresPositionAndReissuesVisitEvenForTheSamePage() {
        val stack = source()
        val catalog = stack.current
        val selected = NamedPageStack.Scroll(43, 19)
        assertTrue(stack.open(catalog, "credits", selected))
        assertEquals("about", stack.current.page)
        assertFalse(stack.open(catalog, "credits", selected))
        assertTrue(stack.back(stack.current))
        assertEquals("catalog", stack.current.page)
        assertEquals(selected, stack.current.scroll)
        assertFalse(stack.open(catalog, "credits", selected))
        assertFalse(stack.back(stack.current))
    }

    @Test
    fun cannotCrossWindowsOrReuseVisitAfterSourceReplacement() {
        val before = source()
        val after = source()
        assertFalse(after.open(before.current, "credits", NamedPageStack.Scroll()))
        assertFalse(after.open(after.current, "about", NamedPageStack.Scroll()))
        assertEquals("catalog", after.current.page)
    }

    @Test
    fun returnIsAvailableOnTheEntryWhenRevisitedThroughALink() {
        val stack = source()
        assertFalse(stack.canGoBack)
        assertTrue(stack.open(stack.current, "credits", NamedPageStack.Scroll(9, 20)))
        assertTrue(stack.open(stack.current, "catalog", NamedPageStack.Scroll()))
        assertEquals("catalog", stack.current.page)
        assertTrue(stack.canGoBack)
        assertTrue(stack.back(stack.current))
        assertEquals("about", stack.current.page)
        assertTrue(stack.back(stack.current))
        assertEquals(NamedPageStack.Scroll(9, 20), stack.current.scroll)
        assertFalse(stack.canGoBack)
    }

    @Test
    fun explicitNavigationCyclesStopAtTheBackStackLimit() {
        val stack = source()
        repeat(8) {
            val from = stack.current
            assertTrue(stack.open(from, if (from.page == "catalog") "credits" else "catalog", from.scroll))
        }
        assertFalse(stack.open(stack.current, "credits", stack.current.scroll))
        assertTrue(stack.back(stack.current))
        assertTrue(stack.open(stack.current, "catalog", stack.current.scroll))
        repeat(8) { assertTrue(stack.back(stack.current)) }
        assertFalse(stack.back(stack.current))
    }
}
