package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.model.Favorites
import com.ygsandbox.secureclient.domain.model.FavoriteResolution
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test

class LibrarySnapshotsTest {
    @Test fun missingFavoriteRemovalCannotDeleteAPayloadRecoveredInAnotherWindow() = runBlocking {
        val shelf = LibrarySnapshots(Mutex())
        val missing = Card(id="legacy-key")
        val legacy = Favorites(setOf("u:legacy-key","u:unresolved"), emptyList())
        assertEquals(LibrarySnapshot.Ready(legacy),shelf.loadFavorites { legacy })
        val recovered = legacy.copy(cards=listOf(missing))
        val write = shelf.toggleFavorite(Card(id = "other"), { recovered }) { _, _ ->
            throw IllegalStateException("uncertain after rename")
        }
        assertFalse(write.confirmed)
        assertEquals(LibrarySnapshot.Ready(recovered),shelf.favorites.value)
        assertNull(shelf.resolve("u:legacy-key",FavoriteResolution.RemoveMissing,{ error("unexpected read") }) { _, _ ->
            error("stale row removed")
        })
        assertEquals(LibrarySnapshot.Ready(recovered),shelf.loadFavorites { error("outdated boot snapshot") })
    }

    @Test fun failedFavoriteReadbackKeepsLastVisibleUntilAnExplicitReadConfirmsEmpty() = runBlocking {
        val shelf = LibrarySnapshots(Mutex())
        val card = Card(id="item")
        val old = Favorites(setOf("u:item"), listOf(card))
        val empty = Favorites(emptySet(), emptyList())
        shelf.loadFavorites { old }
        assertFalse(shelf.toggleFavorite(card, { error("unreadable") }) { _, _ -> error("write") }.confirmed)
        assertEquals(LibrarySnapshot.Unavailable(old), shelf.favorites.value)
        val retry = shelf.toggleFavorite(card, { empty }) { _, _ -> error("must not replay") }
        assertFalse(retry.confirmed)
        assertEquals(LibrarySnapshot.Ready(empty), shelf.favorites.value)
    }

    @Test fun twoWindowsToggleTheSharedCommittedMembershipInOrder() = runBlocking {
        val shelf = LibrarySnapshots(Mutex())
        val card = Card(id = "same")
        val empty = Favorites(emptySet(), emptyList())
        val saved = Favorites(setOf("u:same"), listOf(card))
        shelf.loadFavorites { empty }
        val writes = mutableListOf<Boolean>()
        suspend fun tap() = shelf.toggleFavorite(card, { error("unexpected read") }) { _, wanted ->
            writes += wanted
            if (wanted) saved else empty
        }
        val first = async { tap() }
        val second = async { tap() }
        val results = listOf(first.await(), second.await())
        assertTrue(results.all { it.confirmed })
        assertEquals(listOf(true, false), writes)
        assertEquals(LibrarySnapshot.Ready(empty), shelf.favorites.value)
    }

    @Test fun cachedDownloadReadDoesNotWaitForAnActiveWriter() = runBlocking {
        val writer = Mutex()
        val shelf = LibrarySnapshots(writer)
        val committed = listOf(DownloadRecord(storageKey = "committed"))
        shelf.loadDownloads({ committed })
        writer.withLock {
            val bootRead = async(start = CoroutineStart.UNDISPATCHED) {
                shelf.loadDownloads({ error("trusted snapshot should not touch disk") })
            }
            assertTrue("boot read must finish with the writer still held", bootRead.isCompleted)
            assertEquals(LibrarySnapshot.Ready(committed), bootRead.await())
        }
    }

    @Test fun refreshQueuedDuringRemovalUsesResultAfterCommitEvenOnDirectorySyncFailure() = runBlocking {
        val lock = Mutex()
        val shelf = LibrarySnapshots(lock)
        val old = listOf(DownloadRecord(storageKey="a"))
        val next = listOf(DownloadRecord(storageKey="b"))
        var disk = old
        shelf.loadDownloads({ disk })
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val removal = async {
            lock.withLock {
                started.complete(Unit)
                release.await()
                try {
                    shelf.editDownloadsWhileLocked({ disk }) {
                        disk = next
                        throw IllegalStateException("sync")
                    }
                    fail("edit failure must reach the user")
                } catch (_: IllegalStateException) { }
            }
        }
        started.await()
        val refresh = async(start=CoroutineStart.UNDISPATCHED) { shelf.loadDownloads({ disk },refresh=true) }
        assertFalse(refresh.isCompleted)
        release.complete(Unit)
        removal.await()
        assertEquals(LibrarySnapshot.Ready(next),refresh.await())
        assertEquals(LibrarySnapshot.Ready(next),shelf.downloads.value)
    }

