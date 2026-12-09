package com.ygsandbox.secureclient.presentation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SameSourceProfileFixtureTest {
    @Test
    fun viewingA2AndReturningKeepsCurrentWorkAndEmitsNoPlayRequest() {
        val root = SameSourceProfileFixture().dispatch(SameSourceProfileIntent.Open)
        val detail = root.dispatch(SameSourceProfileIntent.ViewDetails("a2"))

        assertEquals(SameSourceProfileRoute.Details("a2"), detail.route)
        val state = detail.state as SameSourceProfileState.Ready
        assertEquals("A1", state.current.title)
        assertEquals("Author B", state.recommendations.single().profile.author)
        assertTrue(detail.playbackRequests.isEmpty())
        assertEquals(root, detail.dispatch(SameSourceProfileIntent.Back))
    }

    @Test
    fun playIsOnlyRecordedFromTheMatchingDetailRoute() {
        val root = SameSourceProfileFixture().dispatch(SameSourceProfileIntent.Open)
        assertEquals(root, root.dispatch(SameSourceProfileIntent.Play("a2")))

        val detail = root.dispatch(SameSourceProfileIntent.ViewDetails("a2"))
        assertEquals(detail, detail.dispatch(SameSourceProfileIntent.Play("other")))
        val requested = detail.dispatch(SameSourceProfileIntent.Play("a2"))
        assertEquals(listOf("a2"), requested.playbackRequests)
        assertEquals(detail.state, requested.state)
        assertEquals(detail.route, requested.route)
    }

    @Test
    fun retryIsAnExplicitRecoveryFromFailure() {
        val failed = SameSourceProfileFixture(SameSourceProfileState.Failed)
        assertEquals(failed, failed.dispatch(SameSourceProfileIntent.ViewDetails("a2")))
        assertEquals(
            SameSourceProfileFixture().dispatch(SameSourceProfileIntent.Open),
            failed.dispatch(SameSourceProfileIntent.Retry),
        )
    }
}
