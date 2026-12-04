package com.ygsandbox.secureclient.presentation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackProgressTest {
    @Test
    fun resumeOnlyForSeekableFiniteMediaAwayFromStartAndEnd() {
        assertEquals(8_000L, PlaybackProgressPolicy.resumable(8_000L, 60_000L, true, false))
        assertNull(PlaybackProgressPolicy.resumable(4_999L, 60_000L, true, false))
        assertNull(PlaybackProgressPolicy.resumable(50_000L, 60_000L, true, false))
        assertNull(PlaybackProgressPolicy.resumable(8_000L, 10_000L, true, false))
        assertNull(PlaybackProgressPolicy.resumable(8_000L, -1L, true, false))
        assertNull(PlaybackProgressPolicy.resumable(8_000L, 60_000L, false, false))
        assertNull(PlaybackProgressPolicy.resumable(8_000L, 60_000L, true, true))
    }

    @Test
    fun opaqueIdentitySeparatesSourcesAndCards() {
        val first = PlaybackProgressPolicy.hash("site:one\u0000video")
        assertEquals(64, first.length)
        assertEquals(first, PlaybackProgressPolicy.hash("site:one\u0000video"))
        assertNotEquals(first, PlaybackProgressPolicy.hash("site:two\u0000video"))
        assertNotEquals(first, PlaybackProgressPolicy.hash("site:one\u0000other"))
    }

    private class MemoryPreferences : ProgressPreferences {
        var enabledValue = false
        var raw: String? = null
        override fun enabled() = enabledValue
        override fun data() = raw
        override fun setEnabled(enabled: Boolean) {
            enabledValue = enabled
            if (!enabled) raw = null
        }
        override fun setData(value: String?) { raw = value }
    }

    @Test
    fun positionStorageIsOptInBoundedAndCanBeErased() {
        val prefs = MemoryPreferences()
        val store = PlaybackProgressStore(prefs)
        val identity = "site:private-source\u0000private-video"
        store.save(identity, 15_000)
        assertNull(store.load(identity))
        assertNull(prefs.raw)
        store.setEnabled(true)
        store.save(identity, 15_000)
        assertEquals(15_000L, store.load(identity))
        assertFalse(prefs.raw!!.contains("private-source"))
        assertFalse(prefs.raw!!.contains("private-video"))
        store.save(identity, 20_000)
        assertEquals(20_000L, store.load(identity))
        repeat(PlaybackProgressStore.MAX_ENTRIES) { store.save("site:other-$it", 9_000) }
        assertNull(store.load(identity))
        assertEquals(9_000L, store.load("site:other-99"))
        store.clear()
        assertTrue(store.enabled())
        assertNull(store.load("site:other-99"))
        store.save(identity, 15_000)
        store.setEnabled(false)
        assertNull(prefs.raw)
        assertNull(store.load(identity))
    }

    @Test
    fun corruptedProgressDoesNotCrashOrRestore() {
        val prefs = MemoryPreferences()
        prefs.setEnabled(true)
        prefs.raw = "not json"
        val store = PlaybackProgressStore(prefs)
        assertNull(store.load("site:one"))
        store.save("site:one", 6_000)
        assertEquals(6_000L, store.load("site:one"))
    }

    @Test
    fun sleepTimerRejectsUnsupportedOptionsAndUsesElapsedTime() {
        val deadline = PlaybackSleepTimer.deadline(100L, 15)!!
        assertEquals(900_100L, deadline)
        assertEquals(300_000L, PlaybackSleepTimer.remaining(deadline, 600_100L))
        assertEquals(0L, PlaybackSleepTimer.remaining(deadline, 999_100L))
        assertNull(PlaybackSleepTimer.deadline(100L, 0))
        assertNull(PlaybackSleepTimer.deadline(100L, -1))
    }
}
