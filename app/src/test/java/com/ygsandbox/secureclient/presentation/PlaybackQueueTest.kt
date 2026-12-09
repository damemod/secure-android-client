package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.usecase.ReferenceKind
import org.junit.Assert.*
import org.junit.Test

class PlaybackQueueTest {
    private fun ep(id: String) = QueueRef(id,id,ReferenceKind.Episode)
    private fun rec(id: String) = QueueRef(id,id,ReferenceKind.Recommendation)
    @Test fun playAllOnlyUsesExplicitQueueAndStopsOnUnavailableHead() {
        val queue = PlaybackQueue().add(ep("two")).add(ep("one")).up(1)
        assertNull(queue.next("current", listOf(ep("one")), emptyList(), false))
        assertEquals(ep("one"), queue.next("current", listOf(ep("one")), emptyList(), true))
        val playing = queue.choose(ContinueMode.Queue).advanced("current", ep("one"))
        assertNull(playing.next("one", emptyList(), listOf(rec("two")), false))
        assertEquals(ep("two"), playing.next("one", listOf(ep("two")), emptyList(), false))
    }
    @Test fun currentIsSkippedButAnUnavailableHeadStopsContinuation() {
        val queue = PlaybackQueue().add(ep("a")).add(rec("b")).add(ep("c")).choose(ContinueMode.Queue)
        assertNull(queue.next("a",listOf(ep("c")),emptyList(),false))
        assertEquals(rec("b"),queue.next("a",listOf(ep("c")),listOf(rec("b")),false))
    }
    @Test fun aVisitedEntryCannotBeAddedUntilTheUserStartsAnotherContinuation() {
        val first = ep("a")
        val second = ep("b")
        val before = PlaybackQueue().add(first).add(second).choose(ContinueMode.Queue)
        val after = before.advanced(first.id,second)
        assertTrue(after.entries.isEmpty())
        assertFalse(after.canAdd(first))
        assertEquals(after,after.add(first))
        assertTrue(after.choose(ContinueMode.Queue).canAdd(first))
    }
    @Test fun sameManifestReinstalledHasANewQueueBinding() {
        val first = com.ygsandbox.secureclient.domain.model.InstalledPlugin(
            manifest = com.ygsandbox.secureclient.domain.model.PluginManifest(id="example"),
            checksum = "1".repeat(64), domainConfirmed = true, enabled = true,
            installationId = "c283540b-9de0-44f2-949d-01f6b85b57dc")
        val second = first.copy(installationId = "81f9e95b-f0ba-4975-be50-acfd0c8a6a71")
        val original = requireNotNull(SavedQueue.binding(first))
        assertNotEquals(original, SavedQueue.binding(second))
        assertNull(SavedQueue.binding(first.copy(domainConfirmed = false)))
        assertNull(SavedQueue.binding(first.copy(installationId = "")))
    }
    @Test fun savedOrderRequiresSameInstallationAndAllVisibleTypedRows() {
        val binding = "a".repeat(64)
        val queue = listOf(rec("first"), ep("second"))
        val raw = SavedQueue.encode(binding, queue)
        assertFalse(raw.contains("first"))
        assertNull(SavedQueue.restore("b".repeat(64), raw, queue))
        assertNull(SavedQueue.restore(binding, raw, listOf(ep("first"), ep("second"))))
        assertNull(SavedQueue.restore(binding, raw, queue.drop(1)))
        assertEquals(PlaybackQueue(entries = queue), SavedQueue.restore(binding, raw, queue.reversed()))
    }
    @Test fun manualAdvanceBreaksRecommendationStreakAndMissingHeadIsNotNaturalEnd() {
        val q = PlaybackQueue(consecutiveRecommendations = 4, mode = ContinueMode.Recommendations).add(ep("next"))
        assertTrue(q.referenceMissing("current", emptyList(), listOf(rec("next")), true))
        assertFalse(q.referenceMissing("current", listOf(ep("next")), emptyList(), true))
        val continued = q.advanced("current", ep("next"), manual = true)
        assertEquals(0, continued.consecutiveRecommendations)
        assertEquals(rec("more"), continued.next("next", emptyList(), listOf(rec("more")), false))
        val episodes = q.choose(ContinueMode.Episodes)
        assertFalse(episodes.referenceMissing("last", listOf(ep("last")), emptyList(), false))
        assertTrue(episodes.referenceMissing("gone", listOf(ep("last")), emptyList(), false))
    }
    @Test fun reorderKeepsReferenceKindsAndContinuationState() {
        val q = PlaybackQueue().add(ep("a")).add(rec("b")).add(ep("c")).choose(ContinueMode.Queue)
        val moved = q.move(0, 2)
        assertEquals(listOf(rec("b"), ep("c"), ep("a")), moved.entries)
        assertEquals(q, moved.move(2, 0))
        assertEquals(q, q.move(0, 3))
    }
    @Test fun episodeAndRecommendationContinuationDoNotFallThroughOrCycle() {
        val eps = listOf(ep("one"),ep("two"))
        val q = PlaybackQueue().choose(ContinueMode.Episodes)
        assertNull(q.next("missing",eps,listOf(rec("three")),false))
        assertNull(q.next("two",eps,listOf(rec("three")),false))
        assertEquals(ep("two"),q.next("one",eps,emptyList(),false))
        var r = q.choose(ContinueMode.Recommendations)
        for(i in 0 until 5) r = r.advanced(i.toString(),rec((i+1).toString()))
        assertNull(r.next("5",eps,listOf(rec("6")),false))
        assertNull(q.choose(ContinueMode.Recommendations).advanced("one",rec("two")).next("two",eps,listOf(rec("one")),false))
    }
}
