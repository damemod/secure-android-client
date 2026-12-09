package com.ygsandbox.secureclient.presentation

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LocalPageFixtureWireTest {
    @Test
    fun compilerPlanOpensLocalInfoAndReturnsWithoutOtherActions() {
        val plan = LocalPageFixturePlan.decode(File("src/debug/assets/named-page-fixture.json").readText())
        val supplied = System.getenv("LOCAL_PAGE_COMPILER_FIXTURE")
        if (supplied != null) assertEquals(plan, LocalPageFixturePlan.decode(File(supplied).readText()))
        val stack = plan.toStack()
        val root = stack.current
        val position = NamedPageStack.Scroll(14, 5)
        for (control in listOf("watch_now", "show_seasons", "article_body", "comic_pages")) {
            assertFalse(stack.open(root, control, position))
        }
        assertTrue(stack.open(root, "more", position))
        assertEquals("about_source", stack.current.page)
        assertTrue(stack.back(stack.current))
        assertEquals(position, stack.current.scroll)
    }
}