    @Test fun unavailableHistoryDoesNotOverwriteBytesAndRecoveredWindowsShareEdits() = runBlocking {
        val shelf = LibrarySnapshots(Mutex())
        val first = Card(id = "first")
        val second = Card(id = "second")
        val third = Card(id = "third")
        var disk = listOf(first)
        assertEquals(LibrarySnapshot.Unavailable<List<Card>>(null), shelf.loadHistory { error("damaged") })
        var wrote = false
        try {
            shelf.appendHistory(second, { error("still damaged") }) { wrote = true }
            fail("an unavailable history cannot be edited")
        } catch (_: IllegalStateException) {}
        assertFalse(wrote)
        assertEquals(listOf(first), disk)
        shelf.appendHistory(second, { disk }) { disk = it }
        shelf.appendHistory(third, { disk }) { disk = it }
        assertEquals(listOf(first, second, third), disk)
        assertEquals(LibrarySnapshot.Ready(disk), shelf.history.value)
    }

    @Test fun revokedHistoryPermissionDuringReadbackDoesNotPersistTheCard() = runBlocking {
        val shelf = LibrarySnapshots(Mutex())
        var current = true
        val stored = listOf(Card(id = "old"))
        shelf.appendHistory(Card(id = "late"), {
            current = false
            stored
        }, mayWrite = { current }) { fail("stale history must not be saved") }
        assertEquals(LibrarySnapshot.Ready(stored), shelf.history.value)
    }

    @Test fun failedDownloadsReadbackMarksStaleAndRejectsNextEditUntilRetry() = runBlocking {
        val lock = Mutex()
        val shelf = LibrarySnapshots(lock)
        val old = listOf(DownloadRecord(storageKey = "a"))
        shelf.loadDownloads({ old })
        lock.withLock {
            try {
                shelf.editDownloadsWhileLocked({ error("readback") }) { error("sync") }
                fail("uncertain edit")
            } catch (_: IllegalStateException) {}
            assertEquals(LibrarySnapshot.Unavailable(old), shelf.downloads.value)
            try {
                shelf.editDownloadsWhileLocked({ fail("no readback for rejected edit"); old }) {
                    fail("no edit on stale data")
                    old
                }
                fail("stale edit must fail")
            } catch (_: IllegalStateException) {}
        }
        assertEquals(LibrarySnapshot.Ready(emptyList<DownloadRecord>()), shelf.loadDownloads({ emptyList() }, refresh = true))
    }

    @Test fun independentReadFailuresAreNotProjectedAsConfirmedEmpty() = runBlocking {
        val shelf = LibrarySnapshots(Mutex())
        val card = Card(id = "known")
        val favorites = Favorites(setOf("u:known"), listOf(card))
        shelf.loadFavorites { favorites }
        val staleFavorites = shelf.loadFavorites(refresh = true) { error("unreadable") }
        val emptyHistory = shelf.loadHistory { emptyList() }
        val failedDownloads = shelf.loadDownloads({ error("unreadable") })
        val state = AppState(startup = Startup.Ready).withFavorites(staleFavorites)
            .withHistory(emptyHistory).withDownloads(failedDownloads)
        assertEquals(setOf(LibraryStore.Favorites, LibraryStore.Downloads), state.unavailableLibraries)
        assertEquals(listOf(card), state.favorites)
        assertTrue(state.history.isEmpty())
        val recovered = state.withFavorites(shelf.loadFavorites(refresh = true) { Favorites(emptySet(), emptyList()) })
        assertEquals(setOf(LibraryStore.Downloads), recovered.unavailableLibraries)
        assertTrue(recovered.favorites.isEmpty())
    }
}
